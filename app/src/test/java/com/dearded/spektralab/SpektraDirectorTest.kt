package com.dearded.spektralab

import com.dearded.spektralab.advisor.director.AnchorKind
import com.dearded.spektralab.advisor.director.DarkroomRecipeV4Parser
import com.dearded.spektralab.advisor.director.MultimodalDirectorClient
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.ReferenceColorMatcher
import com.dearded.spektralab.advisor.director.RollCurationEngine
import com.dearded.spektralab.advisor.director.SanitizedVisionImage
import com.dearded.spektralab.advisor.network.AdvisorAuth
import com.dearded.spektralab.advisor.network.AdvisorDialect
import com.dearded.spektralab.advisor.network.AdvisorSchemaMode
import com.dearded.spektralab.advisor.network.AdvisorTransport
import com.dearded.spektralab.advisor.network.EndpointConfig
import com.dearded.spektralab.advisor.network.ModelBinding
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpektraDirectorTest {

    private val testCatalog = Catalog(
        films = listOf(
            Stock("kodak_portra_400", "Kodak Portra 400", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("kodak_gold_200", "Kodak Gold 200", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("kodak_vision3_500t", "Kodak Vision3 500T", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("cinestill_800t", "CineStill 800T", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("fujifilm_pro_400h", "Fujifilm Pro 400H", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("fujifilm_velvia_100", "Fujifilm Velvia 100", positive = true, bw = false, targetPrint = null),
            Stock("kodak_tri_x_400", "Kodak Tri-X 400", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc_deluxe"),
            Stock("ilford_hp5_plus_400", "Ilford HP5 Plus 400", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc_deluxe"),
        ),
        papers = listOf(
            Stock("kodak_supra_endura", "Kodak Supra Endura", positive = false, bw = false, targetPrint = null),
            Stock("ilford_multigrade_iv_rc_deluxe", "Ilford Multigrade IV RC", positive = false, bw = true, targetPrint = null),
        ),
    )

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)

    @Test
    fun opticalAnalyzerDetectsSkyHorizonAndPortraitFaceAnchorsAndComputesAutoPrinterLights() {
        val w = 64
        val h = 64
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = when {
                    // Bright blue sky in top 35%
                    y < 22 -> rgb(185, 212, 248)
                    // Underexposed skin patch near center (32, 36)
                    (x - 32) * (x - 32) + (y - 36) * (y - 36) <= 90 -> rgb(148, 102, 82)
                    // Darker foreground foliage/shadow
                    else -> rgb(48, 62, 44)
                }
            }
        }
        val analysis = OnDeviceOpticalAnalyzer.analyzePixels(px, w, h)
        assertEquals(10, analysis.zoneFractions.size)
        assertEquals(1.0, analysis.zoneFractions.sum(), 1e-6)
        assertNotNull("Detects face/skin anchor", analysis.anchor(AnchorKind.FACE.wireId))
        assertNotNull("Detects sky horizon anchor", analysis.anchor(AnchorKind.SKY_HORIZON.wireId))
        assertNotNull("Detects subject anchor", analysis.anchor(AnchorKind.SUBJECT.wireId))

        val autoEdit = OnDeviceOpticalAnalyzer.computeAutoPrinterLights(analysis, Edit.NONE, testCatalog)
        assertTrue("Auto printer lights activates film", !autoEdit.noFilm)
        assertTrue("Creates anchor-bound dodge/burn masks", autoEdit.look.masks.isNotEmpty())

        val strips = OnDeviceOpticalAnalyzer.buildOfflineThreeStrips(analysis, Edit.NONE, testCatalog)
        assertEquals(3, strips.size)
        assertEquals(listOf("natural", "cinema", "auteur"), strips.map { it.id })
        assertTrue("Auteur strip selects B&W stock", testCatalog.film(strips[2].edit.film)?.bw == true)
    }

    @Test
    fun referenceColorMatcherMatchesMonochromeAndWarmReferencesWithMonotoneCurves() {
        val w = 32
        val h = 32
        val src = IntArray(w * h) { i ->
            val v = 30 + (i % w) * 6
            rgb(v, v + 5, v + 10)
        }
        val monoRef = IntArray(w * h) { i ->
            val v = if ((i / w) < 16) 28 else 225
            rgb(v, v, v)
        }
        val monoMatch = ReferenceColorMatcher.matchPixels(monoRef, w, h, src, w, h, Edit(), testCatalog)
        assertTrue(monoMatch.isMonochrome)
        assertTrue(testCatalog.film(monoMatch.matchedFilmId)?.bw == true)
        val pts = monoMatch.edit.look.curves.luma.points
        for (i in 1 until pts.size) {
            assertTrue("Strictly increasing curve X", pts[i].x > pts[i - 1].x)
            assertTrue("Monotone curve Y", pts[i].y >= pts[i - 1].y)
        }

        val warmGoldenRef = IntArray(w * h) { i ->
            val base = 60 + (i % w) * 5
            rgb((base + 45).coerceAtMost(250), (base + 20).coerceAtMost(235), (base - 25).coerceAtLeast(15))
        }
        val warmMatch = ReferenceColorMatcher.matchPixels(warmGoldenRef, w, h, src, w, h, Edit(), testCatalog)
        assertEquals("kodak_gold_200", warmMatch.matchedFilmId)
        assertTrue("Warm reference shifts temperature positive", warmMatch.edit.look.temperature > 0.0)
    }

    @Test
    fun recipeV4ParserValidatesMaterializesAnchorsRejectsDuplicateKeysAndInterpolates150Percent() {
        val px = IntArray(32 * 32) { rgb(150, 105, 85) }
        val analysis = OnDeviceOpticalAnalyzer.analyzePixels(px, 32, 32)
        val rawV4 = """
            ```json
            {
              "schema_version": 4,
              "overall_critique": "高反差暖调场景，建议保护高光并柔化肤色过渡。",
              "strips": [
                {
                  "id": "cinema",
                  "title": "霓虹电影",
                  "critique": "采用 CineStill 800T 突出钨丝灯光晕。",
                  "film_stock": "cinestill_800t",
                  "print_stock": "kodak_supra_endura",
                  "exposure_ev": -0.4,
                  "print_exposure": 1.12,
                  "y_shift": -0.15,
                  "m_shift": 0.08,
                  "grain_amount": 1.2,
                  "halation_amount": 1.5,
                  "camera_filter": "",
                  "look": {
                    "exposure": 0.1, "contrast": 15.0, "highlights": -25.0, "shadows": 10.0,
                    "temperature": -8.0, "tint": 4.0, "saturation": 6.0, "vibrance": 10.0,
                    "fade": 8.0, "vignette": -20.0
                  },
                  "anchor_masks": [
                    {"anchor_id": "anchor:subject", "exposure": -0.3, "contrast": 10.0, "inverted": true}
                  ]
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = DarkroomRecipeV4Parser.parse(rawV4, Edit(), testCatalog, analysis)
        assertEquals(1, parsed.strips.size)
        val strip = parsed.strips.single()
        assertEquals("cinestill_800t", strip.edit.film)
        assertEquals(-0.4, strip.edit.exposureEv, 1e-6)
        assertEquals(1, strip.edit.look.masks.size)

        // 0%, 100%, 150% interpolation
        val at0 = DarkroomRecipeV4Parser.interpolateEdit(Edit(), strip.edit, 0, testCatalog)
        assertEquals(Edit().film, at0.film)
        val at100 = DarkroomRecipeV4Parser.interpolateEdit(Edit(), strip.edit, 100, testCatalog)
        assertEquals("cinestill_800t", at100.film)
        assertEquals(15.0, at100.look.contrast, 1e-6)
        val at150 = DarkroomRecipeV4Parser.interpolateEdit(Edit(), strip.edit, 150, testCatalog)
        assertEquals(22.5, at150.look.contrast, 1e-6)

        // Duplicate key must throw
        val dupJson = """{"schema_version":4,"schema_version":4,"overall_critique":"x","strips":[]}"""
        var threw = false
        try {
            DarkroomRecipeV4Parser.parse(dupJson, Edit(), testCatalog, analysis)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Duplicate key rejected", threw)
    }

    @Test
    fun multimodalWireEncodersSupportAllTransportsWithVisionAndTextFallback() {
        val vision = SanitizedVisionImage("image/webp", "UklGRg==", 640, 480, 6)
        val chatEndpoint = EndpointConfig(
            id = "e1", revision = 1, label = "OpenAI",
            baseUrl = "https://api.openai.com/v1".toHttpUrl(),
            transport = AdvisorTransport.CHAT, dialect = AdvisorDialect.OPENAI, auth = AdvisorAuth.BEARER,
            schemaMode = AdvisorSchemaMode.JSON_OBJECT,
        )
        val binding = ModelBinding(id = "b1", revision = 1, endpointId = "e1", remoteModelId = "gpt-6-luna")
        val chatJson = MultimodalDirectorClient.encodeWireRequest(chatEndpoint, binding, "sys", "{\"k\":1}", vision)
        assertTrue(chatJson.contains("data:image/webp;base64,UklGRg=="))

        val anthropicEndpoint = EndpointConfig(
            id = "e2", revision = 1, label = "Anthropic",
            baseUrl = "https://api.anthropic.com/v1".toHttpUrl(),
            transport = AdvisorTransport.MESSAGES, dialect = AdvisorDialect.ANTHROPIC, auth = AdvisorAuth.X_API_KEY,
            requiredHeaders = mapOf("anthropic-version" to "2026-10-21"),
        )
        val anthBinding = ModelBinding(id = "b2", revision = 1, endpointId = "e2", remoteModelId = "claude-sonnet-5-5")
        val anthJson = MultimodalDirectorClient.encodeWireRequest(anthropicEndpoint, anthBinding, "sys", "{\"k\":1}", vision)
        assertTrue(anthJson.contains("\"media_type\":\"image/webp\""))

        val geminiEndpoint = EndpointConfig(
            id = "e3", revision = 1, label = "Google",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta".toHttpUrl(),
            transport = AdvisorTransport.GENERATE_CONTENT, dialect = AdvisorDialect.GOOGLE, auth = AdvisorAuth.X_GOOG_API_KEY,
        )
        val gemBinding = ModelBinding(id = "b3", revision = 1, endpointId = "e3", remoteModelId = "gemini-3.8-flash")
        val gemJson = MultimodalDirectorClient.encodeWireRequest(geminiEndpoint, gemBinding, "sys", "{\"k\":1}", vision)
        assertTrue(gemJson.contains("\"inlineData\""))
    }

    @Test
    fun rollCurationClustersBurstDuplicatesPicksSharpestAndNormalizesContinuity() {
        val w = 36
        val h = 36
        // Sharp checkerboard burst shot 1
        val sharpChecker = IntArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            val v = if (((x / 3) + (y / 3)) % 2 == 0) 185 else 75
            rgb(v, v, v)
        }
        // Slightly blurred duplicate of burst shot 1 (same macro structure -> small dHash distance)
        val softChecker = IntArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            val v = if (((x / 3) + (y / 3)) % 2 == 0) 140 else 115
            rgb(v, v, v)
        }
        // Severely underexposed cap-on frame
        val blackFrame = IntArray(w * h) { rgb(4, 4, 5) }

        val m1 = RollCurationEngine.measurePixels("f1", sharpChecker, w, h)
        val m2 = RollCurationEngine.measurePixels("f2", softChecker, w, h)
        val m3 = RollCurationEngine.measurePixels("f3", blackFrame, w, h)

        val decisions = RollCurationEngine.curateRoll(listOf(m1, m2, m3))
        assertEquals(3, decisions.size)
        assertEquals("Sharpest burst frame picked", 1, decisions[0].pick)
        assertEquals("Soft burst duplicate linked to f1", "f1", decisions[1].duplicateOf)
        assertEquals("Cap-on dark frame rejected", -1, decisions[2].pick)

        val continuity = RollCurationEngine.computeRollContinuity(listOf(
            m1.copy(medianLuma = 0.30, miredShift = 0.25),
            m2.copy(medianLuma = 0.48, miredShift = 0.0),
            m3.copy(id = "f4", medianLuma = 0.64, miredShift = -0.20),
        ))
        assertTrue("Dark frame lifted positively", continuity[0].exposureEvDelta > 0.15)
        assertTrue("Bright frame pulled negatively", continuity[2].exposureEvDelta < -0.15)
        assertTrue("Warm frame cooled via negative yShift", continuity[0].yShiftDelta < -0.05)
    }
}
