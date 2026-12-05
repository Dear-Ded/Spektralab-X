package com.dearded.spektralab

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.draw.clip

/**
 * The 调整 page: Layer 2 (Look), the adjustments to the finished print. Every
 * slider re-packs the last render (a few ms), so it follows the finger without
 * developing again. Grouped the way Lightroom and Capture One group them.
 */
@Composable
internal fun AdjustPage(ui: UiState, vm: EditorViewModel, enabled: Boolean) {
    val e = ui.edit
    val l = e.look
    fun set(next: Look) = vm.update(e.copy(look = next))
    val view = androidx.compose.ui.platform.LocalView.current

    // One segment on screen at a time (UI2.md 2.4); a dot marks the ones changed.
    val segments = ADJUST_SEGMENTS
    val edited = adjustEdited(l)
    fun resetSegment(i: Int) = set(resetAdjustSegment(l, i))
    // The segment lives in the editor's nav, so 修改记录 can open this page on one.
    val nav = LocalEditorNav.current
    var seg by nav::adjustSeg
    val assistantPort = LocalAssistant.current

    // One reset, for the segment on screen; the dots on the pills say which ones are changed,
    // and 重置全部 in the top bar takes everything back.
    PanelHeader(
        title = tr("调整"),
        resetLabel = tr("重置"), changed = edited[seg], enabled = enabled, onReset = { resetSegment(seg) },
        action = assistantEntry(enabled) {
            if (assistantPort != null && assistantPort !is AssistantSessionPort) nav.assistant = true
            else nav.workbench = true
        },
    )
    PillRow {
        segments.forEachIndexed { i, name ->
            SelectPill(selected = seg == i, onClick = { seg = i },
                label = { Text(name) }, enabled = enabled, edited = edited[i])
        }
    }

    // ui-polish: 光线 and 色彩 are a row of knobs and one dial (KnobRow.kt), all in reach.
    when (seg) {
        0 -> KnobRow("light", listOf(
            Knob("exposure", tr("曝光"), l.exposure, -3.0, 3.0, 0.0, "%+.2f EV", short = ::signed1, zone = Zones.all) { set(l.copy(exposure = it)) },
            Knob("contrast", tr("对比度"), l.contrast, -50.0, 50.0, 0.0, "%+.0f", zone = Zones.contrast) { set(l.copy(contrast = it)) },
            Knob("brightness", tr("亮度"), l.brightness, -50.0, 50.0, 0.0, "%+.0f", zone = Zones.mids) { set(l.copy(brightness = it)) },
            Knob("highlights", tr("高光"), l.highlights, -100.0, 100.0, 0.0, "%+.0f", zone = Zones.highlights, divider = true) { set(l.copy(highlights = it)) },
            Knob("shadows", tr("阴影"), l.shadows, -100.0, 100.0, 0.0, "%+.0f", zone = Zones.shadows) { set(l.copy(shadows = it)) },
            Knob("black", tr("黑场"), l.blackPoint, 0.0, 50.0, 0.0, "%.0f", short = ::plain0, zone = Zones.blacks) { set(l.copy(blackPoint = it)) },
            Knob("white", tr("白场"), l.whitePoint, 0.0, 50.0, 0.0, "%.0f", short = ::plain0, zone = Zones.whites) { set(l.copy(whitePoint = it)) },
        ), enabled, ui.image, imageVersion = ui.imageVersion, onDrag = vm::setInteracting)
        1 -> {
            WhiteBalancePickerButton(ui, vm, enabled)
            KnobRow("colour", listOf(
                Knob("temperature", tr("色温"), l.temperature, -100.0, 100.0, 0.0, "%+.0f", tint = DialTints.coolWarm) { set(l.copy(temperature = it)) },
                Knob("tint", tr("色调"), l.tint, -100.0, 100.0, 0.0, "%+.0f", tint = DialTints.greenMagenta) { set(l.copy(tint = it)) },
                Knob("saturation", tr("饱和度"), l.saturation, -100.0, 100.0, 0.0, "%+.0f", divider = true) { set(l.copy(saturation = it)) },
                Knob("vibrance", tr("自然饱和度"), l.vibrance, -100.0, 100.0, 0.0, "%+.0f") { set(l.copy(vibrance = it)) },
            ), enabled, ui.image, imageVersion = ui.imageVersion, onDrag = vm::setInteracting)
        }
        2 -> {
            // Two tools that never share the screen: one colour at a time, or one tonal zone.
            var tool by remember { mutableIntStateOf(0) }
            Segmented(listOf(tr("单色调整"), tr("色彩平衡")), tool, enabled) { tool = it }
            if (tool == 0) {
                var band by remember { mutableIntStateOf(0) }
                // The eight colours as one ribbon across the width: each a 44 dp segment, no aiming at a dot.
                // The chosen one stands out of the ribbon with a light edge; a changed one has a dot.
                Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Look.BANDS.forEachIndexed { i, (bandName, argb) ->
                        val on = band == i
                        val bandEdited = !l.hsl.getOrElse(i) { Band() }.neutral
                        val lift by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, Motion.fastSpatial(), label = "band")
                        Box(
                            Modifier.weight(1f).fillMaxHeight()
                                .graphicsLayer { scaleY = 0.78f + 0.22f * lift; alpha = if (enabled) 1f else 0.5f }
                                // A gel from a swatch book (Skeuo.kt): light through it, brightest in the middle,
                                // a sheen across the film; the chosen one is lifted out on a light rim.
                                .drawBehind {
                                    val r = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx())
                                    val c = Color(argb)
                                    drawRoundRect(Color.Black.copy(alpha = 0.5f), Offset(0f, 1.5f * density), size, r)
                                    drawRoundRect(androidx.compose.ui.graphics.Brush.radialGradient(
                                        listOf(androidx.compose.ui.graphics.lerp(c, Color.White, 0.18f + 0.1f * lift), c, androidx.compose.ui.graphics.lerp(c, Color.Black, 0.28f)),
                                        center = Offset(size.width * 0.5f, size.height * 0.42f), radius = size.maxDimension * 0.75f), cornerRadius = r)
                                    drawRoundRect(androidx.compose.ui.graphics.Brush.linearGradient(
                                        0f to Color.Transparent, 0.35f to Color.White.copy(alpha = 0.16f), 0.5f to Color.Transparent,
                                        start = Offset.Zero, end = Offset(size.width, size.height)), cornerRadius = r)
                                    drawRoundRect(Color.White.copy(alpha = 0.2f + 0.5f * lift), cornerRadius = r,
                                        style = androidx.compose.ui.graphics.drawscope.Stroke((0.6f + 1.4f * lift) * density))
                                }
                                .clip(Corners.s)
                                .selectable(selected = on, enabled = enabled, role = Role.Tab) {
                                    if (!on) { band = i; Feedback.play(view, Cue.Detent) }
                                }
                                .semantics { contentDescription = bandName },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (bandEdited) EditedDot(onFill = true, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp))
                        }
                    }
                }
                val b = l.hsl.getOrElse(band) { Band() }
                // Each dial shows where it goes: the hue either side of this colour, grey to the colour,
                // dark through it to light.
                val c = Color(Look.BANDS[band].second)
                val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(Look.BANDS[band].second.toInt(), it) }
                val hueTint: (Float) -> Color = { t -> Color.hsv(((hsv[0] + (t - 0.5f) * 60f) % 360f + 360f) % 360f, 0.5f, 0.84f) }
                KnobRow("band$band", listOf(
                    Knob("hue", tr("色相"), b.hue, -100.0, 100.0, 0.0, "%+.0f", tint = hueTint) { set(l.withBand(band, b.copy(hue = it))) },
                    Knob("sat", tr("饱和度"), b.sat, -100.0, 100.0, 0.0, "%+.0f", tint = { t -> androidx.compose.ui.graphics.lerp(Color(0xFF807E79), c, t) }) { set(l.withBand(band, b.copy(sat = it))) },
                    Knob("lum", tr("明亮度"), b.lum, -100.0, 100.0, 0.0, "%+.0f", tint = { t ->
                        if (t < 0.5f) androidx.compose.ui.graphics.lerp(Color(0xFF22201D), c, t * 2) else androidx.compose.ui.graphics.lerp(c, Color(0xFFE8E4DA), (t - 0.5f) * 2) }) { set(l.withBand(band, b.copy(lum = it))) },
                ), enabled, ui.image, imageVersion = ui.imageVersion, onDrag = vm::setInteracting)
            } else {
                var zone by remember { mutableIntStateOf(0) }
                Segmented(listOf(tr("全局"), tr("阴影"), tr("中间调"), tr("高光")), zone, enabled) { zone = it }
                val z = when (zone) { 1 -> l.shadowZone; 2 -> l.midZone; 3 -> l.highlightZone; else -> l.master }
                fun setZone(next: Zone) = set(when (zone) {
                    1 -> l.copy(shadowZone = next); 2 -> l.copy(midZone = next); 3 -> l.copy(highlightZone = next)
                    else -> l.copy(master = next)
                })
                LabeledSlider(tr("色相"), z.hue, 0.0, 360.0, 0.0, enabled, "%.0f°", onDrag = vm::setInteracting) { setZone(z.copy(hue = it)) }
                Adj(tr("强度"), z.sat, 0.0, 100.0, enabled, onDrag = vm::setInteracting) { setZone(z.copy(sat = it)) }
                Adj(tr("明亮度"), z.lum, -100.0, 100.0, enabled, onDrag = vm::setInteracting) { setZone(z.copy(lum = it)) }
            }
        }
        3 -> CurveEditor(l.curves, ui.image, enabled, imageVersion = ui.imageVersion, onDrag = vm::setInteracting) { set(l.copy(curves = it)) }
        4 -> PalettePad(l, enabled, onDrag = vm::setInteracting) { set(it) }
        else -> {
            Adj(tr("褪色"), l.fade, 0.0, 100.0, enabled, onDrag = vm::setInteracting) { set(l.copy(fade = it)) }
            Adj(tr("暗角"), l.vignette, -100.0, 100.0, enabled, onDrag = vm::setInteracting) { set(l.copy(vignette = it)) }
            // The range only does something once there is a vignette, so it is only there then.
            Expandable(l.vignette != 0.0) {
                LabeledSlider(tr("暗角范围"), l.vignetteMid, 0.0, 100.0, 50.0, enabled, "%.0f", onDrag = vm::setInteracting) { set(l.copy(vignetteMid = it)) }
            }
        }
    }
    MaskSection(ui, vm, enabled)   // edit-effects: 局部蒙版 (MaskPanel.kt)
}

/** The 调整 segments, in page order (UI2.md 2.4). */
internal val ADJUST_SEGMENTS get() = listOf(tr("光线"), tr("色彩"), tr("混色"), tr("曲线"), tr("调色盘"), tr("暗角"))

/** Which [ADJUST_SEGMENTS] differ from neutral; shared by the page's dots and 修改记录. */
internal fun adjustEdited(l: Look): List<Boolean> {
    val n = Look.NEUTRAL
    return listOf(
        l.exposure != n.exposure || l.contrast != n.contrast || l.brightness != n.brightness ||
            l.highlights != n.highlights || l.shadows != n.shadows || l.blackPoint != n.blackPoint ||
            l.whitePoint != n.whitePoint,
        l.temperature != n.temperature || l.tint != n.tint || l.saturation != n.saturation || l.vibrance != n.vibrance,
        l.hsl != n.hsl || l.master != n.master || l.shadowZone != n.shadowZone ||
            l.midZone != n.midZone || l.highlightZone != n.highlightZone,
        l.curves != n.curves,
        l.tone != l.toneHome || l.colour != l.colourHome,
        l.fade != n.fade || l.vignette != n.vignette || l.vignetteMid != n.vignetteMid,
    )
}

/** [l] with segment [i] back at neutral (调色盘 back to its style's own point). */
internal fun resetAdjustSegment(l: Look, i: Int): Look {
    val n = Look.NEUTRAL
    return when (i) {
        0 -> l.copy(exposure = n.exposure, contrast = n.contrast, brightness = n.brightness, highlights = n.highlights,
            shadows = n.shadows, blackPoint = n.blackPoint, whitePoint = n.whitePoint)
        1 -> l.copy(temperature = n.temperature, tint = n.tint, saturation = n.saturation, vibrance = n.vibrance)
        2 -> l.copy(hsl = n.hsl, master = n.master, shadowZone = n.shadowZone, midZone = n.midZone,
            highlightZone = n.highlightZone)
        3 -> l.copy(curves = n.curves)
        4 -> l.copy(tone = l.toneHome, colour = l.colourHome)
        else -> l.copy(fade = n.fade, vignette = n.vignette, vignetteMid = n.vignetteMid)
    }
}

@Composable
private fun Group(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = Palette.Accent,
        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
}

@Composable
private fun Adj(label: String, value: Double, min: Double, max: Double, enabled: Boolean,
                tint: ((Float) -> androidx.compose.ui.graphics.Color)? = null,
                onDrag: (Boolean) -> Unit = {}, onChange: (Double) -> Unit) {
    LabeledSlider(label, value, min, max, 0.0, enabled, "%+.0f", onDrag = onDrag, tint = tint, onChange = onChange)
}

/** A column of controls for a page; keeps AnimatedContent's pages the same shape. */
@Composable
internal fun PageColumn(content: @Composable () -> Unit) = Column { content() }

/** No photo yet: cohesive tactile entry using the darkroom key language, sample trial & half-frame diptych. */
@Composable
internal fun EmptyState(
    onPick: () -> Unit,
    onLightTable: () -> Unit = {},
    onSample: (() -> Unit)? = null,
    onHalfPair: (() -> Unit)? = null,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
        Text(
            "Spektralab-X",
            style = MaterialTheme.typography.titleMedium,
            color = Palette.OnSurface.copy(alpha = 0.90f),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            tr("实测胶片与相纸光谱冲印"),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.OnSurfaceSoft,
        )
        Spacer(Modifier.height(22.dp))
        PrimaryButton(
            tr("打开照片"),
            enabled = true,
            modifier = Modifier.height(50.dp).widthIn(min = 208.dp),
            onClick = onPick,
        )
        if (onSample != null || onHalfPair != null) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                onSample?.let { TonalButton(tr("拿样片试冲"), onClick = it) }
                onHalfPair?.let { TonalButton(tr("半格双拼"), onClick = it) }
            }
        }
        Spacer(Modifier.height(8.dp))
        QuietButton(tr("观片台"), onClick = onLightTable)
    }
}

private fun signed1(v: Double) = String.format(java.util.Locale.ROOT, "%+.1f", v).replace("-", "−")
private fun plain0(v: Double) = String.format(java.util.Locale.ROOT, "%.0f", v)
