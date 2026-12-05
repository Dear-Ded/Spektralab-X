package com.dearded.spektralab.advisor.director

import android.graphics.Bitmap
import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Edit
import com.dearded.spektralab.EditMask
import com.dearded.spektralab.Look
import com.dearded.spektralab.MaskKind
import com.dearded.spektralab.MaskTone
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class AnchorKind(val wireId: String) {
    FACE("anchor:face_0"),
    SKY_HORIZON("anchor:sky"),
    SUBJECT("anchor:subject"),
}

data class SpatialAnchor(
    val id: String,
    val kind: AnchorKind,
    val cx: Double,
    val cy: Double,
    val rx: Double,
    val ry: Double,
    val ax: Double = cx,
    val ay: Double = cy,
    val bx: Double = cx,
    val by: Double = cy,
    val meanLuma: Double = 0.5,
    val confidence: Double = 0.0,
) {
    fun toEditMask(tone: MaskTone, feather: Double = 62.0, inverted: Boolean = false): EditMask = when (kind) {
        AnchorKind.SKY_HORIZON -> EditMask(
            kind = MaskKind.LINEAR,
            inverted = inverted,
            amount = 100.0,
            tone = tone,
            ax = ax.coerceIn(0.0, 1.0),
            ay = ay.coerceIn(0.0, 1.0),
            bx = bx.coerceIn(0.0, 1.0),
            by = by.coerceIn(0.0, 1.0),
            feather = feather.coerceIn(15.0, 95.0),
        )
        AnchorKind.FACE, AnchorKind.SUBJECT -> EditMask(
            kind = MaskKind.RADIAL,
            inverted = inverted,
            amount = 100.0,
            tone = tone,
            ax = cx.coerceIn(0.05, 0.95),
            ay = cy.coerceIn(0.05, 0.95),
            rx = rx.coerceIn(0.08, 0.75),
            ry = ry.coerceIn(0.08, 0.75),
            angle = 0.0,
            feather = feather.coerceIn(25.0, 95.0),
        )
    }
}

enum class SceneMood(val wire: String) {
    GOLDEN_HOUR("golden_hour"),
    NEON_NIGHT("neon_night"),
    OVERCAST_PORTRAIT("overcast_portrait"),
    VERDANT_FOLIAGE("verdant_foliage"),
    HIGH_CONTRAST_STREET("high_contrast_street"),
    DAYLIGHT_NEUTRAL("daylight_neutral"),
}

data class OpticalAnalysis(
    val sampleWidth: Int,
    val sampleHeight: Int,
    val zoneFractions: List<Double>,        // 10 Ansel Adams zones (0..IX)
    val dynamicRangeStops: Double,
    val medianLuma: Double,
    val highlightClipFraction: Double,
    val shadowClipFraction: Double,
    val miredShift: Double,                 // + = warm/amber cast, - = cool/cyan-blue cast (-1..+1)
    val tintShift: Double,                  // + = magenta cast, - = green cast (-1..+1)
    val meanChroma: Double,
    val sharpnessScore: Double,
    val mood: SceneMood,
    val anchors: List<SpatialAnchor>,
) {
    fun anchor(id: String): SpatialAnchor? = anchors.firstOrNull { it.id == id }
}

/**
 * Layer 1 of Spektra AI Director: `<25 ms` zero-network colorimetric, Zone-System,
 * and semantic spatial-anchor analyzer (faces/skin, sky horizon, salient subject)
 * powering 1-Tap Auto Printer Lights and anchor-bound Dodge & Burn masks.
 */
object OnDeviceOpticalAnalyzer {
    private val SRGB_TO_LINEAR = FloatArray(256) { c ->
        val v = c / 255.0
        (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)).toFloat()
    }

    fun analyzeBitmap(bitmap: Bitmap, maxAnalysisEdge: Int = 192): OpticalAnalysis {
        val w = bitmap.width
        val h = bitmap.height
        require(w > 0 && h > 0 && !bitmap.isRecycled) { "Bitmap must be non-empty" }
        val scale = min(1.0, maxAnalysisEdge.toDouble() / max(w, h).toDouble())
        val sw = max(8, (w * scale).roundToInt())
        val sh = max(8, (h * scale).roundToInt())
        val work = if (sw != w || sh != h) Bitmap.createScaledBitmap(bitmap, sw, sh, true) else bitmap
        val argb = IntArray(sw * sh)
        try {
            work.getPixels(argb, 0, sw, 0, 0, sw, sh)
        } finally {
            if (work !== bitmap) work.recycle()
        }
        return analyzePixels(argb, sw, sh)
    }

    fun analyzePixels(argb: IntArray, width: Int, height: Int): OpticalAnalysis {
        require(width > 0 && height > 0 && argb.size >= width * height) { "Invalid pixel buffer" }
        val n = width * height
        val zones = IntArray(10)
        val luma = FloatArray(n)
        val linLuma = FloatArray(n)
        var clipLow = 0
        var clipHigh = 0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumWeight = 0.0
        var sumChroma = 0.0
        var greenDominantCount = 0
        var neonPixels = 0

        // Skin cluster accumulators
        var skinW = 0.0
        var skinX = 0.0
        var skinY = 0.0
        var skinX2 = 0.0
        var skinY2 = 0.0
        var skinLuma = 0.0

        val invW = 1.0 / width.toDouble()
        val invH = 1.0 / height.toDouble()

        for (y in 0 until height) {
            val ny = (y + 0.5) * invH
            val rowOff = y * width
            for (x in 0 until width) {
                val nx = (x + 0.5) * invW
                val px = argb[rowOff + x]
                val r8 = (px ushr 16) and 0xFF
                val g8 = (px ushr 8) and 0xFF
                val b8 = px and 0xFF

                val rl = SRGB_TO_LINEAR[r8]
                val gl = SRGB_TO_LINEAR[g8]
                val bl = SRGB_TO_LINEAR[b8]
                val yl = 0.2126f * rl + 0.7152f * gl + 0.0722f * bl
                linLuma[rowOff + x] = yl

                // Perceptual luma (sRGB code domain)
                val yp = (0.2126f * r8 + 0.7152f * g8 + 0.0722f * b8) / 255f
                luma[rowOff + x] = yp
                if (yp <= 0.02f) clipLow++
                if (yp >= 0.98f) clipHigh++
                val z = (yp * 10f).toInt().coerceIn(0, 9)
                zones[z]++

                val mx = max(rl, max(gl, bl))
                val mn = min(rl, min(gl, bl))
                val chr = (mx - mn).toDouble()
                sumChroma += chr
                if (gl > rl * 1.12f && gl > bl * 1.18f && yl > 0.03f) greenDominantCount++
                if (yp < 0.22f && chr > 0.28) neonPixels++

                // Midtone gray-world weight (avoids clipped highlights & crushed blacks)
                val gw = (1.0 - abs(yp - 0.45) * 1.8).coerceIn(0.05, 1.0)
                sumR += rl * gw
                sumG += gl * gw
                sumB += bl * gw
                sumWeight += gw

                // YCbCr skin chromaticity gate + central framing prior
                val cb = 128.0 - 0.168736 * r8 - 0.331264 * g8 + 0.5 * b8
                val cr = 128.0 + 0.5 * r8 - 0.418688 * g8 - 0.081312 * b8
                if (r8 > 75 && g8 > 40 && b8 > 25 && r8 > g8 && r8 > b8 &&
                    (r8 - min(g8, b8)) > 12 && cr in 134.0..176.0 && cb in 78.0..127.0 && yp in 0.12f..0.92f
                ) {
                    val centerPrior = (1.15 - hypot2(nx - 0.5, ny - 0.44)).coerceIn(0.25, 1.0)
                    skinW += centerPrior
                    skinX += nx * centerPrior
                    skinY += ny * centerPrior
                    skinX2 += nx * nx * centerPrior
                    skinY2 += ny * ny * centerPrior
                    skinLuma += yp * centerPrior
                }
            }
        }

        // Dynamic range in stops from 2nd to 98th percentile of linear luminance
        val sortedLin = linLuma.copyOf().also { it.sort() }
        val p02 = max(1e-4f, sortedLin[(n * 0.02).toInt().coerceIn(0, n - 1)])
        val p50 = max(1e-4f, sortedLin[n / 2])
        val p98 = max(p02, sortedLin[(n * 0.98).toInt().coerceIn(0, n - 1)])
        val drStops = (ln((p98 / p02).toDouble()) / ln(2.0)).coerceIn(0.5, 14.0)
        val sortedSrgb = luma.copyOf().also { it.sort() }
        val medianLuma = sortedSrgb[n / 2].toDouble()

        // Illuminant cast in log chromaticity ratios
        val mr = max(1e-4, sumR / max(1e-6, sumWeight))
        val mg = max(1e-4, sumG / max(1e-6, sumWeight))
        val mb = max(1e-4, sumB / max(1e-6, sumWeight))
        val miredShift = (ln(mr / mb) * 0.42).coerceIn(-1.0, 1.0)
        val rbGeom = sqrt(mr * mb)
        val tintShift = (ln(rbGeom / mg) * 0.65).coerceIn(-1.0, 1.0)

        // Focus sharpness (mean Laplacian energy) & upper-sky horizon detector
        var lapSum = 0.0
        var lapCount = 0
        val rowLuma = DoubleArray(height)
        val rowGrad = DoubleArray(height)
        val rowBlueExcess = DoubleArray(height)
        for (y in 0 until height) {
            var rlSum = 0.0
            var rgSum = 0.0
            var rbSum = 0.0
            for (x in 0 until width) {
                val idx = y * width + x
                val c = luma[idx].toDouble()
                rlSum += c
                val px = argb[idx]
                val r8 = (px ushr 16) and 0xFF
                val b8 = px and 0xFF
                rbSum += (b8 - r8) / 255.0
                if (x in 1 until width - 1 && y in 1 until height - 1) {
                    val lap = 4.0 * c - luma[idx - 1] - luma[idx + 1] - luma[idx - width] - luma[idx + width]
                    lapSum += lap * lap
                    rgSum += abs(luma[idx + 1] - luma[idx - 1]) + abs(luma[idx + width] - luma[idx - width])
                    lapCount++
                }
            }
            rowLuma[y] = rlSum / width
            rowGrad[y] = rgSum / max(1, width - 2)
            rowBlueExcess[y] = rbSum / width
        }
        val sharpness = if (lapCount > 0) sqrt(lapSum / lapCount) * 100.0 else 0.0

        val anchors = ArrayList<SpatialAnchor>(3)

        // 1. Face / Skin anchor
        val skinFraction = skinW / n.toDouble()
        if (skinFraction in 0.015..0.55) {
            val cx = (skinX / skinW).coerceIn(0.12, 0.88)
            val cy = (skinY / skinW).coerceIn(0.12, 0.88)
            val stdX = sqrt(max(0.0025, skinX2 / skinW - cx * cx))
            val stdY = sqrt(max(0.0025, skinY2 / skinW - cy * cy))
            anchors += SpatialAnchor(
                id = AnchorKind.FACE.wireId,
                kind = AnchorKind.FACE,
                cx = cx,
                cy = cy,
                rx = (stdX * 1.85).coerceIn(0.12, 0.42),
                ry = (stdY * 2.05).coerceIn(0.14, 0.48),
                meanLuma = (skinLuma / skinW).coerceIn(0.0, 1.0),
                confidence = (skinFraction * 12.0).coerceIn(0.35, 0.96),
            )
        }

        // 2. Sky / Horizon anchor (bright upper band with stronger gradient below horizon)
        val topRows = max(2, height * 2 / 5)
        val topMean = (0 until topRows).sumOf { rowLuma[it] } / topRows
        val botMean = (topRows until height).sumOf { rowLuma[it] } / max(1, height - topRows)
        val topSmooth = (0 until topRows).sumOf { rowGrad[it] } / topRows
        val topBlue = (0 until topRows).sumOf { rowBlueExcess[it] } / topRows
        if (topMean > botMean + 0.14 && topMean > 0.56 && (topSmooth < 0.09 || topBlue > 0.02)) {
            var horizonRow = topRows
            var bestJump = 0.0
            for (y in max(2, height / 8) until min(height - 2, height * 3 / 5)) {
                val jump = (rowLuma[y - 1] - rowLuma[y + 1]) + rowGrad[y] * 0.5
                if (jump > bestJump) {
                    bestJump = jump
                    horizonRow = y
                }
            }
            val hy = (horizonRow.toDouble() / height).coerceIn(0.18, 0.62)
            anchors += SpatialAnchor(
                id = AnchorKind.SKY_HORIZON.wireId,
                kind = AnchorKind.SKY_HORIZON,
                cx = 0.5,
                cy = hy * 0.5,
                rx = 0.5,
                ry = hy,
                ax = 0.5,
                ay = (hy + 0.10).coerceIn(0.15, 0.78),
                bx = 0.5,
                by = (hy - 0.16).coerceIn(0.02, 0.55),
                meanLuma = topMean,
                confidence = ((topMean - botMean) * 2.2).coerceIn(0.4, 0.95),
            )
        }

        // 3. Salient Subject Center anchor (contrast + chroma weighted centroid)
        var salW = 1e-6
        var salX = 0.5 * 1e-6
        var salY = 0.5 * 1e-6
        var salLuma = medianLuma * 1e-6
        for (y in 1 until height - 1) {
            val ny = (y + 0.5) * invH
            for (x in 1 until width - 1) {
                val nx = (x + 0.5) * invW
                val idx = y * width + x
                val c = luma[idx].toDouble()
                val edge = abs(luma[idx + 1] - luma[idx - 1]) + abs(luma[idx + width] - luma[idx - width])
                val centerBias = (1.2 - hypot2(nx - 0.5, ny - 0.5) * 1.35).coerceIn(0.15, 1.0)
                val wSal = (edge + 0.04) * centerBias
                salW += wSal
                salX += nx * wSal
                salY += ny * wSal
                salLuma += c * wSal
            }
        }
        anchors += SpatialAnchor(
            id = AnchorKind.SUBJECT.wireId,
            kind = AnchorKind.SUBJECT,
            cx = (salX / salW).coerceIn(0.20, 0.80),
            cy = (salY / salW).coerceIn(0.20, 0.80),
            rx = 0.36,
            ry = 0.38,
            meanLuma = (salLuma / salW).coerceIn(0.0, 1.0),
            confidence = 0.75,
        )

        val meanChroma = sumChroma / n
        val mood = when {
            medianLuma < 0.24 && (neonPixels.toDouble() / n > 0.03 || drStops > 7.2) -> SceneMood.NEON_NIGHT
            miredShift > 0.22 && medianLuma in 0.22..0.72 -> SceneMood.GOLDEN_HOUR
            anchors.any { it.kind == AnchorKind.FACE } && drStops < 5.5 -> SceneMood.OVERCAST_PORTRAIT
            greenDominantCount.toDouble() / n > 0.22 -> SceneMood.VERDANT_FOLIAGE
            drStops > 7.8 && (clipHigh.toDouble() / n > 0.015 || clipLow.toDouble() / n > 0.04) -> SceneMood.HIGH_CONTRAST_STREET
            else -> SceneMood.DAYLIGHT_NEUTRAL
        }

        return OpticalAnalysis(
            sampleWidth = width,
            sampleHeight = height,
            zoneFractions = zones.map { it.toDouble() / n.toDouble() },
            dynamicRangeStops = drStops,
            medianLuma = medianLuma,
            highlightClipFraction = clipHigh.toDouble() / n.toDouble(),
            shadowClipFraction = clipLow.toDouble() / n.toDouble(),
            miredShift = miredShift,
            tintShift = tintShift,
            meanChroma = meanChroma,
            sharpnessScore = sharpness,
            mood = mood,
            anchors = anchors,
        )
    }

    /**
     * Zero-network 1-Tap Auto Printer Lights: balances exposure headroom, print density,
     * enlarger Y/M filtration, and gentle face-dodge / sky-burn local masks.
     */
    fun computeAutoPrinterLights(analysis: OpticalAnalysis, base: Edit, catalog: Catalog): Edit {
        var next = base
        if (next.noFilm) {
            val defaultFilm = when (analysis.mood) {
                SceneMood.NEON_NIGHT -> "cinestill_800t"
                SceneMood.GOLDEN_HOUR -> "kodak_gold_200"
                SceneMood.VERDANT_FOLIAGE -> "fujifilm_pro_400h"
                else -> "kodak_portra_400"
            }.takeIf { catalog.film(it) != null } ?: catalog.films.firstOrNull { !it.bw && !it.positive }?.id ?: base.film
            val paper = catalog.film(defaultFilm)?.targetPrint ?: "kodak_supra_endura"
            next = catalog.normalize(next.copy(film = defaultFilm, paper = paper, noFilm = false, scanFilm = false))
        }

        // Camera exposure compensation: protect blown highlights, lift underexposed scenes
        val evDelta = when {
            analysis.highlightClipFraction > 0.045 -> -0.55
            analysis.highlightClipFraction > 0.018 -> -0.25
            analysis.medianLuma < 0.28 -> ((0.40 - analysis.medianLuma) * 1.8).coerceIn(0.15, 0.85)
            analysis.medianLuma > 0.68 -> -((analysis.medianLuma - 0.56) * 1.4).coerceIn(0.10, 0.65)
            else -> 0.0
        }
        val targetEv = (base.exposureEv + evDelta).coerceIn(-2.5, 2.5)

        // Enlarger print exposure: fine midtone density placement around Zone V (0.46 sRGB)
        val printDelta = ((analysis.medianLuma - 0.46) * 0.35).coerceIn(-0.18, 0.22)
        val targetPrint = (1.0 + printDelta).coerceIn(0.75, 1.35)

        // Enlarger Y/M color head: neutralize strong cast while retaining 40% natural golden-hour warmth
        val preserveWarmth = if (analysis.mood == SceneMood.GOLDEN_HOUR) 0.40 else 0.72
        val targetY = if (next.scanFilm) 0.0 else (-analysis.miredShift * 0.45 * preserveWarmth).coerceIn(-0.45, 0.45)
        val targetM = if (next.scanFilm) 0.0 else (analysis.tintShift * 0.40).coerceIn(-0.35, 0.35)

        // Anchor-bound darkroom Dodge & Burn masks
        val autoMasks = ArrayList<EditMask>()
        analysis.anchor(AnchorKind.FACE.wireId)?.let { face ->
            if (face.meanLuma < 0.54) {
                val dodgeStops = ((0.58 - face.meanLuma) * 1.1).coerceIn(0.12, 0.42)
                autoMasks += face.toEditMask(MaskTone(exposure = dodgeStops, shadows = 12.0), feather = 68.0)
            }
        }
        analysis.anchor(AnchorKind.SKY_HORIZON.wireId)?.let { sky ->
            if (sky.meanLuma > 0.68) {
                val burnStops = -((sky.meanLuma - 0.60) * 1.25).coerceIn(0.15, 0.55)
                autoMasks += sky.toEditMask(MaskTone(exposure = burnStops, highlights = -22.0), feather = 60.0)
            }
        }

        val mergedMasks = (base.look.masks.take(2) + autoMasks).take(4)
        return catalog.normalize(
            next.copy(
                exposureEv = round2(targetEv),
                printExposure = round2(targetPrint),
                yShift = round2(targetY),
                mShift = round2(targetM),
                look = next.look.copy(masks = mergedMasks),
            )
        )
    }

    /**
     * Generates 3 physically distinct Darkroom Contact Sheet strips (Natural, Cinema, Auteur B&W)
     * locally in `<15 ms`, grounded in the photo's measured Zones, illuminant, and spatial anchors.
     */
    fun buildOfflineThreeStrips(analysis: OpticalAnalysis, base: Edit, catalog: Catalog): List<DirectorStrip> {
        fun pickFilm(vararg candidates: String, bw: Boolean = false): String {
            for (id in candidates) if (catalog.film(id) != null) return id
            return catalog.films.firstOrNull { it.bw == bw }?.id ?: base.film
        }
        fun pickPaper(filmId: String, vararg candidates: String): String {
            catalog.film(filmId)?.targetPrint?.takeIf { catalog.paper(it) != null }?.let { return it }
            for (id in candidates) if (catalog.paper(id) != null) return id
            val isBw = catalog.film(filmId)?.bw == true
            return catalog.papers.firstOrNull { it.bw == isBw }?.id ?: base.paper
        }

        val balancedBase = computeAutoPrinterLights(analysis, base, catalog)

        // Strip 1: Natural Documentary (Portra 400 / Pro 400H / Ektar)
        val natFilm = when (analysis.mood) {
            SceneMood.VERDANT_FOLIAGE -> pickFilm("fujifilm_pro_400h", "kodak_portra_400")
            SceneMood.GOLDEN_HOUR -> pickFilm("kodak_portra_400", "kodak_gold_200")
            else -> pickFilm("kodak_portra_400", "fujifilm_c200")
        }
        val natPaper = pickPaper(natFilm, "kodak_supra_endura", "fujifilm_crystal_archive")
        val natEdit = catalog.normalize(
            balancedBase.copy(
                film = natFilm,
                paper = natPaper,
                noFilm = false,
                scanFilm = catalog.film(natFilm)?.positive == true,
                grainActive = true,
                grainAmount = 0.85,
                halationActive = true,
                halationAmount = 0.75,
                look = balancedBase.look.copy(
                    contrast = 6.0,
                    highlights = -14.0,
                    shadows = 10.0,
                    vibrance = 8.0,
                ),
            )
        )

        // Strip 2: Cinema Narrative (Vision3 500T / CineStill 800T / Vision3 250D)
        val cinFilm = when (analysis.mood) {
            SceneMood.NEON_NIGHT -> pickFilm("cinestill_800t", "kodak_vision3_500t")
            SceneMood.GOLDEN_HOUR -> pickFilm("kodak_vision3_250d", "kodak_gold_200")
            else -> pickFilm("kodak_vision3_500t", "kodak_vision3_250d", "cinestill_800t")
        }
        val cinPaper = pickPaper(cinFilm, "kodak_ektacolor_edge", "kodak_supra_endura")
        val subjMask = analysis.anchor(AnchorKind.SUBJECT.wireId)?.toEditMask(
            MaskTone(exposure = -0.22, contrast = 8.0),
            feather = 75.0,
            inverted = true,
        )
        val cinEdit = catalog.normalize(
            balancedBase.copy(
                film = cinFilm,
                paper = cinPaper,
                noFilm = false,
                scanFilm = false,
                yShift = (balancedBase.yShift - 0.10).coerceIn(-0.6, 0.6),
                halationActive = true,
                halationAmount = if (cinFilm == "cinestill_800t") 1.45 else 1.20,
                highlightBoostEv = 0.8,
                grainActive = true,
                grainAmount = 1.05,
                look = balancedBase.look.copy(
                    contrast = 14.0,
                    highlights = -20.0,
                    shadows = -6.0,
                    fade = 6.0,
                    vignette = -18.0,
                    masks = (balancedBase.look.masks.take(2) + listOfNotNull(subjMask)).take(4),
                ),
            )
        )

        // Strip 3: Auteur Silver Gelatin (Tri-X 400 / HP5 Plus / Acros II)
        val bwFilm = if (analysis.dynamicRangeStops > 7.2) {
            pickFilm("ilford_hp5_plus_400", "kodak_tri_x_400", bw = true)
        } else {
            pickFilm("kodak_tri_x_400", "fujifilm_neopan_acros_100_ii", bw = true)
        }
        val bwPaper = pickPaper(bwFilm, "ilford_multigrade_iv_rc_deluxe", "kodak_polymax_fine_art")
        val bwFilter = if (analysis.anchor(AnchorKind.SKY_HORIZON.wireId) != null) "w21" else "w12"
        val bwEdit = catalog.normalize(
            balancedBase.copy(
                film = bwFilm,
                paper = bwPaper,
                noFilm = false,
                scanFilm = false,
                yShift = 0.0,
                mShift = 0.0,
                cameraFilter = bwFilter,
                grainActive = true,
                grainAmount = 1.15,
                halationActive = true,
                halationAmount = 0.90,
                look = Look(
                    contrast = 18.0,
                    highlights = -12.0,
                    shadows = 8.0,
                    blackPoint = 4.0,
                    vignette = -14.0,
                    masks = balancedBase.look.masks.take(2),
                ),
            )
        )

        val drText = String.format(java.util.Locale.ROOT, "%.1f EV", analysis.dynamicRangeStops)
        return listOf(
            DirectorStrip(
                id = "natural",
                title = "自然纪实",
                subtitle = catalog.film(natFilm)?.label ?: natFilm,
                critique = "动态范围 $drText，校正放大机滤色头还原通透肤色与高光层次。",
                edit = natEdit,
            ),
            DirectorStrip(
                id = "cinema",
                title = "电影叙事",
                subtitle = catalog.film(cinFilm)?.label ?: cinFilm,
                critique = "强化钨丝灯电影卷冷暖分离与高光晕染，并以锚点暗角聚焦主体。",
                edit = cinEdit,
            ),
            DirectorStrip(
                id = "auteur",
                title = "大师银盐",
                subtitle = catalog.film(bwFilm)?.label ?: bwFilm,
                critique = "加载黄橙镜压暗天空并拉开中调反差，呈现经典暗房可变反差银盐质感。",
                edit = bwEdit,
            ),
        )
    }

    private fun hypot2(dx: Double, dy: Double): Double = sqrt(dx * dx + dy * dy)
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
