package com.dearded.spektralab.advisor.director

import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Edit
import com.dearded.spektralab.MaskTone
import com.dearded.spektralab.tr
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Context-aware one-tap darkroom fixes detected directly from [OpticalAnalysis].
 * Only relevant fixes for the current photo are surfaced in the UI.
 */
enum class SmartFixKind(private val labelKey: String) {
    LIFT_FACE("提亮人脸"),
    BURN_SKY("压暗天空"),
    FIX_CAST("去偏色"),
    RECOVER_HIGHLIGHTS("拉回高光"),
    LIFT_SHADOWS("提亮暗部"),
    FOCUS_SUBJECT("聚焦主体");

    val label: String get() = tr(labelKey)
}

object SmartFixEngine {

    /** Returns the subset of smart fixes that meaningfully address this photo's light/colour state. */
    fun suggestFixes(analysis: OpticalAnalysis): List<SmartFixKind> = buildList {
        val face = analysis.anchor(AnchorKind.FACE.wireId)
        val sky = analysis.anchor(AnchorKind.SKY_HORIZON.wireId)
        val subject = analysis.anchor(AnchorKind.SUBJECT.wireId)

        if (face != null && (face.meanLuma < 0.56 || analysis.mood == SceneMood.INDOOR_WARM_PORTRAIT)) {
            add(SmartFixKind.LIFT_FACE)
        }
        if (sky != null && (sky.meanLuma > 0.54 || analysis.highlightClipFraction > 0.03)) {
            add(SmartFixKind.BURN_SKY)
        }
        if (abs(analysis.miredShift) > 0.14 || abs(analysis.tintShift) > 0.10) {
            add(SmartFixKind.FIX_CAST)
        }
        if (analysis.highlightClipFraction > 0.04 || analysis.medianLuma > 0.62) {
            add(SmartFixKind.RECOVER_HIGHLIGHTS)
        }
        if (analysis.shadowClipFraction > 0.10 || analysis.medianLuma < 0.34) {
            add(SmartFixKind.LIFT_SHADOWS)
        }
        if (subject != null) {
            add(SmartFixKind.FOCUS_SUBJECT)
        }
    }

    /** Applies the user's toggled [fixes] cleanly on top of [baseEdit] using physical masks and printer lights. */
    fun applyFixes(
        baseEdit: Edit,
        fixes: Set<SmartFixKind>,
        analysis: OpticalAnalysis,
        catalog: Catalog,
    ): Edit {
        if (fixes.isEmpty()) return baseEdit
        var out = baseEdit
        val extraMasks = baseEdit.look.masks.toMutableList()

        if (SmartFixKind.FIX_CAST in fixes) {
            val yCorr = (-analysis.miredShift * 0.42).coerceIn(-0.45, 0.45)
            val mCorr = (-analysis.tintShift * 0.35).coerceIn(-0.35, 0.35)
            out = if (out.noFilm || out.scanFilm) {
                out.copy(
                    look = out.look.copy(
                        temperature = (out.look.temperature + yCorr * 42.0).coerceIn(-60.0, 60.0),
                        tint = (out.look.tint + mCorr * 36.0).coerceIn(-50.0, 50.0),
                    )
                )
            } else {
                out.copy(
                    yShift = (out.yShift + yCorr).coerceIn(-0.85, 0.85),
                    mShift = (out.mShift + mCorr).coerceIn(-0.75, 0.75),
                )
            }
        }

        if (SmartFixKind.RECOVER_HIGHLIGHTS in fixes) {
            val expDelta = if (analysis.medianLuma > 0.62) -0.35 else -0.15
            out = out.copy(
                exposureEv = (out.exposureEv + expDelta).coerceIn(-3.0, 3.0),
                look = out.look.copy(
                    highlights = (out.look.highlights - 28.0).coerceIn(-100.0, 100.0),
                    whitePoint = (out.look.whitePoint - 6.0).coerceIn(-50.0, 50.0),
                ),
            )
        }

        if (SmartFixKind.LIFT_SHADOWS in fixes) {
            val expDelta = if (analysis.medianLuma < 0.30) 0.40 else 0.15
            out = out.copy(
                exposureEv = (out.exposureEv + expDelta).coerceIn(-3.0, 3.0),
                look = out.look.copy(
                    shadows = (out.look.shadows + 26.0).coerceIn(-100.0, 100.0),
                ),
            )
        }

        if (SmartFixKind.LIFT_FACE in fixes) {
            analysis.anchor(AnchorKind.FACE.wireId)?.let { face ->
                val boost = if (face.meanLuma < 0.38) 0.45 else 0.28
                extraMasks += face.toEditMask(
                    MaskTone(
                        exposure = boost,
                        shadows = 16.0,
                        temperature = if (analysis.miredShift > 0.16) -8.0 else 3.0,
                    ),
                    feather = 72.0,
                )
            }
        }

        if (SmartFixKind.BURN_SKY in fixes) {
            analysis.anchor(AnchorKind.SKY_HORIZON.wireId)?.let { sky ->
                extraMasks += sky.toEditMask(
                    MaskTone(exposure = -0.42, highlights = -26.0, contrast = 8.0),
                    feather = 58.0,
                )
            }
        }

        if (SmartFixKind.FOCUS_SUBJECT in fixes) {
            val subj = analysis.anchor(AnchorKind.SUBJECT.wireId)
            if (subj != null) {
                extraMasks += subj.toEditMask(
                    MaskTone(exposure = -0.30, contrast = 6.0),
                    feather = 78.0,
                    inverted = true,
                )
            } else {
                out = out.copy(
                    look = out.look.copy(vignette = (out.look.vignette - 18.0).coerceIn(-100.0, 100.0))
                )
            }
        }

        out = out.copy(look = out.look.copy(masks = extraMasks.take(4)))
        return catalog.normalize(out)
    }
}

/**
 * Generates concise, transparent recipe diff tags between [base] and [target] so the user
 * can see at a glance every physical parameter the assistant changed.
 */
object EditDiffSummary {
    fun describe(base: Edit, target: Edit, catalog: Catalog): List<String> = buildList {
        if (target.noFilm != base.noFilm || (!target.noFilm && target.film != base.film)) {
            if (target.noFilm) add(tr("无胶卷"))
            else {
                val label = catalog.film(target.film)?.label
                    ?.removePrefix("Kodak ")?.removePrefix("Fujifilm ")?.removePrefix("Ilford ")
                    ?: target.film
                add(label)
            }
        }
        val dExp = (target.exposureEv - base.exposureEv) + (target.look.exposure - base.look.exposure)
        if (abs(dExp) >= 0.12) {
            add(tr("曝光 {0}", String.format(Locale.ROOT, "%+.1f EV", dExp)))
        }
        val dWarm = (target.look.temperature - base.look.temperature) + (base.yShift - target.yShift) * 45.0
        if (abs(dWarm) >= 4.0) {
            add(if (dWarm > 0) tr("色温偏暖") else tr("色温偏冷"))
        }
        val dCon = target.look.contrast - base.look.contrast
        if (abs(dCon) >= 4.0) {
            add(if (dCon > 0) tr("反差增强") else tr("反差柔和"))
        }
        val dHi = target.look.highlights - base.look.highlights
        if (abs(dHi) >= 6.0) {
            add(if (dHi < 0) tr("压高光 {0}", dHi.roundToInt()) else tr("提亮高光 +{0}", dHi.roundToInt()))
        }
        val dSh = target.look.shadows - base.look.shadows
        if (abs(dSh) >= 6.0) {
            add(if (dSh > 0) tr("提暗部 +{0}", dSh.roundToInt()) else tr("压暗部 {0}", dSh.roundToInt()))
        }
        val dHalo = target.halationAmount - base.halationAmount
        if (target.halationActive && (dHalo >= 0.18 || !base.halationActive)) {
            add(tr("高光光晕"))
        } else if (!target.halationActive && base.halationActive) {
            add(tr("关闭光晕"))
        }
        val dGrain = target.grainAmount - base.grainAmount
        if (target.grainActive && abs(dGrain) >= 0.20) {
            add(if (dGrain > 0) tr("增强颗粒") else tr("细腻颗粒"))
        }
        val dMask = target.look.masks.size - base.look.masks.size
        if (dMask > 0) {
            add(tr("局部遮挡 ×{0}", dMask))
        }
    }.take(6)
}

data class PromptInterpretResult(
    val edit: Edit,
    val summary: String,
    val matched: Boolean,
)

/**
 * 100% offline, deterministic natural-language darkroom interpreter supporting both complete
 * photographic vibes (e.g. "日系清透人像", "王家卫霓虹雨夜", "高级黑白银盐") and multi-turn
 * incremental adjustments ("再暖一点", "压暗天空", "提亮人脸", "颗粒细一点", "加红晕").
 */
object OfflinePromptInterpreter {

    fun interpret(
        rawPrompt: String,
        currentEdit: Edit,
        analysis: OpticalAnalysis?,
        catalog: Catalog,
    ): PromptInterpretResult {
        val text = rawPrompt.trim()
        if (text.isEmpty()) return PromptInterpretResult(currentEdit, "", matched = false)
        val lower = text.lowercase(Locale.ROOT)

        val intensity = when {
            containsAny(lower, "大幅", "很", "非常", "强烈", "重一点", "重些", "明显", "strong", "heavy", "much") -> 1.45
            containsAny(lower, "一点", "稍微", "轻微", "略微", "微调", "少许", "slightly", "subtle", "touch") -> 0.72
            else -> 1.0
        }

        var out = currentEdit
        val notes = mutableListOf<String>()

        fun pickFilm(vararg ids: String): String? = ids.firstOrNull { catalog.film(it) != null }
        fun ensureFilm(id: String?, positiveDefault: Boolean = false) {
            val resolved = id ?: return
            val filmInfo = catalog.film(resolved) ?: return
            val paper = if (filmInfo.positive) out.paper
            else catalog.papers.firstOrNull { !it.bw && it.id == "kodak_supra_endura" }?.id
                ?: catalog.papers.firstOrNull { it.bw == filmInfo.bw }?.id
                ?: out.paper
            out = out.copy(
                noFilm = false,
                film = resolved,
                paper = paper,
                scanFilm = filmInfo.positive || positiveDefault,
                grainActive = true,
                halationActive = true,
            )
        }

        // 1. Explicit film stock mentions
        when {
            containsAny(lower, "portra 400", "portra400", "波尔特拉") -> { ensureFilm(pickFilm("kodak_portra_400")); notes += "Portra 400" }
            containsAny(lower, "portra 160", "portra160") -> { ensureFilm(pickFilm("kodak_portra_160", "kodak_portra_400")); notes += "Portra 160" }
            containsAny(lower, "gold", "柯达金") -> { ensureFilm(pickFilm("kodak_gold_200")); notes += "Gold 200" }
            containsAny(lower, "ektar") -> { ensureFilm(pickFilm("kodak_ektar_100")); notes += "Ektar 100" }
            containsAny(lower, "cinestill", "800t") -> { ensureFilm(pickFilm("cinestill_800t", "kodak_vision3_500t")); notes += "CineStill 800T" }
            containsAny(lower, "500t", "vision3") -> { ensureFilm(pickFilm("kodak_vision3_500t", "kodak_vision3_250d")); notes += "Vision3" }
            containsAny(lower, "velvia") -> { ensureFilm(pickFilm("fujifilm_velvia_100", "fujifilm_velvia_50"), true); notes += "Velvia" }
            containsAny(lower, "provia") -> { ensureFilm(pickFilm("fujifilm_provia_100f"), true); notes += "Provia 100F" }
            containsAny(lower, "pro 400h", "400h", "富士空气", "日系清透", "空气感", "日系") -> {
                ensureFilm(pickFilm("fujifilm_pro_400h", "fujifilm_c200", "kodak_portra_400"))
                out = out.copy(
                    exposureEv = (out.exposureEv + 0.30 * intensity).coerceIn(-3.0, 3.0),
                    look = out.look.copy(
                        contrast = (out.look.contrast - 10.0 * intensity).coerceIn(-100.0, 100.0),
                        highlights = (out.look.highlights - 14.0 * intensity).coerceIn(-100.0, 100.0),
                        shadows = (out.look.shadows + 18.0 * intensity).coerceIn(-100.0, 100.0),
                        temperature = (out.look.temperature - 8.0 * intensity).coerceIn(-100.0, 100.0),
                        fade = maxOf(out.look.fade, 8.0 * intensity).coerceIn(0.0, 60.0),
                    ),
                )
                notes += tr("日系清透胶片")
            }
            containsAny(lower, "王家卫", "霓虹", "赛博", "雨夜", "夜景", "港风", "neon", "wong kar") -> {
                ensureFilm(pickFilm("cinestill_800t", "kodak_vision3_500t"))
                out = out.copy(
                    halationActive = true,
                    halationAmount = (1.35 * intensity).coerceIn(0.6, 2.2),
                    look = out.look.copy(
                        contrast = (out.look.contrast + 12.0 * intensity).coerceIn(-100.0, 100.0),
                        highlights = (out.look.highlights - 12.0 * intensity).coerceIn(-100.0, 100.0),
                        temperature = (out.look.temperature - 10.0 * intensity).coerceIn(-100.0, 100.0),
                        tint = (out.look.tint - 6.0 * intensity).coerceIn(-100.0, 100.0),
                        vignette = (out.look.vignette - 14.0 * intensity).coerceIn(-100.0, 100.0),
                    ),
                )
                notes += tr("电影夜景冷暖与红晕")
            }
            containsAny(lower, "电影", "cinema", "cinematic") -> {
                ensureFilm(pickFilm("kodak_vision3_500t", "kodak_vision3_250d", "cinestill_800t"))
                out = out.copy(
                    halationActive = true,
                    halationAmount = (1.15 * intensity).coerceIn(0.5, 2.0),
                    look = out.look.copy(
                        contrast = (out.look.contrast + 10.0 * intensity).coerceIn(-100.0, 100.0),
                        shadows = (out.look.shadows + 6.0 * intensity).coerceIn(-100.0, 100.0),
                        vignette = (out.look.vignette - 12.0 * intensity).coerceIn(-100.0, 100.0),
                    ),
                )
                notes += tr("电影胶片反差")
            }
            containsAny(lower, "黑白", "银盐", "monochrome", "b&w", "bw", "tri-x", "hp5", "acros") -> {
                val bwId = when {
                    containsAny(lower, "acros") -> pickFilm("fujifilm_neopan_acros_100_ii", "kodak_tri_x_400")
                    containsAny(lower, "hp5") -> pickFilm("ilford_hp5_plus_400", "kodak_tri_x_400")
                    else -> pickFilm("kodak_tri_x_400", "ilford_hp5_plus_400", "fujifilm_neopan_acros_100_ii")
                }
                ensureFilm(bwId)
                out = out.copy(
                    look = out.look.copy(
                        contrast = (out.look.contrast + 16.0 * intensity).coerceIn(-100.0, 100.0),
                        blackPoint = (out.look.blackPoint + 5.0 * intensity).coerceIn(-50.0, 50.0),
                    ),
                )
                notes += tr("黑白银盐")
            }
            containsAny(lower, "复古", "怀旧", "老照片", "vintage", "retro", "暖调胶片") -> {
                ensureFilm(pickFilm("kodak_gold_200", "kodak_ultramax_400", "kodak_portra_400"))
                out = out.copy(
                    grainActive = true,
                    grainAmount = (1.15 * intensity).coerceIn(0.5, 2.0),
                    look = out.look.copy(
                        temperature = (out.look.temperature + 14.0 * intensity).coerceIn(-100.0, 100.0),
                        fade = (out.look.fade + 12.0 * intensity).coerceIn(0.0, 70.0),
                        contrast = (out.look.contrast - 6.0 * intensity).coerceIn(-100.0, 100.0),
                    ),
                )
                notes += tr("复古暖调与柔和暗部")
            }
        }

        // 2. Targeted local region adjustments (uses optical analysis anchors if present)
        val fixes = mutableSetOf<SmartFixKind>()
        if (containsAny(lower, "压暗天空", "天空暗", "天空压", "darken sky", "sky")) {
            fixes += SmartFixKind.BURN_SKY
            notes += tr("压暗天空高光")
        }
        if (containsAny(lower, "人脸", "人像", "肤色", "白皙", "提亮人", "portrait", "skin", "face")) {
            fixes += SmartFixKind.LIFT_FACE
            if (containsAny(lower, "通透", "白皙", "clean", "clear")) {
                out = out.copy(
                    look = out.look.copy(
                        temperature = (out.look.temperature - 5.0 * intensity).coerceIn(-100.0, 100.0),
                        highlights = (out.look.highlights - 8.0 * intensity).coerceIn(-100.0, 100.0),
                        shadows = (out.look.shadows + 12.0 * intensity).coerceIn(-100.0, 100.0),
                    )
                )
            }
            notes += tr("提亮并保护人像肤色")
        }
        if (containsAny(lower, "去黄", "去偏色", "校正色偏", "白平衡", "偏黄", "发黄", "fix cast", "neutral")) {
            if (analysis != null) fixes += SmartFixKind.FIX_CAST
            else out = out.copy(look = out.look.copy(temperature = (out.look.temperature - 14.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("中和偏色")
        }
        if (containsAny(lower, "聚焦主体", "背景暗", "压暗背景", "压暗四周", "暗角", "vignette")) {
            fixes += SmartFixKind.FOCUS_SUBJECT
            notes += tr("聚焦主体")
        }
        if (fixes.isNotEmpty() && analysis != null) {
            out = SmartFixEngine.applyFixes(out, fixes, analysis, catalog)
        }

        // 3. Fine-grained incremental darkroom adjustments (composable across turns)
        if (containsAny(lower, "更暖", "暖一点", "偏暖", "暖调", "温暖", "warmer", "warm")) {
            out = out.copy(look = out.look.copy(temperature = (out.look.temperature + 12.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("色温更暖")
        }
        if (containsAny(lower, "更冷", "冷一点", "偏冷", "冷调", "清冷", "青蓝", "cooler", "cool", "cold")) {
            out = out.copy(look = out.look.copy(temperature = (out.look.temperature - 12.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("色温更冷")
        }
        if (containsAny(lower, "更亮", "亮一点", "提亮", "brighter", "bright")) {
            out = out.copy(exposureEv = (out.exposureEv + 0.35 * intensity).coerceIn(-3.0, 3.0))
            notes += tr("整体提亮")
        }
        if (containsAny(lower, "更暗", "暗一点", "压暗", "低调", "darker", "moody") && !containsAny(lower, "压暗天空", "压暗背景", "压暗四周")) {
            out = out.copy(exposureEv = (out.exposureEv - 0.35 * intensity).coerceIn(-3.0, 3.0))
            notes += tr("整体压暗")
        }
        if (containsAny(lower, "高光压", "压高光", "高光过曝", "高光细节", "recover highlight")) {
            out = out.copy(look = out.look.copy(highlights = (out.look.highlights - 22.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("压回高光")
        }
        if (containsAny(lower, "暗部提", "提暗部", "暗部细节", "阴影提亮", "lift shadow")) {
            out = out.copy(look = out.look.copy(shadows = (out.look.shadows + 22.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("提亮暗部")
        }
        if (containsAny(lower, "反差大", "高反差", "更硬", "更有层次", "对比强", "contrast", "punchy")) {
            out = out.copy(look = out.look.copy(contrast = (out.look.contrast + 14.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("增强反差")
        }
        if (containsAny(lower, "柔和", "反差小", "低反差", "温柔", "soft", "gentle")) {
            out = out.copy(look = out.look.copy(contrast = (out.look.contrast - 14.0 * intensity).coerceIn(-100.0, 100.0)))
            notes += tr("柔和反差")
        }
        if (containsAny(lower, "通透", "干净", "清晰", "crisp", "clear")) {
            out = out.copy(
                look = out.look.copy(
                    contrast = (out.look.contrast + 8.0 * intensity).coerceIn(-100.0, 100.0),
                    blackPoint = (out.look.blackPoint + 4.0 * intensity).coerceIn(-50.0, 50.0),
                    fade = (out.look.fade - 8.0 * intensity).coerceIn(0.0, 100.0),
                )
            )
            notes += tr("画面更通透")
        }
        if (containsAny(lower, "鲜艳", "浓郁", "饱和", "vibrant", "rich", "vivid")) {
            out = out.copy(
                look = out.look.copy(
                    vibrance = (out.look.vibrance + 16.0 * intensity).coerceIn(-100.0, 100.0),
                    saturation = (out.look.saturation + 8.0 * intensity).coerceIn(-100.0, 100.0),
                )
            )
            notes += tr("色彩更浓郁")
        }
        if (containsAny(lower, "清淡", "淡雅", "低饱和", "素雅", "muted", "desat")) {
            out = out.copy(
                look = out.look.copy(
                    saturation = (out.look.saturation - 16.0 * intensity).coerceIn(-100.0, 100.0),
                    vibrance = (out.look.vibrance - 8.0 * intensity).coerceIn(-100.0, 100.0),
                )
            )
            notes += tr("色彩更清淡")
        }
        if (containsAny(lower, "褪色", "灰蒙", "雾感", "空气灰", "fade", "matte")) {
            out = out.copy(look = out.look.copy(fade = (out.look.fade + 16.0 * intensity).coerceIn(0.0, 80.0)))
            notes += tr("暗部柔和褪色")
        }
        if (containsAny(lower, "关光晕", "去掉光晕", "无光晕", "no halation")) {
            out = out.copy(halationActive = false, halationAmount = 0.0)
            notes += tr("关闭光晕")
        } else if (containsAny(lower, "光晕", "红晕", "晕染", "halation", "bloom")) {
            out = out.copy(
                halationActive = true,
                halationAmount = (maxOf(0.8, out.halationAmount) + 0.45 * intensity).coerceIn(0.4, 2.4),
            )
            notes += tr("增强高光光晕")
        }
        if (containsAny(lower, "去颗粒", "无颗粒", "关颗粒", "no grain")) {
            out = out.copy(grainActive = false, grainAmount = 0.0)
            notes += tr("关闭颗粒")
        } else if (containsAny(lower, "颗粒细", "细颗粒", "细腻", "fine grain")) {
            out = out.copy(grainActive = true, grainAmount = (out.grainAmount * 0.65).coerceIn(0.25, 0.85))
            notes += tr("颗粒更细腻")
        } else if (containsAny(lower, "颗粒", "胶片味", "粗颗粒", "grain", "film look")) {
            if (out.noFilm) ensureFilm(pickFilm("kodak_portra_400", "kodak_gold_200"))
            out = out.copy(
                grainActive = true,
                grainAmount = (maxOf(0.8, out.grainAmount) + 0.40 * intensity).coerceIn(0.5, 2.2),
            )
            notes += tr("增强胶片颗粒")
        }

        val normalized = catalog.normalize(out)
        val matched = notes.isNotEmpty() && normalized != currentEdit
        val summary = notes.distinct().joinToString(" · ")
        return PromptInterpretResult(normalized, summary, matched)
    }

    private fun containsAny(haystack: String, vararg needles: String): Boolean =
        needles.any { haystack.contains(it) }
}
