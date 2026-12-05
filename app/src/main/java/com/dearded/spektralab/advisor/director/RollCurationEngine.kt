package com.dearded.spektralab.advisor.director

import android.graphics.Bitmap
import com.dearded.spektralab.Edit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class FrameMetric(
    val id: String,
    val medianLuma: Double,
    val highlightClip: Double,
    val shadowClip: Double,
    val sharpness: Double,
    val miredShift: Double,
    val tintShift: Double,
    val dHash: Long,
)

data class FrameCurationDecision(
    val id: String,
    val pick: Int,              // 1 = Pick, 0 = Neutral, -1 = Reject
    val stars: Int,             // 0..5
    val duplicateOf: String?,
    val reason: String,
)

data class RollNormalizationDelta(
    val id: String,
    val exposureEvDelta: Double,
    val yShiftDelta: Double,
    val mShiftDelta: Double,
)

/**
 * Light Table AI Roll Curation & Whole-Roll Continuity Engine:
 * 1. Scores sharpness, exposure clipping, and 64-bit perceptual difference hash (`dHash`),
 *    grouping near-duplicate bursts (`Hamming <= 8`) and crowning the sharpest best-exposed frame.
 * 2. Computes gentle exposure & color-head filtration deltas so an entire 36-frame roll
 *    develops with cohesive lab continuity.
 */
object RollCurationEngine {

    fun measureBitmap(id: String, bitmap: Bitmap): FrameMetric {
        val analysis = OnDeviceOpticalAnalyzer.analyzeBitmap(bitmap, maxAnalysisEdge = 128)
        val hash = computeDHashBitmap(bitmap)
        return FrameMetric(
            id = id,
            medianLuma = analysis.medianLuma,
            highlightClip = analysis.highlightClipFraction,
            shadowClip = analysis.shadowClipFraction,
            sharpness = analysis.sharpnessScore,
            miredShift = analysis.miredShift,
            tintShift = analysis.tintShift,
            dHash = hash,
        )
    }

    fun measurePixels(id: String, argb: IntArray, width: Int, height: Int): FrameMetric {
        val analysis = OnDeviceOpticalAnalyzer.analyzePixels(argb, width, height)
        val hash = computeDHashPixels(argb, width, height)
        return FrameMetric(
            id = id,
            medianLuma = analysis.medianLuma,
            highlightClip = analysis.highlightClipFraction,
            shadowClip = analysis.shadowClipFraction,
            sharpness = analysis.sharpnessScore,
            miredShift = analysis.miredShift,
            tintShift = analysis.tintShift,
            dHash = hash,
        )
    }

    fun computeDHashBitmap(bitmap: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        val px = IntArray(9 * 8)
        try {
            scaled.getPixels(px, 0, 9, 0, 0, 9, 8)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        return dHashFrom9x8(px)
    }

    fun computeDHashPixels(argb: IntArray, width: Int, height: Int): Long {
        val grid = IntArray(9 * 8)
        for (gy in 0 until 8) {
            val sy = ((gy + 0.5) * height / 8.0).toInt().coerceIn(0, height - 1)
            for (gx in 0 until 9) {
                val sx = ((gx + 0.5) * width / 9.0).toInt().coerceIn(0, width - 1)
                grid[gy * 9 + gx] = argb[sy * width + sx]
            }
        }
        return dHashFrom9x8(grid)
    }

    private fun dHashFrom9x8(px9x8: IntArray): Long {
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val left = lumaOf(px9x8[y * 9 + x])
                val right = lumaOf(px9x8[y * 9 + x + 1])
                if (left > right) hash = hash or (1L shl bit)
                bit++
            }
        }
        return hash
    }

    private fun lumaOf(px: Int): Int {
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        return 54 * r + 183 * g + 19 * b
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun curateRoll(metrics: List<FrameMetric>, duplicateThreshold: Int = 8): List<FrameCurationDecision> {
        if (metrics.isEmpty()) return emptyList()
        val sortedSharp = metrics.map { it.sharpness }.sorted()
        val medianSharp = sortedSharp[sortedSharp.size / 2].coerceAtLeast(0.5)
        val blurFloor = medianSharp * 0.36

        fun technicalScore(m: FrameMetric): Double {
            val expPenalty = abs(m.medianLuma - 0.46) * 1.4 + m.highlightClip * 2.8 + m.shadowClip * 1.8
            val sharpNorm = (m.sharpness / max(1.0, medianSharp)).coerceIn(0.0, 2.2)
            return sharpNorm * 1.3 - expPenalty
        }

        // Cluster consecutive/nearby bursts with dHash Hamming distance <= duplicateThreshold
        val assignedCluster = IntArray(metrics.size) { -1 }
        val clusters = ArrayList<MutableList<Int>>()
        for (i in metrics.indices) {
            var joined = -1
            for (cIdx in max(0, clusters.size - 3) until clusters.size) {
                val repIdx = clusters[cIdx].first()
                if (hammingDistance(metrics[i].dHash, metrics[repIdx].dHash) <= duplicateThreshold) {
                    joined = cIdx
                    break
                }
            }
            if (joined >= 0) {
                clusters[joined] += i
                assignedCluster[i] = joined
            } else {
                assignedCluster[i] = clusters.size
                clusters += mutableListOf(i)
            }
        }

        val decisions = arrayOfNulls<FrameCurationDecision>(metrics.size)
        for (cluster in clusters) {
            val bestIdx = cluster.maxBy { technicalScore(metrics[it]) }
            for (idx in cluster) {
                val m = metrics[idx]
                val score = technicalScore(m)
                val severelyDark = m.medianLuma < 0.06 || m.shadowClip > 0.72
                val severelyBlown = m.medianLuma > 0.92 || m.highlightClip > 0.55
                val severelyBlurry = metrics.size >= 3 && m.sharpness < blurFloor

                decisions[idx] = when {
                    severelyDark -> FrameCurationDecision(m.id, pick = -1, stars = 1, duplicateOf = null, reason = "严重欠曝")
                    severelyBlown -> FrameCurationDecision(m.id, pick = -1, stars = 1, duplicateOf = null, reason = "高光死白")
                    severelyBlurry -> FrameCurationDecision(m.id, pick = -1, stars = 1, duplicateOf = null, reason = "失焦/抖动模糊")
                    cluster.size > 1 && idx != bestIdx -> FrameCurationDecision(
                        id = m.id,
                        pick = 0,
                        stars = 2,
                        duplicateOf = metrics[bestIdx].id,
                        reason = "连拍近似帧",
                    )
                    score >= 1.15 -> FrameCurationDecision(m.id, pick = 1, stars = 5, duplicateOf = null, reason = "焦点锐利·曝光均衡")
                    score >= 0.72 -> FrameCurationDecision(m.id, pick = 1, stars = 4, duplicateOf = null, reason = "推荐入选")
                    else -> FrameCurationDecision(m.id, pick = 0, stars = 3, duplicateOf = null, reason = "正常可用")
                }
            }
        }
        return decisions.map { checkNotNull(it) }
    }

    /**
     * Harmonizes per-frame exposure and enlarger Y/M filtration toward the roll's median
     * luminance and illuminant so an entire roll prints with uniform density & color balance.
     */
    fun computeRollContinuity(metrics: List<FrameMetric>): List<RollNormalizationDelta> {
        if (metrics.size < 2) return emptyList()
        val lumas = metrics.map { it.medianLuma }.sorted()
        val mireds = metrics.map { it.miredShift }.sorted()
        val tints = metrics.map { it.tintShift }.sorted()

        val targetLuma = lumas[lumas.size / 2].coerceIn(0.28, 0.62)
        val targetMired = mireds[mireds.size / 2]
        val targetTint = tints[tints.size / 2]

        return metrics.map { m ->
            val evDelta = ((targetLuma - m.medianLuma) * 2.1).coerceIn(-1.2, 1.2)
            val yDelta = (-(m.miredShift - targetMired) * 0.42).coerceIn(-0.35, 0.35)
            val mDelta = ((m.tintShift - targetTint) * 0.38).coerceIn(-0.30, 0.30)
            RollNormalizationDelta(
                id = m.id,
                exposureEvDelta = round2(evDelta),
                yShiftDelta = round2(yDelta),
                mShiftDelta = round2(mDelta),
            )
        }
    }

    fun applyContinuityToEdit(edit: Edit, delta: RollNormalizationDelta): Edit = edit.copy(
        exposureEv = (edit.exposureEv + delta.exposureEvDelta).coerceIn(-4.0, 4.0),
        yShift = if (edit.scanFilm) 0.0 else (edit.yShift + delta.yShiftDelta).coerceIn(-1.0, 1.0),
        mShift = if (edit.scanFilm) 0.0 else (edit.mShift + delta.mShiftDelta).coerceIn(-1.0, 1.0),
    )

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
