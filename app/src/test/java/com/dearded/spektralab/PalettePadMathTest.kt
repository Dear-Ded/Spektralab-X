package com.dearded.spektralab

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PalettePadMathTest {
    private val catalog = Catalog(
        films = Style.ALL.map { it.film }.distinct().map {
            Stock(it, it, positive = it.contains("provia") || it.contains("velvia") || it.contains("ektachrome") || it.contains("kodachrome"),
                bw = it.contains("acros") || it.contains("tri_x") || it.contains("hp5") || it.contains("tmax"),
                targetPrint = "kodak_supra_endura")
        },
        papers = Style.ALL.map { it.paper }.distinct().map {
            Stock(it, it, positive = false, bw = it.contains("multigrade"), targetPrint = null)
        },
    )

    @Test
    fun padAxisHasZeroDeadZoneAcrossFullRangeForAsymmetricHomes() {
        for (home in listOf(-85.0, -71.0, -25.0, 0.0, 35.0, 75.0)) {
            assertEquals(0.0, Look.padAxis(home, home), 0.0)
            assertEquals(-1.0, Look.padAxis(-100.0, home), 1e-12)
            assertEquals(1.0, Look.padAxis(100.0, home), 1e-12)

            var prev = Look.padAxis(-100.0, home)
            for (step in -95..100 step 5) {
                val curr = Look.padAxis(step.toDouble(), home)
                assertTrue("non-monotonic at home=$home step=$step ($prev -> $curr)", curr > prev)
                prev = curr
            }
        }
    }

    @Test
    fun offCenterBuiltInStyleResolvesExactDesignAtHomeAndMovesSmoothlyEverywhere() {
        val bleach = Style.ALL.first { it.id == "cam_bleach" }
        val (tHome, cHome) = Style.PAD_HOMES.getValue("cam_bleach")
        assertTrue(cHome < -50.0) // -71.0: previously had a 71-unit dead zone on +29..+100!

        val applied = bleach.applyTo(Edit.NONE, catalog)!!.look
        assertEquals(tHome, applied.tone, 0.0)
        assertEquals(cHome, applied.colour, 0.0)
        assertEquals(bleach.look.resolved(), applied.resolved())

        // Dragging colour across +30..+100 (formerly clamped flat at c = +1.0) must keep increasing saturation.
        val satAt30 = applied.copy(colour = 30.0).resolved().saturation
        val satAt65 = applied.copy(colour = 65.0).resolved().saturation
        val satAt100 = applied.copy(colour = 100.0).resolved().saturation
        assertTrue("expected strictly increasing saturation: $satAt30 < $satAt65 < $satAt100", satAt30 < satAt65 && satAt65 < satAt100)
    }

    @Test
    fun styleAtStrengthScalesPadHomesProportionallyAndMatchesAppliedEdit() {
        for (id in listOf("cam_bleach", "lab_gold", "bw_hicon", "ph_bright")) {
            val style = Style.ALL.first { it.id == id }
            val (fullT, fullC) = Style.PAD_HOMES.getValue(id)

            val atZero = style.atStrength(0.0).applyTo(Edit.NONE, catalog)!!
            assertEquals(0.0, atZero.look.toneHome, 0.0)
            assertEquals(0.0, atZero.look.colourHome, 0.0)
            assertEquals(0.0, atZero.look.tone, 0.0)
            assertEquals(0.0, atZero.look.colour, 0.0)
            assertTrue(atZero.look.neutral)
            assertTrue(style.atStrength(0.0).matches(atZero, catalog))

            val half = style.atStrength(0.5)
            val atHalf = half.applyTo(Edit.NONE, catalog)!!
            assertEquals(Math.round(fullT * 0.5).toDouble(), atHalf.look.toneHome, 0.0)
            assertEquals(Math.round(fullC * 0.5).toDouble(), atHalf.look.colourHome, 0.0)
            assertEquals(atHalf.look.toneHome, atHalf.look.tone, 0.0)
            assertEquals(atHalf.look.colourHome, atHalf.look.colour, 0.0)
            assertEquals(style.look.finishAt(0.5).resolved(), atHalf.look.resolved())
            assertTrue(half.matches(atHalf, catalog))
        }
    }

    @Test
    fun lookFromJsonClampsOutOfDomainScalarsWhilePreservingValidExtremes() {
        val hostile = JSONObject()
            .put("format", 2)
            .put("exposure", 99.0)
            .put("brightness", -125.0) // -125 previously caused 1 / (1 - 1.0) = Inf in layer2.cpp
            .put("contrast", -250.0)
            .put("temperature", 500.0)
            .put("tint", -500.0)
            .put("saturation", 300.0)
            .put("vibrance", -300.0)
            .put("highlights", 400.0)
            .put("shadows", -400.0)
            .put("blackPoint", -20.0)
            .put("whitePoint", 95.0)
            .put("fade", 180.0)
            .put("vignette", -180.0)
            .put("vignetteMid", -10.0)
            .put("palette", 250.0)
            .put("lut", "lut_test")
            .put("lutStrength", 4.0)
        val clamped = Look.fromJson(hostile)
        assertEquals(5.0, clamped.exposure, 0.0)
        assertEquals(-100.0, clamped.brightness, 0.0)
        assertEquals(-100.0, clamped.contrast, 0.0)
        assertEquals(100.0, clamped.temperature, 0.0)
        assertEquals(-100.0, clamped.tint, 0.0)
        assertEquals(100.0, clamped.saturation, 0.0)
        assertEquals(-100.0, clamped.vibrance, 0.0)
        assertEquals(100.0, clamped.highlights, 0.0)
        assertEquals(-100.0, clamped.shadows, 0.0)
        assertEquals(0.0, clamped.blackPoint, 0.0)
        assertEquals(50.0, clamped.whitePoint, 0.0)
        assertEquals(100.0, clamped.fade, 0.0)
        assertEquals(-100.0, clamped.vignette, 0.0)
        assertEquals(0.0, clamped.vignetteMid, 0.0)
        assertEquals(100.0, clamped.palette, 0.0)
        assertEquals(1.0, clamped.lutStrength, 0.0)

        val validExtreme = Look(exposure = -5.0, brightness = -100.0, contrast = 100.0)
        assertEquals(validExtreme, Look.fromJson(validExtreme.toJson()))
    }

    @Test
    fun cubeExportAndProPhotoLayer2BakeClampOutOfRangeEntries() {
        val inRange = Lut3.identity(2)
        assertSame(inRange, LutBake.forLayer2(inRange, SpkLut.SPACE_PROPHOTO))

        val unclipped = Lut3.identity(2).also {
            it.data[0] = -0.25f
            it.data[1] = 1.75f
            it.data[2] = Float.NaN
        }
        val baked = LutBake.forLayer2(unclipped, SpkLut.SPACE_PROPHOTO)
        assertEquals(0f, baked.data[0], 0f)
        assertEquals(1f, baked.data[1], 0f)
        assertEquals(0f, baked.data[2], 0f)
        assertTrue(baked.data.all { it in 0f..1f })

        val parsedCube = CubeFile.parse(String(unclipped.toCube("clamped"), Charsets.US_ASCII)).threeD!!
        assertArrayEquals(baked.data, parsedCube.data, 1e-6f)
    }
}
