package com.dearded.spektralab

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Ultra HDR (`android.graphics.Gainmap`, ISO 21496-1 / JPEG-R) mode for exports:
 * - [AUTO_SLIDE] (Default): Automatically enables backlit slide luminance on E-6 / Kodachrome
 *   reversal films (`stock.positive == true`), keeping colour negatives & B&W prints warm paper SDR.
 * - [ON]: Enables soft highlight headroom on all JPEG exports ("幻灯透光").
 * - [OFF]: Pure SDR JPEG exports.
 */
enum class UltraHdrMode(val wire: String) {
    AUTO_SLIDE("slide"),
    ON("on"),
    OFF("off");

    companion object {
        fun fromWire(wire: String?): UltraHdrMode =
            entries.firstOrNull { it.wire == wire } ?: AUTO_SLIDE
    }
}

object UltraHdrWriter {
    const val PREF_KEY = "ultra_hdr_mode"
    private const val SLIDE_HEADROOM = 2.6f
    private const val PRINT_HEADROOM = 2.0f

    private val SRGB_TO_LIN = FloatArray(256) { i ->
        val v = i / 255.0
        (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)).toFloat()
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 34

    fun shouldAttach(mode: UltraHdrMode, isSlideFilm: Boolean, noFilm: Boolean): Boolean {
        if (!isSupported() || noFilm) return false
        return when (mode) {
            UltraHdrMode.OFF -> false
            UltraHdrMode.AUTO_SLIDE -> isSlideFilm
            UltraHdrMode.ON -> true
        }
    }

    /**
     * Computes and attaches a smooth `1/4`-resolution highlight headroom [Gainmap] to [out].
     *
     * When a paper border ([photoRectInCard]) is present, pixels outside the inner photograph
     * stay at `1.0f` SDR paper white (`gain byte = 0`) so gallery/Polaroid borders never glare
     * in dark rooms while the slide inside the mount glows naturally.
     */
    fun attachGainmapIfEligible(
        out: Bitmap,
        isSlideFilm: Boolean,
        photoLeft: Int = 0,
        photoTop: Int = 0,
        photoWidth: Int = out.width,
        photoHeight: Int = out.height,
    ): Boolean {
        if (Build.VERSION.SDK_INT < 34 || out.width < 16 || out.height < 16 || out.isRecycled) return false
        val maxBoost = if (isSlideFilm) SLIDE_HEADROOM else PRINT_HEADROOM
        val gw = max(4, out.width / 4)
        val gh = max(4, out.height / 4)
        val small = Bitmap.createScaledBitmap(out, gw, gh, true)
        val argb = IntArray(gw * gh)
        try {
            small.getPixels(argb, 0, gw, 0, 0, gw, gh)
        } finally {
            if (small !== out) small.recycle()
        }

        // Map inner photo bounds into 1/4 gainmap coordinates
        val sx = gw.toFloat() / out.width.toFloat()
        val sy = gh.toFloat() / out.height.toFloat()
        val x0 = (photoLeft * sx).roundToInt().coerceIn(0, gw)
        val y0 = (photoTop * sy).roundToInt().coerceIn(0, gh)
        val x1 = ((photoLeft + photoWidth) * sx).roundToInt().coerceIn(x0, gw)
        val y1 = ((photoTop + photoHeight) * sy).roundToInt().coerceIn(y0, gh)

        val rawGain = FloatArray(gw * gh)
        var maxObserved = 0f
        for (y in y0 until y1) {
            val row = y * gw
            for (x in x0 until x1) {
                val px = argb[row + x]
                val rl = SRGB_TO_LIN[(px ushr 16) and 0xFF]
                val gl = SRGB_TO_LIN[(px ushr 8) and 0xFF]
                val bl = SRGB_TO_LIN[px and 0xFF]
                // Blend luminance with peak channel so saturated neon/sunset highlights also breathe
                val lum = 0.2126f * rl + 0.7152f * gl + 0.0722f * bl
                val peak = max(rl, max(gl, bl))
                val energy = 0.65f * lum + 0.35f * peak
                // Smooth Hermite S-curve starting above diffuse mid-highs (linear 0.36 ~ sRGB 0.63)
                if (energy > 0.36f) {
                    val t = ((energy - 0.36f) / 0.64f).coerceIn(0f, 1f)
                    val smooth = t * t * (3f - 2f * t)
                    rawGain[row + x] = smooth
                    if (smooth > maxObserved) maxObserved = smooth
                }
            }
        }
        if (maxObserved < 0.02f) return false

        // 3x3 box-Gaussian halo smoothing so highlight roll-off has zero 8-bit banding
        val alphaBytes = ByteArray(gw * gh)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                var sum = 0f
                var weight = 0f
                for (dy in -1..1) {
                    val yy = (y + dy).coerceIn(0, gh - 1)
                    for (dx in -1..1) {
                        val xx = (x + dx).coerceIn(0, gw - 1)
                        val w = if (dx == 0 && dy == 0) 4f else if (dx == 0 || dy == 0) 2f else 1f
                        sum += rawGain[yy * gw + xx] * w
                        weight += w
                    }
                }
                val v = (sum / weight * 255f).roundToInt().coerceIn(0, 255)
                alphaBytes[y * gw + x] = v.toByte()
            }
        }

        val gainBitmap = Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8)
        gainBitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(alphaBytes))
        val gainmap = Gainmap(gainBitmap).apply {
            setRatioMin(1.0f, 1.0f, 1.0f)
            setRatioMax(maxBoost, maxBoost, maxBoost)
            setGamma(1.0f, 1.0f, 1.0f)
            setEpsilonSdr(1f / 64f, 1f / 64f, 1f / 64f)
            setEpsilonHdr(1f / 64f, 1f / 64f, 1f / 64f)
            setMinDisplayRatioForHdrTransition(1.0f)
            setDisplayRatioForFullHdr(maxBoost)
        }
        out.gainmap = gainmap
        return true
    }

    /**
     * Injects EXIF tags into a compressed JPEG/JPEG-R file **without** truncating trailing
     * Ultra HDR MPF secondary GainMap streams or shifting MPF TIFF-relative offsets!
     *
     * CIPA DC-007 MPF offsets are measured from the start of the MPF TIFF header, and XMP
     * `GContainer:Item` lengths are measured from EOF. Inserting `APP1 Exif\0\0` right after
     * `FF D8` (before XMP and before MPF) keeps both XMP and MPF byte-exact!
     */
    fun applyExifPreservingUltraHdr(jpegFile: File, exif: ExifCopy, width: Int, height: Int, wide: Boolean) {
        val original = jpegFile.readBytes()
        if (original.size < 4 || (original[0].toInt() and 0xFF) != 0xFF || (original[1].toInt() and 0xFF) != 0xD8) {
            exif.applyTo(jpegFile, width, height, wide = wide)
            return
        }
        // Build clean APP1 Exif\0\0 segment on a tiny scratch JPEG
        val scratch = File(jpegFile.parentFile, "${jpegFile.name}.exif_tmp")
        val exifSegment: ByteArray? = try {
            val tiny = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            try {
                scratch.outputStream().use { tiny.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            } finally {
                tiny.recycle()
            }
            exif.applyTo(scratch, width, height, wide = wide)
            extractExifApp1Segment(scratch.readBytes())
        } catch (_: Throwable) {
            null
        } finally {
            scratch.delete()
        }
        if (exifSegment == null || exifSegment.isEmpty()) return

        // Strip any existing primary-header Exif\0\0 APP1 (keeping XMP APP1 & MPF APP2 intact!)
        val merged = spliceExifAtStartOfJpeg(original, exifSegment)
        writeAtomicBytes(jpegFile, merged)
    }

    internal fun extractExifApp1Segment(jpeg: ByteArray): ByteArray? {
        val exifSig = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
        var i = 2
        while (i + 4 <= jpeg.size) {
            if ((jpeg[i].toInt() and 0xFF) != 0xFF) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            if (marker in 0xD0..0xD8 || marker == 0x01) { i += 2; continue }
            val segLen = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (segLen < 2 || i + 2 + segLen > jpeg.size) break
            if (marker == 0xE1 && segLen >= 2 + exifSig.size &&
                exifSig.indices.all { jpeg[i + 4 + it] == exifSig[it] }
            ) {
                return jpeg.copyOfRange(i, i + 2 + segLen)
            }
            i += 2 + segLen
        }
        return null
    }

    internal fun spliceExifAtStartOfJpeg(jpeg: ByteArray, exifSegment: ByteArray): ByteArray {
        val exifSig = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(jpeg.size + exifSegment.size)
        out.write(0xFF)
        out.write(0xD8)
        out.write(exifSegment)
        var i = 2
        while (i + 4 <= jpeg.size) {
            if ((jpeg[i].toInt() and 0xFF) != 0xFF) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            if (marker in 0xD0..0xD8 || marker == 0x01) {
                out.write(jpeg, i, 2)
                i += 2
                continue
            }
            val segLen = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (segLen < 2 || i + 2 + segLen > jpeg.size) break
            val isExifApp1 = marker == 0xE1 && segLen >= 2 + exifSig.size &&
                exifSig.indices.all { jpeg[i + 4 + it] == exifSig[it] }
            if (!isExifApp1) {
                out.write(jpeg, i, 2 + segLen)
            }
            i += 2 + segLen
        }
        if (i < jpeg.size) {
            out.write(jpeg, i, jpeg.size - i)
        }
        return out.toByteArray()
    }
}
