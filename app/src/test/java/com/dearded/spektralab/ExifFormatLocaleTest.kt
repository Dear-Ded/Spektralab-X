package com.dearded.spektralab

import androidx.exifinterface.media.ExifInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class ExifFormatLocaleTest {
    private val originalLocale: Locale = Locale.getDefault()

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    private fun exifOf(fNumber: String? = null, exposureTime: String? = null): ExifCopy {
        val map = LinkedHashMap<String, String>()
        if (fNumber != null) map[ExifInterface.TAG_F_NUMBER] = fNumber
        if (exposureTime != null) map[ExifInterface.TAG_EXPOSURE_TIME] = exposureTime
        return ExifCopy(map)
    }

    @Test
    fun commaDecimalLocalesAlwaysFormatDotSeparatorsAndStripIntegralZero() {
        val locales = listOf(Locale.GERMANY, Locale.forLanguageTag("ru-RU"), Locale.FRANCE)
        for (locale in locales) {
            Locale.setDefault(locale)
            assertEquals("2", exifOf(fNumber = "20/10").aperture())
            assertEquals("2.8", exifOf(fNumber = "28/10").aperture())
            assertEquals("1.4", exifOf(fNumber = "14/10").aperture())
            assertEquals("11", exifOf(fNumber = "110/10").aperture())

            assertEquals("1s", exifOf(exposureTime = "1/1").shutter())
            assertEquals("1.5s", exifOf(exposureTime = "15/10").shutter())
            assertEquals("0.8s", exifOf(exposureTime = "8/10").shutter())
            assertEquals("0.6s", exifOf(exposureTime = "6/10").shutter())
            assertFalse(exifOf(fNumber = "28/10").aperture()!!.contains(','))
            assertFalse(exifOf(exposureTime = "8/10").shutter()!!.contains(','))
        }
    }

    @Test
    fun subSecondSlowShuttersAndFastFractionsFormatCleanly() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("0.8s", exifOf(exposureTime = "4/5").shutter())
        assertEquals("0.6s", exifOf(exposureTime = "3/5").shutter())
        assertEquals("0.5s", exifOf(exposureTime = "1/2").shutter())
        assertEquals("0.3s", exifOf(exposureTime = "3/10").shutter())
        assertEquals("1/4s", exifOf(exposureTime = "1/4").shutter())
        assertEquals("1/125s", exifOf(exposureTime = "1/125").shutter())
        assertEquals("1/8000s", exifOf(exposureTime = "1/8000").shutter())
        assertEquals("1/64000s", exifOf(exposureTime = "1/64000").shutter())
    }

    @Test
    fun corruptAndTinyExposureRationalsNeverOverflowOrThrow() {
        Locale.setDefault(Locale.forLanguageTag("ru"))
        for (corrupt in listOf("0/0", "0/1", "1/0", "-1/125", "1e-12", "1/1000000000", "999999/1", "NaN", "abc")) {
            assertNull("expected null shutter for '$corrupt'", exifOf(exposureTime = corrupt).shutter())
        }
        for (corruptAperture in listOf("0/0", "0", "-2.8", "NaN")) {
            assertNull("expected null aperture for '$corruptAperture'", exifOf(fNumber = corruptAperture).aperture())
        }
    }
}
