package com.dearded.spektralab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class P1FeaturesTest {

    @Test
    fun tileSpansMaintainExactPartitionOfUnityAcrossArbitraryDimensions() {
        val widths = listOf(512, 1920, 1921, 2048, 2050, 3840, 4032, 6000, 8192)
        for (total in widths) {
            val spans = TiledRenderMath.makeTileSpans(total, tileSize = 1920, overlap = 128)
            assertTrue("spans non-empty for $total", spans.isNotEmpty())
            assertEquals(0, spans.first().start)
            assertEquals(total, spans.last().start + spans.last().len)
            val weights = DoubleArray(total)
            for (span in spans) {
                assertTrue(span.len <= 1920 + 128)
                for (lx in 0 until span.len) {
                    val w = TiledRenderMath.tileWeight1D(lx, span)
                    assertTrue("weight in [0,1]", w in -1e-9..(1.0 + 1e-9))
                    weights[span.start + lx] += w
                }
            }
            for (x in 0 until total) {
                assertEquals("partition of unity at x=$x (total=$total)", 1.0, weights[x], 1e-6)
            }
        }
    }

    @Test
    fun scaledFilmFormatPreservesPhysicalMicronPitch() {
        val fullEdge = 8192
        val userFmt = 36.0
        val fullPitchUm = userFmt * 1000.0 / fullEdge
        val tileEdge = TiledRenderMath.effectiveRoiEdge(1024, userFmt, fullEdge)
        val tileFmt = TiledRenderMath.scaledFilmFormatMm(userFmt, fullEdge, tileEdge)
        val tilePitchUm = tileFmt * 1000.0 / tileEdge
        assertEquals(fullPitchUm, tilePitchUm, 1e-9)

        // Half-frame 24mm on 8192px boosts ROI edge so tileFmt >= 4.0mm without clamping drift
        val halfRoi = TiledRenderMath.effectiveRoiEdge(1024, 24.0, 8192)
        val halfTileFmt = TiledRenderMath.scaledFilmFormatMm(24.0, 8192, halfRoi)
        assertTrue(halfTileFmt >= 4.0 - 1e-9)
        assertEquals(24.0 * 1000.0 / 8192.0, halfTileFmt * 1000.0 / halfRoi, 1e-9)
    }

    @Test
    fun positionedCropMatchesCentredCropAtNeutralAndRoundTripsZoomAndPanAcrossRotations() {
        val w = 4000
        val h = 3000
        for (turns in 0..3) {
            for (flip in listOf(false, true)) {
                val base = Edit(quarterTurns = turns, flipH = flip, cropAspect = 1.0)
                val centred = Edit.centredCrop(base, w, h, 1.0)
                val posNeutral = Edit.positionedCrop(base, w, h, 1.0, zoom = 1.0, panOutX = 0.0, panOutY = 0.0)
                assertEquals(centred.cropX, posNeutral.cropX, 1e-9)
                assertEquals(centred.cropY, posNeutral.cropY, 1e-9)
                assertEquals(centred.cropW, posNeutral.cropW, 1e-9)
                assertEquals(centred.cropH, posNeutral.cropH, 1e-9)

                val zoomed = Edit.positionedCrop(base, w, h, 1.5, zoom = 2.25, panOutX = 0.45, panOutY = -0.35)
                assertTrue(zoomed.cropX >= 0.0 && zoomed.cropX + zoomed.cropW <= 1.0 + 1e-9)
                assertTrue(zoomed.cropY >= 0.0 && zoomed.cropY + zoomed.cropH <= 1.0 + 1e-9)
                assertEquals(2.25, Edit.cropZoom(zoomed, w, h), 1e-6)
                val (rx, ry) = Edit.cropPan(zoomed, w, h)
                assertEquals("turns=$turns flip=$flip panX", 0.45, rx, 1e-6)
                assertEquals("turns=$turns flip=$flip panY", -0.35, ry, 1e-6)
            }
        }
    }

    @Test
    fun maxTiledExportPixelsUnlocksHighResBeyond128MiBSingleBufferLimit() {
        val adreno740 = GpuInfo("Adreno (TM) 740", "1.3.0", 1L, 128L shl 20, 128L shl 20)
        val avail8Gb = 5L shl 30
        val singleCap = DeviceProfile.maxPixels(adreno740, avail8Gb)
        val tiledCap = DeviceProfile.maxTiledExportPixels(avail8Gb)
        assertTrue("single cap is ~8.3 MP", singleCap < 9_000_000L)
        assertTrue("tiled cap unlocks 50 MP", tiledCap >= 50_000_000L)
    }
}
