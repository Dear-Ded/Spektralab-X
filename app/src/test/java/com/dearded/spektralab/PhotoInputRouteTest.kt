package com.dearded.spektralab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoInputRouteTest {

    @Test
    fun ultraHdrGainmapRoutesToGainmapEvenAtZeroHighlightStops() {
        assertEquals(
            PhotoInputRoute.GAINMAP,
            selectPhotoInputRoute(hdr = true, highPrecisionSdr = false, highlightStops = 0f),
        )
        assertEquals(
            PhotoInputRoute.GAINMAP,
            selectPhotoInputRoute(hdr = true, highPrecisionSdr = false, highlightStops = 1.5f),
        )
        assertEquals(
            PhotoInputRoute.GAINMAP,
            SourceLoader.resolvePhotoInputRoute(
                encodedSdrHeader = true,
                decodedIsF16 = true,
                hasGainmapHeader = true,
                gainmapExtracted = true,
                highlightStops = 0f,
            ),
        )
    }

    @Test
    fun malformedGainmapPreservesF16SdrPrecisionInsteadOfDowngradingToEightBit() {
        assertTrue(
            SourceLoader.shouldKeepHighPrecisionSdr(
                encodedSdr = true,
                hasValidGainmap = false,
                isRgbaF16 = true,
            )
        )
        assertEquals(
            PhotoInputRoute.F16_SDR_V1,
            SourceLoader.resolvePhotoInputRoute(
                encodedSdrHeader = true,
                decodedIsF16 = true,
                hasGainmapHeader = true,
                gainmapExtracted = false,
                highlightStops = 0f,
            ),
        )
    }

    @Test
    fun plainSdrRoutesToF16WhenEligibleAndRgba8Otherwise() {
        assertEquals(
            PhotoInputRoute.F16_SDR_V1,
            SourceLoader.resolvePhotoInputRoute(
                encodedSdrHeader = true,
                decodedIsF16 = true,
                hasGainmapHeader = false,
                gainmapExtracted = false,
                highlightStops = 0f,
            ),
        )
        assertEquals(
            PhotoInputRoute.RGBA8,
            SourceLoader.resolvePhotoInputRoute(
                encodedSdrHeader = false,
                decodedIsF16 = true,
                hasGainmapHeader = false,
                gainmapExtracted = false,
                highlightStops = 0f,
            ),
        )
        assertEquals(
            PhotoInputRoute.RGBA8,
            selectPhotoInputRoute(hdr = false, highPrecisionSdr = false, highlightStops = 0.5f),
        )
    }

    @Test
    fun autoHighlightStopsSuggestsHalfStopOnlyForPlainSmartphoneSdrAtDefaultZero() {
        val phones = listOf(
            "Apple" to "iPhone 16 Pro",
            "Xiaomi" to "24031PN0DC",
            "samsung" to "SM-S928B",
            "Google" to "Pixel 9 Pro",
            "vivo" to "V2324A",
            "OPPO" to "PHZ110",
            "OnePlus" to "CPH2581",
            "HUAWEI" to "Pura 70 Ultra",
            "HONOR" to "BVL-AN16",
        )
        for ((make, model) in phones) {
            assertTrue("expected smartphone EXIF for $make $model", SourceLoader.isSmartphoneExif(make, model))
            assertEquals(
                0.5f,
                SourceLoader.suggestAutoHighlightStops(
                    exifMake = make,
                    exifModel = model,
                    isRaw = false,
                    hasGainmap = false,
                    userHighlightStops = 0f,
                ),
                0f,
            )
            // Never double-penalize or double-recover Ultra HDR GainMap or RAW files.
            assertEquals(0f, SourceLoader.suggestAutoHighlightStops(make, model, isRaw = true, hasGainmap = false, userHighlightStops = 0f), 0f)
            assertEquals(0f, SourceLoader.suggestAutoHighlightStops(make, model, isRaw = false, hasGainmap = true, userHighlightStops = 0f), 0f)
            // Respect explicit user highlight recovery or disabled Auto-IDT.
            assertEquals(1.25f, SourceLoader.suggestAutoHighlightStops(make, model, isRaw = false, hasGainmap = false, userHighlightStops = 1.25f), 0f)
            assertEquals(0f, SourceLoader.suggestAutoHighlightStops(make, model, isRaw = false, hasGainmap = false, userHighlightStops = 0f, autoIdtEnabled = false), 0f)
        }

        val cameras = listOf(
            "SONY" to "ILCE-7RM5",
            "Canon" to "Canon EOS R5",
            "NIKON CORPORATION" to "NIKON Z 8",
            "FUJIFILM" to "X-T5",
            "LEICA CAMERA AG" to "LEICA M11",
            null to null,
        )
        for ((make, model) in cameras) {
            assertFalse("expected dedicated/unknown camera for $make $model", SourceLoader.isSmartphoneExif(make, model))
            assertEquals(0f, SourceLoader.suggestAutoHighlightStops(make, model, isRaw = false, hasGainmap = false, userHighlightStops = 0f), 0f)
        }
    }
}
