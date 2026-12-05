package com.dearded.spektralab

import android.content.SharedPreferences
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.ReferenceColorMatcher
import com.dearded.spektralab.advisor.director.SceneMood
import com.dearded.spektralab.advisor.preferences.AestheticTwin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V05CoreUnitTest {

    private val catalog = Catalog(
        films = listOf(
            Stock("kodak_portra_400", "Kodak Portra 400", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("kodak_gold_200", "Kodak Gold 200", positive = false, bw = false, targetPrint = "kodak_portra_endura"),
            Stock("kodak_ultramax_400", "Kodak UltraMax 400", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("cinestill_800t", "CineStill 800T", positive = false, bw = false, targetPrint = "kodak_2383"),
            Stock("fujifilm_pro_400h", "Fujifilm Pro 400H", positive = false, bw = false, targetPrint = "fujifilm_crystal_archive_typeii"),
            Stock("fujifilm_velvia_100", "Fujifilm Velvia 100", positive = true, bw = false, targetPrint = null),
            Stock("kodak_ektachrome_100", "Kodak Ektachrome 100", positive = true, bw = false, targetPrint = null),
            Stock("fujifilm_neopan_acros_100_ii", "Fujifilm Neopan Acros 100 II", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc"),
            Stock("ilford_hp5_plus_400", "Ilford HP5 Plus 400", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc"),
        ),
        papers = listOf(
            Stock("kodak_supra_endura", "Kodak Supra Endura", positive = false, bw = false, targetPrint = null),
            Stock("kodak_portra_endura", "Kodak Portra Endura", positive = false, bw = false, targetPrint = null),
            Stock("kodak_2383", "Kodak 2383", positive = false, bw = false, targetPrint = null),
            Stock("fujifilm_crystal_archive_typeii", "Fujifilm Crystal Archive Type II", positive = false, bw = false, targetPrint = null),
            Stock("ilford_multigrade_iv_rc", "Ilford Multigrade IV RC", positive = false, bw = true, targetPrint = null),
        ),
    )

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)

    @Test
    fun sceneBundlesApplyPairedBordersOrColourOnlyAndKeepBuiltinFirst() {
        assertEquals("lab_gold", Style.ALL.first().id)
        val sceneStyles = Style.ALL.filter { it.group == "场景套组" }
        assertEquals(6, sceneStyles.size)

        for (style in sceneStyles) {
            assertNotNull("Scene bundle ${style.id} must name a borderId", style.borderId)
            assertNotNull("Border ${style.borderId} must exist in Borders", Borders.byId(style.borderId!!))
            val withBorder = style.applyTo(Edit.NONE, catalog, srcW = 1600, srcH = 1200, includeBorder = true)!!
            assertFalse(withBorder.noFilm)
            assertEquals(style.borderId, withBorder.borderId)

            val colourOnly = style.applyTo(Edit.NONE, catalog, srcW = 1600, srcH = 1200, includeBorder = false)!!
            assertFalse(colourOnly.noFilm)
            assertEquals("none", colourOnly.borderId)
        }
    }

    @Test
    fun overscanPairWireAnd37By24GateGeometryRoundTripCleanly() {
        assertEquals(37.0 / 24.0, Edit.HALF_PAIR_GATE, 1e-9)
        assertEquals(37.0 / 24.0, HalfFrameDiptych.LONG_PX.toDouble() / HalfFrameDiptych.SHORT_PX.toDouble(), 1e-9)
        assertEquals(HalfFrameDiptych.LONG_PX, HalfFrameDiptych.FRAME_ALONG_PX * 2 + HalfFrameDiptych.SEPTUM_PX)

        // Default Edit omits overscan_pair & date_imprint_text_b so legacy wire stays byte-identical
        val defaultJson = Edit().toJson()
        assertFalse(defaultJson.has("overscan_pair"))
        assertFalse(defaultJson.has("date_imprint_text_b"))

        val preset = Borders.byId("edge_half_pair")!!
        val paired = catalog.normalize(
            Edit.withBorder(Edit(), preset, 2590, 1680).copy(
                dateImprint = true,
                dateText = "'26 5 16",
                dateTextB = "'26 5 17",
            )
        )
        assertTrue(paired.filmEdge)
        assertTrue(paired.edgePair)
        assertEquals("135_half", paired.edgeFormat)
        assertEquals(1.0, paired.cropW, 1e-4)
        assertEquals(1.0, paired.cropH, 1e-4)

        val wire = paired.toJson()
        assertTrue(wire.getBoolean("overscan_pair"))
        assertEquals("'26 5 17", wire.getString("date_imprint_text_b"))

        val restored = Edit.fromParams(wire, Edit())
        assertTrue(restored.edgePair)
        assertEquals("'26 5 17", restored.dateTextB)

        // Switching to standard 135 format clears overscan_pair so C++ engine never rejects delta
        val single135 = catalog.normalize(Edit.withFilmEdge(paired, 2590, 1680, on = true, format = "135"))
        assertFalse(single135.edgePair)
        assertFalse(single135.delta(paired).getBoolean("overscan_pair"))
    }

    @Test
    fun skinSafePartialOtTrimsScreenshotBordersAndProtectsPortraitsFromGreenCast() {
        val rw = 60
        val rh = 60
        val forestWithWhiteBorder = IntArray(rw * rh) { idx ->
            val x = idx % rw
            val y = idx / rh
            if (x < 8 || x >= rw - 8 || y < 8 || y >= rh - 8) rgb(255, 255, 255)
            else rgb(34, 138, 48)
        }
        val sw = 48
        val sh = 48
        val portraitTarget = IntArray(sw * sh) { idx ->
            val x = idx % sw
            val y = idx / sh
            val d2 = (x - 24) * (x - 24) + (y - 22) * (y - 22)
            if (d2 <= 110) rgb(214, 162, 134) else rgb(112, 114, 118)
        }

        val guarded = ReferenceColorMatcher.matchPixels(
            forestWithWhiteBorder, rw, rh,
            portraitTarget, sw, sh,
            Edit(), catalog,
            protectSkin = true,
        )
        assertTrue(guarded.trimmedBorders)
        assertTrue(guarded.skinProtected)
        assertTrue("mShift clamped (${guarded.edit.mShift})", guarded.edit.mShift <= 0.05)
        assertTrue("Look tint clamped (${guarded.edit.look.tint})", guarded.edit.look.tint >= -5.0)

        val unguarded = ReferenceColorMatcher.matchPixels(
            forestWithWhiteBorder, rw, rh,
            portraitTarget, sw, sh,
            Edit(), catalog,
            protectSkin = false,
        )
        assertFalse(unguarded.skinProtected)
        assertTrue("Unguarded forest match pulls greener than skin-guarded match", unguarded.edit.look.tint < guarded.edit.look.tint)

        // Indoor warm tungsten portrait vs outdoor golden hour
        val indoorWarm = IntArray(48 * 48) { idx ->
            val x = idx % 48
            val y = idx / 48
            val d2 = (x - 24) * (x - 24) + (y - 24) * (y - 24)
            if (d2 <= 120) rgb(225, 162, 108) else rgb(128, 88, 52)
        }
        val an = OnDeviceOpticalAnalyzer.analyzePixels(indoorWarm, 48, 48)
        assertEquals(SceneMood.INDOOR_WARM_PORTRAIT, an.mood)
        val rescued = OnDeviceOpticalAnalyzer.computeAutoPrinterLights(an, Edit.NONE, catalog)
        assertTrue(rescued.yShift < -0.05)
    }

    @Test
    fun aestheticTwinLearnsEmaAndSynthesizesPersonalStrip() {
        val prefs = InMemoryPrefs()
        val twin = AestheticTwin(prefs)
        assertFalse(twin.profile().unlocked)

        val custom = Edit(
            film = "cinestill_800t",
            paper = "kodak_2383",
            exposureEv = -0.4,
            yShift = -0.15,
            grainAmount = 1.4,
            halationAmount = 1.6,
            look = Look(contrast = 16.0, fade = 14.0),
        )
        repeat(3) { twin.observe(custom, catalog) }
        assertTrue(twin.profile().unlocked)
        assertEquals("cinestill_800t", twin.profile().favoriteColorFilm)
        assertEquals(-0.4, twin.profile().exposureEv, 0.02)

        val neutralScene = IntArray(32 * 32) { rgb(118, 114, 110) }
        val an = OnDeviceOpticalAnalyzer.analyzePixels(neutralScene, 32, 32)
        val personal = twin.buildPersonalStrip(an, Edit.NONE, catalog)
        assertNotNull(personal)
        assertEquals("cinestill_800t", personal!!.edit.film)

        twin.reset()
        assertFalse(twin.profile().unlocked)
    }

    @Test
    fun spk3CompactCodecAndPureKotlinQrMatrixRoundTripAcrossVersions() {
        for (style in listOf(
            Style.ALL.first { it.id == "lab_gold" },
            Style.ALL.first { it.id == "cine_night" },
            Style.ALL.first { it.id == "bw_silver" },
            Style.ALL.first { it.id == "scene_polaroid_gold" },
        )) {
            val applied = style.applyTo(Edit(), catalog)!!
            val look = applied.savedStyle(style.name)
            val uri = SpkQrCodec.encodeUri(look)
            assertTrue("SPK3 URI length=${uri.length} < 140 for ${style.id}", uri.length < 140)
            val qr = SpkQrCodec.encodeQr(uri)
            assertTrue("QR grid size=${qr.size} fits V1..V6", qr.size in 21..45)
            val decodedUri = SpkQrCodec.decodeQrMatrix(qr)
            assertEquals("Exact QR matrix decode for ${style.id}", uri, decodedUri)
            val restored = SpkQrCodec.decodeUri(decodedUri!!)
            assertEquals(style.name, restored.name)
            assertEquals(applied.film, restored.engine.film)
            assertEquals(applied.paper, restored.engine.paper)
            assertEquals(applied.exposureEv, restored.engine.exposureEv!!, 0.051)
        }
    }

    @Test
    fun ultraHdrSplicePreservesTrailingSecondaryStreamAndReplacesPrimaryExifOnly() {
        val fakePrimaryAndMpf = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            // Existing APP1 Exif\0\0 (len = 10: 0x00, 0x0A, 'E','x','i','f',0,0, 0x12, 0x34)
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0A,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0, 0x12, 0x34,
            // XMP APP1 hdrgm (len = 8: 0x00, 0x08, 'h','t','t','p', 0xAA, 0xBB) — MUST survive!
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x08,
            'h'.code.toByte(), 't'.code.toByte(), 't'.code.toByte(), 'p'.code.toByte(), 0xAA.toByte(), 0xBB.toByte(),
            // SOS + scan + primary EOI + secondary GainMap JPEG SOI..EOI
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x55, 0xFF.toByte(), 0xD9.toByte(),
            0xFF.toByte(), 0xD8.toByte(), 0x99.toByte(), 0xFF.toByte(), 0xD9.toByte(),
        )
        val newExif = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0B,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0, 0x77, 0x66, 0x55,
        )
        val spliced = UltraHdrWriter.spliceExifAtStartOfJpeg(fakePrimaryAndMpf, newExif)
        assertEquals(fakePrimaryAndMpf.size - 12 + newExif.size, spliced.size)
        // Starts with SOI + newExif + intact XMP APP1 + intact trailing GainMap EOI
        assertEquals(newExif.toList(), UltraHdrWriter.extractExifApp1Segment(spliced)?.toList())
        assertEquals(0xFF.toByte(), spliced[spliced.size - 2])
        assertEquals(0xD9.toByte(), spliced[spliced.size - 1])
    }

    @Test
    fun everyChineseTrLiteralInMainSourceTreeIsPresentInEnglishCatalog() {
        val srcRoot = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val trCall = Regex("""\btr\(\s*"((?:[^"\\]|\\.)*)"""")
        val han = Regex("""[\u3400-\u9fff]""")
        val missing = LinkedHashSet<String>()
        srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "EnglishCatalog.kt" }.forEach { file ->
            val text = file.readText()
            for (m in trCall.findAll(text)) {
                val raw = m.groupValues[1]
                    .replace("\\\"", "\"")
                    .replace("\\n", "\n")
                if (han.containsMatchIn(raw) && raw !in EnglishCatalog.text) {
                    missing += "${file.name}: $raw"
                }
            }
        }
        assertTrue("Missing EnglishCatalog entries:\n${missing.joinToString("\n")}", missing.isEmpty())

        // Also check built-in Style names, inspirations, and Borders labels/hints
        for (s in Style.ALL) {
            if (han.containsMatchIn(s.name)) {
                assertTrue("Missing style name in EnglishCatalog: ${s.name}", s.name in EnglishCatalog.text)
            }
            if (han.containsMatchIn(s.inspiredBy)) {
                assertTrue("Missing style inspiration in EnglishCatalog: ${s.inspiredBy}", s.inspiredBy in EnglishCatalog.text)
            }
        }
        for (b in Borders.PRESETS) {
            val labelField = BorderPreset::class.java.getDeclaredField("labelText").apply { isAccessible = true }.get(b) as String
            val hintField = BorderPreset::class.java.getDeclaredField("hintText").apply { isAccessible = true }.get(b) as String
            if (han.containsMatchIn(labelField)) {
                assertTrue("Missing border label in EnglishCatalog: $labelField", labelField in EnglishCatalog.text)
            }
            if (han.containsMatchIn(hintField)) {
                assertTrue("Missing border hint in EnglishCatalog: $hintField", hintField in EnglishCatalog.text)
            }
        }
    }

    @Test
    fun offlinePromptInterpreterAndSmartFixesWorkMultiTurnAndProduceReadableDiffs() {
        val analysis = com.dearded.spektralab.advisor.director.OpticalAnalysis(
            sampleWidth = 120,
            sampleHeight = 90,
            zoneFractions = listOf(0.05, 0.08, 0.12, 0.15, 0.20, 0.15, 0.10, 0.08, 0.04, 0.03),
            dynamicRangeStops = 7.2,
            medianLuma = 0.42,
            highlightClipFraction = 0.06,
            shadowClipFraction = 0.12,
            miredShift = 0.28,
            tintShift = 0.04,
            meanChroma = 0.08,
            sharpnessScore = 0.65,
            mood = com.dearded.spektralab.advisor.director.SceneMood.INDOOR_WARM_PORTRAIT,
            anchors = listOf(
                com.dearded.spektralab.advisor.director.SpatialAnchor(
                    id = com.dearded.spektralab.advisor.director.AnchorKind.FACE.wireId,
                    kind = com.dearded.spektralab.advisor.director.AnchorKind.FACE,
                    cx = 0.5, cy = 0.4, rx = 0.18, ry = 0.22, meanLuma = 0.34, confidence = 0.9,
                ),
                com.dearded.spektralab.advisor.director.SpatialAnchor(
                    id = com.dearded.spektralab.advisor.director.AnchorKind.SKY_HORIZON.wireId,
                    kind = com.dearded.spektralab.advisor.director.AnchorKind.SKY_HORIZON,
                    cx = 0.5, cy = 0.15, rx = 0.5, ry = 0.15, ax = 0.5, ay = 0.0, bx = 0.5, by = 0.35,
                    meanLuma = 0.78, confidence = 0.85,
                ),
            ),
        )
        val suggested = com.dearded.spektralab.advisor.director.SmartFixEngine.suggestFixes(analysis)
        assertTrue(com.dearded.spektralab.advisor.director.SmartFixKind.LIFT_FACE in suggested)
        assertTrue(com.dearded.spektralab.advisor.director.SmartFixKind.BURN_SKY in suggested)
        assertTrue(com.dearded.spektralab.advisor.director.SmartFixKind.FIX_CAST in suggested)

        val base = Edit()
        val fixed = com.dearded.spektralab.advisor.director.SmartFixEngine.applyFixes(
            base,
            setOf(
                com.dearded.spektralab.advisor.director.SmartFixKind.LIFT_FACE,
                com.dearded.spektralab.advisor.director.SmartFixKind.BURN_SKY,
            ),
            analysis,
            catalog,
        )
        assertEquals(2, fixed.look.masks.size)

        val turn1 = com.dearded.spektralab.advisor.director.OfflinePromptInterpreter.interpret(
            "日系清透人像", base, analysis, catalog
        )
        assertTrue(turn1.matched)
        assertTrue(turn1.edit.exposureEv > base.exposureEv)

        val turn2 = com.dearded.spektralab.advisor.director.OfflinePromptInterpreter.interpret(
            "再暖一点，加高光光晕", turn1.edit, analysis, catalog
        )
        assertTrue(turn2.matched)
        assertTrue(turn2.edit.look.temperature > turn1.edit.look.temperature)
        assertTrue(turn2.edit.halationActive && turn2.edit.halationAmount > turn1.edit.halationAmount)

        val diffs = com.dearded.spektralab.advisor.director.EditDiffSummary.describe(base, turn2.edit, catalog)
        assertTrue("Expected non-empty human-readable diff tags", diffs.isNotEmpty())
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in map
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { staged[key] = values }
            override fun putInt(key: String, value: Int) = apply { staged[key] = value }
            override fun putLong(key: String, value: Long) = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float) = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }
            override fun remove(key: String) = apply { staged[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in staged) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
