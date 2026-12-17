package com.dearded.spektralab

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class NegativeScanMode(val wire: String) {
    COLOR_C41("c41"),
    BW("bw");

    companion object {
        fun fromWire(wire: String): NegativeScanMode = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unsupported negative scan mode: $wire")
    }
}

/**
 * Pure reference implementation of SpektraLab-X's densitometric film-scan inversion
 * (`negative_inversion.hpp`), operating on interleaved linear ProPhoto RGB (D50) triples.
 */
object NegativeInversion {
    private const val MIN_TRANSMITTANCE = 1e-5f
    private const val MIN_DENSITY_RANGE = 0.25f
    private const val PROPHOTO_LUMA_R = 0.2880402f
    private const val PROPHOTO_LUMA_G = 0.7118741f
    private const val PROPHOTO_LUMA_B = 0.0000857f

    val CONTRAST_PRESETS: List<Pair<String, Double>> = listOf(
        "柔和" to 0.85,
        "标准" to 1.00,
        "通透" to 1.15,
        "高反差" to 1.35,
    )

    fun invertProPhotoRgbInPlace(
        rgb: FloatArray,
        width: Int,
        height: Int,
        enabled: Boolean = true,
        mode: NegativeScanMode = NegativeScanMode.COLOR_C41,
        contrast: Double = 1.0,
    ) {
        if (!enabled || width <= 0 || height <= 0 || rgb.size < width * height * 3) return

        val x0 = if (width >= 10) width / 10 else 0
        val y0 = if (height >= 10) height / 10 else 0
        val x1 = if (width >= 10) width - width / 10 else width
        val y1 = if (height >= 10) height - height / 10 else height
        val cw = max(1, x1 - x0)
        val ch = max(1, y1 - y0)
        val cropPx = cw.toLong() * ch
        val stride = if (cropPx > 16384L) max(1, sqrt(cropPx.toDouble() / 16384.0).toInt()) else 1

        val samplesR = ArrayList<Float>()
        val samplesG = ArrayList<Float>()
        val samplesB = ArrayList<Float>()

        // One jittered point per stride x stride cell (see C++ neg_detail::cell_hash), so a
        // periodic pattern cannot lock onto a single phase of a fixed grid.
        var y = y0
        var j = 0
        while (y < y1) {
            var x = x0
            var i = 0
            while (x < x1) {
                val hash = cellHash(i, j)
                val sx = x + (hash % stride.toUInt()).toInt()
                val sy = y + ((hash shr 16) % stride.toUInt()).toInt()
                if (sx < x1 && sy < y1) {
                    val off = (sy * width + sx) * 3
                    val r = rgb[off]
                    val g = rgb[off + 1]
                    val b = rgb[off + 2]
                    if (r.isFinite() && g.isFinite() && b.isFinite()) {
                        if (mode == NegativeScanMode.BW) {
                            val lum = max(
                                MIN_TRANSMITTANCE,
                                PROPHOTO_LUMA_R * max(0f, r) +
                                    PROPHOTO_LUMA_G * max(0f, g) +
                                    PROPHOTO_LUMA_B * max(0f, b),
                            )
                            samplesR.add(lum)
                        } else {
                            samplesR.add(max(MIN_TRANSMITTANCE, r))
                            samplesG.add(max(MIN_TRANSMITTANCE, g))
                            samplesB.add(max(MIN_TRANSMITTANCE, b))
                        }
                    }
                }
                x += stride
                i++
            }
            y += stride
            j++
        }
        if (samplesR.isEmpty()) return

        val base = FloatArray(3)
        val invDScale = FloatArray(3)
        if (mode == NegativeScanMode.BW) {
            val sorted = samplesR.toFloatArray().also { it.sort() }
            val by = max(1e-4f, percentileSorted(sorted, 0.985))
            val tLo = max(MIN_TRANSMITTANCE, percentileSorted(sorted, 0.010))
            val dHi = max(MIN_DENSITY_RANGE, log10(max(1.001f, by / tLo)))
            for (c in 0..2) {
                base[c] = by
                invDScale[c] = 1f / dHi
            }
        } else {
            val cols = arrayOf(samplesR, samplesG, samplesB)
            val dHi = FloatArray(3)
            for (c in 0..2) {
                val sorted = cols[c].toFloatArray().also { it.sort() }
                base[c] = max(1e-4f, percentileSorted(sorted, 0.985))
                val tLo = max(MIN_TRANSMITTANCE, percentileSorted(sorted, 0.010))
                dHi[c] = max(MIN_DENSITY_RANGE, log10(max(1.001f, base[c] / tLo)))
            }
            val meanD = (dHi[0] + dHi[1] + dHi[2]) / 3f
            for (c in 0..2) {
                val effD = max(MIN_DENSITY_RANGE, 0.85f * dHi[c] + 0.15f * meanD)
                invDScale[c] = 1f / effD
            }
        }

        val safeContrast = if (contrast.isFinite()) contrast.coerceIn(0.4, 2.5).toFloat() else 1f
        val exponent = 2.2f / safeContrast
        val total = width * height
        if (mode == NegativeScanMode.BW) {
            for (i in 0 until total) {
                val r = rgb[3 * i].let { if (it.isFinite()) max(0f, it) else 0f }
                val g = rgb[3 * i + 1].let { if (it.isFinite()) max(0f, it) else 0f }
                val b = rgb[3 * i + 2].let { if (it.isFinite()) max(0f, it) else 0f }
                val t = max(MIN_TRANSMITTANCE, PROPHOTO_LUMA_R * r + PROPHOTO_LUMA_G * g + PROPHOTO_LUMA_B * b)
                val d = max(0f, log10(base[0] / t))
                val pos = densityToLinearPositive(d * invDScale[0], exponent)
                rgb[3 * i] = pos
                rgb[3 * i + 1] = pos
                rgb[3 * i + 2] = pos
            }
        } else {
            for (i in 0 until total) {
                for (c in 0..2) {
                    val v = rgb[3 * i + c]
                    val t = if (v.isFinite()) max(MIN_TRANSMITTANCE, v) else base[c]
                    val d = max(0f, log10(base[c] / t))
                    rgb[3 * i + c] = densityToLinearPositive(d * invDScale[c], exponent)
                }
            }
        }
    }

    private fun cellHash(i: Int, j: Int): UInt {
        var h = (i.toUInt() * 0x9E3779B1u) xor (j.toUInt() * 0x85EBCA77u)
        h = h xor (h shr 15)
        h *= 0x2C1B3C6Du
        h = h xor (h shr 12)
        h *= 0x297A2D39u
        h = h xor (h shr 15)
        return h
    }

    private fun percentileSorted(sorted: FloatArray, q: Double): Float {
        if (sorted.isEmpty()) return 0.5f
        val idx = min(sorted.lastIndex, (q.coerceIn(0.0, 1.0) * sorted.lastIndex).roundToInt())
        return sorted[max(0, idx)]
    }

    private fun smoothDensityToe(u: Float): Float {
        if (u <= 0f) return 0f
        val toe = 0.04f
        if (u < toe) {
            val t = u / toe
            return u * (0.5f * t + 0.5f * t * t)
        }
        return u
    }

    private fun densityToLinearPositive(normDensity: Float, exponent: Float): Float {
        val u = smoothDensityToe(normDensity.coerceIn(0f, 1.25f))
        if (u <= 0f) return 0f
        if (u <= 1f) return u.pow(exponent)
        val over = u - 1f
        return 1f + 0.65f * (over / (0.25f + over))
    }
}
