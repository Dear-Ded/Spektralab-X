package com.dearded.spektralab

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class P2FeaturesTest {

    @Test
    fun `C-41 negative inversion removes integral orange mask and differential gamma imbalance`() {
        val w = 40
        val h = 40
        val rgb = FloatArray(w * h * 3)
        // Simulate real C-41 orange mask base transmittance B = (0.72, 0.36, 0.18)
        // and differential channel gammas (0.60, 0.68, 0.76) across a neutral greyscale ramp.
        val base = floatArrayOf(0.72f, 0.36f, 0.18f)
        val gammas = floatArrayOf(0.60f, 0.68f, 0.76f)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val u = x.toFloat() / (w - 1).toFloat() // 0 = scene shadow (film base), 1 = scene highlight
                val idx = (y * w + x) * 3
                for (c in 0..2) {
                    val density = u * 1.4f * gammas[c]
                    rgb[idx + c] = (base[c] * 10.0.pow(-density.toDouble())).toFloat()
                }
            }
        }

        NegativeInversion.invertProPhotoRgbInPlace(
            rgb = rgb,
            width = w,
            height = h,
            enabled = true,
            mode = NegativeScanMode.COLOR_C41,
            contrast = 1.0,
        )

        // Leftmost interior column (unexposed orange film base) -> clean dark shadow near 0
        val shadowIdx = (20 * w + 4) * 3
        for (c in 0..2) {
            assertTrue("Expected shadow < 0.03, got ${rgb[shadowIdx + c]}", rgb[shadowIdx + c] < 0.03f)
        }

        // Mid-frame neutral grey (x = 20) -> balanced R/G/B without strong orange/cyan cast
        val midIdx = (20 * w + 20) * 3
        val mr = rgb[midIdx]
        val mg = rgb[midIdx + 1]
        val mb = rgb[midIdx + 2]
        assertTrue("Midtone should be positive ($mr, $mg, $mb)", mr in 0.10f..0.45f)
        assertTrue("Orange mask should be neutralized: |$mr - $mb| <= 0.05", abs(mr - mb) <= 0.05f)
        assertTrue("Green/Blue neutral balance: |$mg - $mb| <= 0.05", abs(mg - mb) <= 0.05f)

        // Rightmost interior column (dense negative highlight) -> bright positive highlight near 1.0
        val hiIdx = (20 * w + 35) * 3
        assertTrue("Highlight should invert bright (> 0.80), got ${rgb[hiIdx]}", rgb[hiIdx] > 0.80f)
    }

    @Test
    fun `BW negative inversion outputs strictly achromatic positive channels and handles NaN safely`() {
        val w = 20
        val h = 20
        val rgb = FloatArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = (y * w + x) * 3
                val t = 0.80f - 0.72f * (x.toFloat() / (w - 1).toFloat())
                rgb[idx] = t * 1.1f
                rgb[idx + 1] = t * 0.95f
                rgb[idx + 2] = t * 0.80f
            }
        }
        rgb[0] = Float.NaN

        NegativeInversion.invertProPhotoRgbInPlace(
            rgb = rgb,
            width = w,
            height = h,
            enabled = true,
            mode = NegativeScanMode.BW,
            contrast = 1.15,
        )

        for (i in 0 until w * h) {
            val r = rgb[3 * i]
            val g = rgb[3 * i + 1]
            val b = rgb[3 * i + 2]
            assertTrue(r.isFinite() && g.isFinite() && b.isFinite())
            assertEquals(r, g, 1e-6f)
            assertEquals(g, b, 1e-6f)
        }
        assertTrue(rgb[(10 * w + 18) * 3] > rgb[(10 * w + 2) * 3])
    }

    @Test
    fun `negative inversion sampling is not locked to one checkerboard phase`() {
        // 320x320 board, gate = [32, 288) = 256x256 = 65536 px, so the sampling stride is 2 from an
        // even origin. The old fixed grid therefore always had x + y even and read ONE checker value.
        val n = 320
        val lo = 0.1f
        val hi = 0.8f
        val g0 = n / 10
        val g1 = n - n / 10
        for (phase in 0..1) {
            val rgb = FloatArray(n * n * 3)
            for (y in 0 until n) for (x in 0 until n) {
                val v = if (((x + y + phase) and 1) == 1) hi else lo
                val i = (y * n + x) * 3
                rgb[i] = v
                rgb[i + 1] = v
                rgb[i + 2] = v
            }
            val input = rgb.copyOf()

            // Precondition: the old stride-2 grid hits exactly one phase of this board.
            val oldHits = IntArray(2)
            for (y in g0 until g1 step 2) for (x in g0 until g1 step 2) oldHits[(x + y + phase) and 1]++
            assertTrue("old grid should read a single phase (phase=$phase): ${oldHits.toList()}", oldHits[0] == 0 || oldHits[1] == 0)

            // Independent reference: every pixel of the gate, sorted; no reuse of the production sampler.
            val gate = FloatArray((g1 - g0) * (g1 - g0))
            var k = 0
            for (y in g0 until g1) for (x in g0 until g1) gate[k++] = input[(y * n + x) * 3]
            gate.sort()
            fun pct(q: Double): Float = gate[(q * (gate.size - 1) + 0.5).toInt()]
            val refBase = pct(0.985)
            val refLo = pct(0.010)
            val refD = kotlin.math.log10(refBase / refLo)
            assertEquals("reference base, phase=$phase", hi, refBase, 0f)
            assertEquals("reference low, phase=$phase", lo, refLo, 0f)

            NegativeInversion.invertProPhotoRgbInPlace(
                rgb = rgb,
                width = n,
                height = n,
                enabled = true,
                mode = NegativeScanMode.COLOR_C41,
                contrast = 1.0,
            )

            // Per-pixel match against the reference (hi -> 0, lo -> 1). Old sampler: phase 0 gives all
            // zeros (base = lo), phase 1 gives 1.325 on the lo cells (base = hi, span floored to 0.25).
            var bad = 0
            var firstBad = -1
            for (p in 0 until n * n) for (c in 0..2) {
                val u = (kotlin.math.log10(refBase / input[p * 3 + c]) / refD).coerceIn(0f, 1f)
                val expected = u.pow(2.2f)
                val actual = rgb[p * 3 + c]
                if (!actual.isFinite() || abs(expected - actual) > 1e-5f) {
                    if (firstBad < 0) firstBad = p * 3 + c
                    bad++
                }
            }
            assertEquals("phase=$phase: $bad samples differ from full-gate reference (first at index $firstBad)", 0, bad)
        }
    }

    @Test
    fun `Edit negative scan roundtrips wire JSON, keeps default JSON clean, and pastes across rolls`() {
        val defaultJson = Edit().toJson()
        assertFalse(defaultJson.has("x_negative_scan"))
        assertFalse(defaultJson.has("x_negative_mode"))
        assertFalse(defaultJson.has("x_negative_contrast"))

        val negEdit = Edit.NONE.copy(
            negativeScan = true,
            negativeScanMode = NegativeScanMode.BW,
            negativeScanContrast = 1.15,
        )
        val wire = negEdit.toJson()
        assertEquals(true, wire.getBoolean("x_negative_scan"))
        assertEquals("bw", wire.getString("x_negative_mode"))
        assertEquals(1.15, wire.getDouble("x_negative_contrast"), 1e-6)

        val restored = Edit.fromParams(JSONObject(wire.toString()), Edit.NONE)
        assertEquals(true, restored.negativeScan)
        assertEquals(NegativeScanMode.BW, restored.negativeScanMode)
        assertEquals(1.15, restored.negativeScanContrast, 1e-6)
        assertTrue(restored.sameNegativeScanAs(negEdit))
        assertFalse(restored.sameNegativeScanAs(Edit.NONE))
        assertFalse(restored.sameRenderInputAs(Edit.NONE))

        val catalog = Catalog(
            films = listOf(Stock("kodak_portra_400", "Kodak Portra 400", positive = false, bw = false, targetPrint = "kodak_supra_endura")),
            papers = listOf(Stock("kodak_supra_endura", "Kodak Supra Endura", positive = false, bw = false, targetPrint = null)),
        )
        val frame = Frame(
            id = "f1", uri = "content://test/1", name = "roll_01.dng", size = 100L,
            date = 1L, mime = "image/x-adobe-dng", raw = true, width = 4000, height = 2667,
        )
        val pasted = pasteLook(
            target = Sidecar(Edit.NONE),
            frame = frame,
            from = CopiedLook(negEdit, 5500.0, 0.0, "roll_00.dng"),
            groups = setOf(LookGroup.FILM_PAPER),
            catalog = catalog,
        )
        assertTrue(pasted.edit.negativeScan)
        assertEquals(NegativeScanMode.BW, pasted.edit.negativeScanMode)
        assertEquals(1.15, pasted.edit.negativeScanContrast, 1e-6)

        val changes = changesOf(negEdit, catalog)
        val negChange = changes.first { it.name == tr("底片翻拍反转") }
        val resetEdit = negChange.reset(negEdit)
        assertFalse(resetEdit.negativeScan)
        assertEquals(1.0, resetEdit.negativeScanContrast, 1e-6)
    }

    @Test
    fun `WatchFolderManager filters supported camera files and covers SAF tree grants`() {
        assertTrue(WatchFolderManager.isSupportedPhotoDocument("DSC01234.ARW", "application/octet-stream"))
        assertTrue(WatchFolderManager.isSupportedPhotoDocument("IMG_2026.DNG", null))
        assertTrue(WatchFolderManager.isSupportedPhotoDocument("SCAN_001.TIFF", "image/tiff"))
        assertTrue(WatchFolderManager.isSupportedPhotoDocument("IMG_001.HEIC", "image/heic"))
        assertFalse(WatchFolderManager.isSupportedPhotoDocument(".trashed-123-DSC01.JPG", "image/jpeg"))
        assertFalse(WatchFolderManager.isSupportedPhotoDocument("Portra_Warm.spklook", "application/zip"))
        assertFalse(WatchFolderManager.isSupportedPhotoDocument("kodak_hald_64.png", "image/png"))
        assertFalse(WatchFolderManager.isSupportedPhotoDocument("Camera", "vnd.android.document/directory"))

        assertEquals(
            "100MSDCF",
            WatchFolderManager.fallbackFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2F100MSDCF"),
        )

        val held = setOf("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera")
        val childUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera/document/primary%3ADCIM%2FCamera%2FDSC0001.ARW"
        val otherUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2FDSC0001.ARW"
        assertTrue(FrameStore.isCoveredByHeldGrants(childUri, held))
        assertFalse(FrameStore.isCoveredByHeldGrants(otherUri, held))
    }

    @Test
    fun `LightBox C-41 and BW negative matrices invert tones with authentic film base masks`() {
        val c41 = c41NegativeMatrixValues()
        // Unexposed shadow (0, 0, 0) -> warm C-41 orange film base (R > G > B)
        val (br, bg, bb) = applyColorMatrix255(c41, 0, 0, 0)
        assertTrue("Expected warm orange base, got ($br, $bg, $bb)", br > 230 && bg in 140..170 && bb in 75..105)
        assertTrue(br > bg && bg > bb)

        // Bright sky highlight (255, 255, 255) -> dense dark negative dye
        val (hr, hg, hb) = applyColorMatrix255(c41, 255, 255, 255)
        assertTrue("Expected dense dark highlight, got ($hr, $hg, $hb)", hr < 20 && hg < 15 && hb < 10)

        // B&W negative matrix produces strictly achromatic inverted silver densities
        val bw = bwNegativeMatrixValues()
        val (sr, sg, sb) = applyColorMatrix255(bw, 30, 120, 210)
        assertEquals(sr, sg)
        assertEquals(sg, sb)
        val (darkR, _, _) = applyColorMatrix255(bw, 240, 240, 240)
        val (lightR, _, _) = applyColorMatrix255(bw, 10, 10, 10)
        assertTrue(lightR > darkR)
    }
}
