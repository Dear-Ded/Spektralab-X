package com.dearded.spektralab.advisor.director

import android.graphics.Bitmap
import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Curve
import com.dearded.spektralab.CurvePoint
import com.dearded.spektralab.CurveSet
import com.dearded.spektralab.Edit
import com.dearded.spektralab.Look
import com.dearded.spektralab.Zone
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class ReferenceMatchResult(
    val edit: Edit,
    val matchedFilmId: String,
    val matchedPaperId: String,
    val isMonochrome: Boolean,
    val summary: String,
)

/**
 * Multimodal Reference Photo Film Deconstruction:
 * Uses 3D Oklab Sliced Optimal Transport + shadow/highlight split-tone & curve extraction
 * to match any reference photograph onto physical SpektraLab film/paper stocks + Layer 2 grade.
 */
object ReferenceColorMatcher {
    private val SRGB_TO_LIN = DoubleArray(256) { i ->
        val v = i / 255.0
        if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    // 24 deterministic Golden-Spiral unit directions on S^2 in (L, a, b) space
    private val DIRECTIONS: Array<DoubleArray> = Array(24) { i ->
        val t = (i + 0.5) / 24.0
        val z = 1.0 - 2.0 * t
        val r = sqrt(max(0.0, 1.0 - z * z))
        val phi = Math.PI * (3.0 - sqrt(5.0)) * i
        doubleArrayOf(z, r * cos(phi), r * sin(phi))
    }

    fun matchBitmaps(
        reference: Bitmap,
        source: Bitmap,
        baseEdit: Edit,
        catalog: Catalog,
        maxEdge: Int = 96,
    ): ReferenceMatchResult {
        val refPx = samplePixels(reference, maxEdge)
        val srcPx = samplePixels(source, maxEdge)
        return matchPixels(refPx.first, refPx.second, refPx.third, srcPx.first, srcPx.second, srcPx.third, baseEdit, catalog)
    }

    fun matchPixels(
        refArgb: IntArray, refW: Int, refH: Int,
        srcArgb: IntArray, srcW: Int, srcH: Int,
        baseEdit: Edit,
        catalog: Catalog,
    ): ReferenceMatchResult {
        val refLab = toOklabCloud(refArgb, refW * refH)
        val srcLab = toOklabCloud(srcArgb, srcW * srcH)

        // 3 iterations of 1D Sliced Optimal Transport from srcLab toward refLab
        val transported = Array(srcLab.size) { srcLab[it].copyOf() }
        val quantiles = 32
        val srcProj = DoubleArray(transported.size)
        val refProj = DoubleArray(refLab.size)
        val srcQ = DoubleArray(quantiles)
        val refQ = DoubleArray(quantiles)

        repeat(3) {
            val deltaL = DoubleArray(transported.size)
            val deltaA = DoubleArray(transported.size)
            val deltaB = DoubleArray(transported.size)
            for (dir in DIRECTIONS) {
                for (i in transported.indices) {
                    val p = transported[i]
                    srcProj[i] = p[0] * dir[0] + p[1] * dir[1] + p[2] * dir[2]
                }
                for (i in refLab.indices) {
                    val p = refLab[i]
                    refProj[i] = p[0] * dir[0] + p[1] * dir[1] + p[2] * dir[2]
                }
                val srcSorted = srcProj.copyOf().also { it.sort() }
                val refSorted = refProj.copyOf().also { it.sort() }
                for (q in 0 until quantiles) {
                    val f = q.toDouble() / (quantiles - 1).toDouble()
                    srcQ[q] = srcSorted[((srcSorted.size - 1) * f).roundToInt()]
                    refQ[q] = refSorted[((refSorted.size - 1) * f).roundToInt()]
                }
                for (i in transported.indices) {
                    val v = srcProj[i]
                    val mapped = interpMonotone(srcQ, refQ, v)
                    val diff = (mapped - v) * (3.0 / DIRECTIONS.size.toDouble()) * 0.65
                    deltaL[i] += diff * dir[0]
                    deltaA[i] += diff * dir[1]
                    deltaB[i] += diff * dir[2]
                }
            }
            for (i in transported.indices) {
                transported[i][0] = (transported[i][0] + deltaL[i]).coerceIn(0.0, 1.0)
                transported[i][1] = (transported[i][1] + deltaA[i]).coerceIn(-0.4, 0.4)
                transported[i][2] = (transported[i][2] + deltaB[i]).coerceIn(-0.4, 0.4)
            }
        }

        // Characterize reference style in Oklab
        val refL = DoubleArray(refLab.size) { refLab[it][0] }.also { it.sort() }
        val srcL = DoubleArray(srcLab.size) { srcLab[it][0] }.also { it.sort() }
        val refChroma = refLab.sumOf { hypot(it[1], it[2]) } / max(1, refLab.size)
        val srcChroma = max(1e-4, srcLab.sumOf { hypot(it[1], it[2]) } / max(1, srcLab.size))
        val isMono = refChroma < 0.012

        val refToe = refL[(refL.size * 0.03).toInt().coerceIn(0, refL.size - 1)]
        val refMid = refL[refL.size / 2]
        val refShoulder = refL[(refL.size * 0.97).toInt().coerceIn(0, refL.size - 1)]
        val refSpread = refShoulder - refToe
        val srcSpread = max(0.08, srcL[(srcL.size * 0.97).toInt().coerceIn(0, srcL.size - 1)] -
            srcL[(srcL.size * 0.03).toInt().coerceIn(0, srcL.size - 1)])

        // Shadow vs highlight split-tone vectors in Oklab (a = green->red, b = blue->yellow)
        var shA = 0.0; var shB = 0.0; var shN = 0
        var hiA = 0.0; var hiB = 0.0; var hiN = 0
        var allA = 0.0; var allB = 0.0
        for (p in refLab) {
            allA += p[1]; allB += p[2]
            if (p[0] < 0.42) { shA += p[1]; shB += p[2]; shN++ }
            else if (p[0] > 0.65) { hiA += p[1]; hiB += p[2]; hiN++ }
        }
        val meanA = allA / max(1, refLab.size)
        val meanB = allB / max(1, refLab.size)
        if (shN > 0) { shA /= shN; shB /= shN }
        if (hiN > 0) { hiA /= hiN; hiB /= hiN }

        // Select physical film & paper stock matching reference colorimetry
        val filmId = choosePhysicalFilm(catalog, isMono, meanA, meanB, shB, hiB, refChroma, refSpread, baseEdit.film)
        val filmStock = catalog.film(filmId)
        val paperId = filmStock?.targetPrint?.takeIf { catalog.paper(it) != null }
            ?: catalog.papers.firstOrNull { it.bw == (filmStock?.bw == true) }?.id
            ?: baseEdit.paper

        // Enlarger filtration & Layer-2 parameters derived from OT transport displacement
        var dL = 0.0; var dA = 0.0; var dB = 0.0
        for (i in srcLab.indices) {
            dL += transported[i][0] - srcLab[i][0]
            dA += transported[i][1] - srcLab[i][1]
            dB += transported[i][2] - srcLab[i][2]
        }
        dL /= max(1, srcLab.size)
        dA /= max(1, srcLab.size)
        dB /= max(1, srcLab.size)

        val yShift = if (isMono || filmStock?.positive == true) 0.0 else (-dB * 2.4).coerceIn(-0.45, 0.45)
        val mShift = if (isMono || filmStock?.positive == true) 0.0 else (dA * 2.2).coerceIn(-0.35, 0.35)
        val exposureEv = (dL * 2.2).coerceIn(-1.5, 1.5)
        val contrast = (((refSpread / srcSpread) - 1.0) * 42.0).coerceIn(-28.0, 32.0)
        val fade = ((refToe - 0.08) * 140.0).coerceIn(0.0, 28.0)
        val sat = if (isMono) 0.0 else (((refChroma / srcChroma) - 1.0) * 55.0).coerceIn(-45.0, 45.0)
        val temp = if (isMono) 0.0 else (dB * 240.0).coerceIn(-45.0, 45.0)
        val tint = if (isMono) 0.0 else (dA * 220.0).coerceIn(-40.0, 40.0)

        val shadowZone = if (isMono) Zone() else oklabToZone(shA - meanA * 0.5, shB - meanB * 0.5, scale = 260.0)
        val highlightZone = if (isMono) Zone() else oklabToZone(hiA - meanA * 0.5, hiB - meanB * 0.5, scale = 240.0)

        // Smooth 5-point regularized luma curve matching reference quantiles
        val knotsX = doubleArrayOf(0.0, 0.22, 0.50, 0.78, 1.0)
        val curvePoints = knotsX.mapIndexed { idx, x ->
            if (idx == 0) CurvePoint(0.0, (refToe * 0.35).coerceIn(0.0, 0.14))
            else if (idx == knotsX.lastIndex) CurvePoint(1.0, (0.86 + refShoulder * 0.14).coerceIn(0.86, 1.0))
            else {
                val rq = refL[((refL.size - 1) * x).roundToInt().coerceIn(0, refL.size - 1)]
                val sq = srcL[((srcL.size - 1) * x).roundToInt().coerceIn(0, srcL.size - 1)]
                val blended = (x + (rq - sq) * 0.55).coerceIn(x - 0.16, x + 0.16).coerceIn(0.03 * idx, 1.0 - 0.03 * (4 - idx))
                CurvePoint(x, blended)
            }
        }
        val monotonePoints = enforceStrictlyIncreasing(curvePoints)
        val look = Look(
            temperature = round1(temp),
            tint = round1(tint),
            contrast = round1(contrast),
            saturation = round1(sat),
            highlights = if (refShoulder < 0.88) -18.0 else 0.0,
            shadows = if (refMid > 0.54) 12.0 else 0.0,
            fade = round1(fade),
            shadowZone = shadowZone,
            highlightZone = highlightZone,
            curves = CurveSet(luma = Curve(monotonePoints)),
            masks = baseEdit.look.masks,
        )

        val matchedEdit = catalog.normalize(
            baseEdit.copy(
                film = filmId,
                paper = paperId,
                noFilm = false,
                scanFilm = filmStock?.positive == true,
                exposureEv = round2(exposureEv),
                printExposure = 1.0,
                yShift = round2(yShift),
                mShift = round2(mShift),
                grainActive = true,
                halationActive = true,
                look = look,
            )
        )
        val filmName = filmStock?.label ?: filmId
        val paperName = catalog.paper(paperId)?.label ?: paperId
        return ReferenceMatchResult(
            edit = matchedEdit,
            matchedFilmId = filmId,
            matchedPaperId = paperId,
            isMonochrome = isMono,
            summary = "$filmName · $paperName",
        )
    }

    private fun choosePhysicalFilm(
        catalog: Catalog,
        isMono: Boolean,
        meanA: Double,
        meanB: Double,
        shB: Double,
        hiB: Double,
        chroma: Double,
        spread: Double,
        fallback: String,
    ): String {
        fun avail(vararg ids: String): String? = ids.firstOrNull { catalog.film(it) != null }
        if (isMono) {
            return if (spread > 0.72) {
                avail("kodak_tri_x_400", "ilford_hp5_plus_400")
            } else {
                avail("fujifilm_neopan_acros_100_ii", "kodak_tmax_100", "ilford_hp5_plus_400")
            } ?: catalog.films.firstOrNull { it.bw }?.id ?: fallback
        }
        // Cool shadows + warm highlights => tungsten cinema stock
        if (shB < -0.012 && hiB > 0.010) {
            avail("cinestill_800t", "kodak_vision3_500t")?.let { return it }
        }
        // High chroma slide look
        if (chroma > 0.088 && spread > 0.74) {
            avail("fujifilm_velvia_100", "kodak_ektachrome_100", "kodak_ultramax_400")?.let { return it }
        }
        // Golden warm nostalgic
        if (meanB > 0.025) {
            avail("kodak_gold_200", "kodak_vision3_250d", "kodak_portra_400")?.let { return it }
        }
        // Cool airy cyan-green Fuji pastel
        if (meanA < -0.008 || meanB < -0.010) {
            avail("fujifilm_pro_400h", "fujifilm_c200", "fujifilm_provia_100f")?.let { return it }
        }
        return avail("kodak_portra_400", "kodak_vision3_250d")
            ?: catalog.films.firstOrNull { !it.bw }?.id
            ?: fallback
    }

    private fun oklabToZone(da: Double, db: Double, scale: Double): Zone {
        val mag = (hypot(da, db) * scale).coerceIn(0.0, 38.0)
        if (mag < 2.0) return Zone()
        var deg = Math.toDegrees(atan2(db, da))
        if (deg < 0.0) deg += 360.0
        return Zone(hue = round1(deg), sat = round1(mag), lum = 0.0)
    }

    private fun enforceStrictlyIncreasing(pts: List<CurvePoint>): List<CurvePoint> {
        val out = ArrayList<CurvePoint>(pts.size)
        var prevX = -1.0
        var prevY = 0.0
        for ((idx, p) in pts.withIndex()) {
            val x = if (idx == 0) 0.0 else if (idx == pts.lastIndex) 1.0 else max(prevX + 0.05, p.x.coerceIn(0.05, 0.95))
            val y = if (idx == 0) p.y.coerceIn(0.0, 0.25) else max(prevY + 0.02, p.y).coerceIn(0.0, 1.0)
            out += CurvePoint(x, y)
            prevX = x
            prevY = y
        }
        return out
    }

    private fun interpMonotone(xs: DoubleArray, ys: DoubleArray, v: Double): Double {
        if (v <= xs.first()) return ys.first() + (v - xs.first())
        if (v >= xs.last()) return ys.last() + (v - xs.last())
        var lo = 0
        var hi = xs.lastIndex
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= v) lo = mid else hi = mid
        }
        val span = xs[hi] - xs[lo]
        val t = if (span > 1e-9) (v - xs[lo]) / span else 0.0
        return ys[lo] + (ys[hi] - ys[lo]) * t
    }

    private fun toOklabCloud(argb: IntArray, count: Int): Array<DoubleArray> = Array(count) { i ->
        val px = argb[i]
        val r = SRGB_TO_LIN[(px ushr 16) and 0xFF]
        val g = SRGB_TO_LIN[(px ushr 8) and 0xFF]
        val b = SRGB_TO_LIN[px and 0xFF]
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        doubleArrayOf(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        )
    }

    private fun samplePixels(bitmap: Bitmap, maxEdge: Int): Triple<IntArray, Int, Int> {
        val w = bitmap.width
        val h = bitmap.height
        val s = min(1.0, maxEdge.toDouble() / max(w, h).toDouble())
        val sw = max(8, (w * s).roundToInt())
        val sh = max(8, (h * s).roundToInt())
        val scaled = if (sw != w || sh != h) Bitmap.createScaledBitmap(bitmap, sw, sh, true) else bitmap
        val px = IntArray(sw * sh)
        try {
            scaled.getPixels(px, 0, sw, 0, 0, sw, sh)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        return Triple(px, sw, sh)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
