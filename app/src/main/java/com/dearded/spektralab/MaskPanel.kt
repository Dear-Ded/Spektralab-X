package com.dearded.spektralab

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.heightIn
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What the 蒙版 section on the 调整 page and the overlay on the photo share:
 * the editor shows one of each. The brush settings are the tool's, not the
 * photo's, so they live here and not in the Look.
 */
internal object MaskUi {
    /** The section is expanded on screen: the overlay draws and takes its gestures. */
    var open by mutableStateOf(false)
    var selected by mutableIntStateOf(0)
    /** The 按住显示范围 button is held. */
    var peeking by mutableStateOf(false)
    /** A handle or the brush is being dragged on the photo. */
    var dragging by mutableStateOf(false)
    var erase by mutableStateOf(false)
    var brushSize by mutableFloatStateOf(6f)    // % of the long edge
    var brushSoft by mutableFloatStateOf(50f)
    var brushFlow by mutableFloatStateOf(60f)
    /** Where the overlay sends its edits; set while the section is composed. */
    var vm: EditorViewModel? = null
}

private fun EditorViewModel.setMasks(f: (List<EditMask>) -> List<EditMask>) {
    val e = ui.value.edit
    update(e.copy(look = e.look.copy(masks = f(e.look.masks))))
}

private fun EditorViewModel.setMask(i: Int, f: (EditMask) -> EditMask) =
    setMasks { l -> if (i in l.indices) l.toMutableList().also { it[i] = f(it[i]) } else l }

/**
 * 局部蒙版 (upstream SpektraLab's masks, Model/Mask.swift): each mask is one
 * region — a linear or radial gradient, or brush strokes — with its own set
 * of upstream's local adjustments. Layer 2, so every change re-packs the last
 * render. Collapsed by default under the 调整 page's segments.
 */
@Composable
internal fun MaskSection(ui: UiState, vm: EditorViewModel, enabled: Boolean) {
    val masks = ui.edit.look.masks
    var open by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(vm) {
        MaskUi.vm = vm
        onDispose { MaskUi.vm = null; MaskUi.open = false }
    }
    SideEffect { MaskUi.open = open && enabled }
    val sel = MaskUi.selected.coerceIn(0, max(0, masks.size - 1))

    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("局部蒙版"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = { open = !open }) {
            Text(when { open -> tr("收起"); masks.isEmpty() -> tr("展开"); else -> tr("展开（{0} 个）", masks.size) })
        }
    }
    if (!open) return

    if (masks.isNotEmpty()) Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        masks.forEachIndexed { i, m ->
            SelectPill(selected = i == sel, onClick = { MaskUi.selected = i },
                label = { Text("${i + 1} · ${m.kind.label}") }, enabled = enabled, edited = m.active)
        }
    }
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MaskKind.entries.forEach { k ->
            SelectPill(selected = false, onClick = {
                vm.setMasks { it + EditMask.make(k) }
                MaskUi.selected = masks.size
            }, label = { Text("+ ${k.label}") }, enabled = enabled && masks.size < LocalEdits.MAX_MASKS)
        }
    }
    if (masks.isEmpty()) return

    val m = masks[sel]
    fun set(f: (EditMask) -> EditMask) = vm.setMask(sel, f)
    Hint(when (m.kind) {
        MaskKind.LINEAR -> tr("拖两端改方向和过渡，拖中间移动。")
        MaskKind.RADIAL -> tr("拖中心移动，拖边上的点改大小和角度。")
        MaskKind.BRUSH -> tr("单指涂，双指缩放。")
    })
    // ui2_snapseed.md 8 #1: the photo stays uncoloured while you judge it; the coverage
    // shows only while this is held, or while a handle or the brush is dragged.
    HoldToShow(enabled)
    SwitchRow(tr("反选"), m.inverted, enabled) { on -> set { it.copy(inverted = on) } }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(enabled = enabled && masks.size < LocalEdits.MAX_MASKS, onClick = {
            vm.setMasks { it + m.copy(inverted = !m.inverted, tone = MaskTone()) }
            MaskUi.selected = masks.size
        }) { Text(tr("复制并反选")) }
        TextButton(enabled = enabled, onClick = {
            vm.setMasks { l -> l.filterIndexed { j, _ -> j != sel } }
            MaskUi.selected = max(0, sel - 1)
        }) { Text(tr("删除这个蒙版"), color = Palette.Warning) }
    }

    val drag = vm::setInteracting
    LabeledSlider(tr("总量"), m.amount, 0.0, 100.0, 100.0, enabled, "%.0f", onDrag = drag) { v -> set { it.copy(amount = v) } }
    when (m.kind) {
        MaskKind.RADIAL -> {
            LabeledSlider(tr("羽化"), m.feather, 0.0, 100.0, 50.0, enabled, "%.0f", onDrag = drag) { v -> set { it.copy(feather = v) } }
        }
        MaskKind.BRUSH -> {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                SelectPill(selected = !MaskUi.erase, onClick = { MaskUi.erase = false }, label = { Text(tr("涂抹")) }, enabled = enabled)
                SelectPill(selected = MaskUi.erase, onClick = { MaskUi.erase = true }, label = { Text(tr("擦除")) }, enabled = enabled)
            }
            LabeledSlider(tr("画笔大小"), MaskUi.brushSize.toDouble(), 1.0, 30.0, 6.0, enabled, "%.0f%%") { MaskUi.brushSize = it.toFloat() }
            LabeledSlider(tr("柔和度"), MaskUi.brushSoft.toDouble(), 0.0, 100.0, 50.0, enabled, "%.0f") { MaskUi.brushSoft = it.toFloat() }
            LabeledSlider(tr("流量"), MaskUi.brushFlow.toDouble(), 5.0, 100.0, 60.0, enabled, "%.0f") { MaskUi.brushFlow = it.toFloat() }
            TextButton(enabled = enabled && m.stamps.isNotEmpty(), onClick = { set { it.copy(stamps = emptyList()) } }) {
                Text(tr("清除笔画"))
            }
        }
        MaskKind.LINEAR -> Unit
    }

    Text(tr("这个蒙版的调整"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    val t = m.tone
    fun tone(f: (MaskTone) -> MaskTone) = set { it.copy(tone = f(it.tone)) }
    LabeledSlider(tr("曝光"), t.exposure, -3.0, 3.0, 0.0, enabled, "%+.2f EV", onDrag = drag) { v -> tone { it.copy(exposure = v) } }
    LabeledSlider(tr("对比度"), t.contrast, -50.0, 50.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(contrast = v) } }
    LabeledSlider(tr("亮度"), t.brightness, -50.0, 50.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(brightness = v) } }
    LabeledSlider(tr("高光"), t.highlights, -100.0, 100.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(highlights = v) } }
    LabeledSlider(tr("阴影"), t.shadows, -100.0, 100.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(shadows = v) } }
    LabeledSlider(tr("黑场"), t.blackPoint, 0.0, 50.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(blackPoint = v) } }
    LabeledSlider(tr("白场"), t.whitePoint, 0.0, 50.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(whitePoint = v) } }
    LabeledSlider(tr("色温"), t.temperature, -100.0, 100.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(temperature = v) } }
    LabeledSlider(tr("色调"), t.tint, -100.0, 100.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(tint = v) } }
    LabeledSlider(tr("饱和度"), t.saturation, -100.0, 100.0, 0.0, enabled, "%+.0f", onDrag = drag) { v -> tone { it.copy(saturation = v) } }
    TextButton(enabled = enabled && !t.neutral, onClick = { set { it.copy(tone = MaskTone()) } }) { Text(tr("重置这个蒙版的调整")) }
}

/**
 * 灰尘与划痕 on the 效果 page: scan dust, hairs and scratches, procedural from
 * a seed (layer2_local.hpp), so the same photo exports the same specks every
 * time. Layer 2 like the masks: a drag re-packs, nothing develops again.
 */
@Composable
internal fun DustSection(look: Look, enabled: Boolean, onDrag: (Boolean) -> Unit, onChange: (Look) -> Unit) {
    val d = look.dust
    fun set(next: Dust) = onChange(look.copy(dust = next))
    Spacer(Modifier.height(8.dp))
    SwitchRow(tr("灰尘与划痕"), d.strength > 0, enabled) { on -> set(d.copy(strength = if (on) 50.0 else 0.0)) }
    if (d.strength <= 0) return
    LabeledSlider(tr("灰尘强度"), d.strength, 1.0, 100.0, 50.0, enabled, "%.0f", onDrag = onDrag) { set(d.copy(strength = it)) }
    LabeledSlider(tr("灰尘数量"), d.count, 0.0, 100.0, 35.0, enabled, "%.0f", onDrag = onDrag) { set(d.copy(count = it)) }
    LabeledSlider(tr("灰尘大小"), d.size, 0.0, 100.0, 50.0, enabled, "%.0f", onDrag = onDrag) { set(d.copy(size = it)) }
    LabeledSlider(tr("黑点比例"), d.dark, 0.0, 100.0, 20.0, enabled, "%.0f%%", onDrag = onDrag) { set(d.copy(dark = it)) }
    LabeledSlider(tr("划痕"), d.scratches, 0.0, 100.0, 0.0, enabled, "%.0f", onDrag = onDrag) { set(d.copy(scratches = it)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("灰尘位置"), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        TextButton(enabled = enabled, onClick = { set(d.copy(seed = kotlin.random.Random.nextInt(1, Dust.MAX_SEED))) }) {
            Text(tr("换一组位置"))
        }
    }
    TextButton(enabled = enabled && d != Dust(strength = d.strength), onClick = { set(Dust(strength = d.strength)) }) {
        Text(tr("恢复默认"))
    }
}

/** 按住显示范围: shows the coverage only while pressed, then it lingers 300 ms and fades. */
@Composable
private fun HoldToShow(enabled: Boolean) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    SideEffect { MaskUi.peeking = enabled && pressed }
    DisposableEffect(Unit) { onDispose { MaskUi.peeking = false } }
    androidx.compose.material3.OutlinedButton(
        onClick = {}, enabled = enabled, interactionSource = press,
        modifier = Modifier.pressScale(press),
    ) { Text(if (pressed) tr("松开隐藏") else tr("按住显示范围")) }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        GrooveSwitch(checked, enabled)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 4.dp))
}

// --- the overlay on the photo ------------------------------------------------

/**
 * Where the print sits in the preview box, as FramedImage lays it out, and
 * the long-edge units layer2_local.hpp measures in: one unit is the print's
 * long side in pixels, the same on both axes.
 */
private class Place(val left: Float, val top: Float, val width: Float, val height: Float, val aspect: Double) {
    val long get() = max(width, height)
    fun px(x: Double, y: Double) = Offset(left + x.toFloat() * long, top + y.toFloat() * long)
    fun le(o: Offset) = ((o.x - left) / long).toDouble() to ((o.y - top) / long).toDouble()
    fun uv(o: Offset) = ((o.x - left) / width).toDouble() to ((o.y - top) / height).toDouble()
    fun at(u: Double, v: Double) = Offset(left + u.toFloat() * width, top + v.toFloat() * height)
}

private enum class Grip { A, B, MID, CENTRE, RX, RY }

private fun grips(m: EditMask, p: Place): List<Pair<Grip, Offset>> = when (m.kind) {
    MaskKind.LINEAR -> listOf(Grip.A to p.at(m.ax, m.ay), Grip.B to p.at(m.bx, m.by),
        Grip.MID to p.at((m.ax + m.bx) / 2, (m.ay + m.by) / 2))
    MaskKind.RADIAL -> {
        val (cx, cy) = LocalEdits.toLongEdge(m.ax, m.ay, p.aspect)
        val a = Math.toRadians(m.angle)
        listOf(Grip.CENTRE to p.px(cx, cy), Grip.RX to p.px(cx + m.rx * cos(a), cy + m.rx * sin(a)),
            Grip.RY to p.px(cx - m.ry * sin(a), cy + m.ry * cos(a)))
    }
    MaskKind.BRUSH -> emptyList()
}

private fun dragged(start: EditMask, grip: Grip, from: Offset, to: Offset, p: Place): EditMask {
    fun c(x: Double) = x.coerceIn(-0.5, 1.5)
    val (u, v) = p.uv(to)
    val (u0, v0) = p.uv(from)
    val du = u - u0
    val dv = v - v0
    return when (grip) {
        Grip.A -> start.copy(ax = c(u), ay = c(v))
        Grip.B -> start.copy(bx = c(u), by = c(v))
        Grip.MID -> start.copy(ax = c(start.ax + du), ay = c(start.ay + dv), bx = c(start.bx + du), by = c(start.by + dv))
        Grip.CENTRE -> start.copy(ax = c(start.ax + du), ay = c(start.ay + dv))
        Grip.RX, Grip.RY -> {
            val (cx, cy) = LocalEdits.toLongEdge(start.ax, start.ay, p.aspect)
            val (fx, fy) = p.le(to)
            val dx = fx - cx
            val dy = fy - cy
            if (grip == Grip.RX) start.copy(rx = hypot(dx, dy).coerceIn(0.01, 3.0), angle = Math.toDegrees(atan2(dy, dx)))
            else {
                val a = Math.toRadians(start.angle)
                start.copy(ry = abs(-sin(a) * dx + cos(a) * dy).coerceIn(0.01, 3.0))
            }
        }
    }
}

private const val MASK_GRID = 32

private fun smoothStep01(e0: Double, e1: Double, x: Double): Double {
    val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/**
 * Appends [fresh] brush dabs onto [existing]. When erasing, covered positive stamps are pruned
 * (and leading orphan erasers dropped), with fallback compaction when at [cap], so the eraser
 * always works and reduces stamp count even on a full 4,000-stamp mask.
 */
internal fun applyBrushStamps(
    existing: List<BrushStamp>,
    fresh: List<BrushStamp>,
    aspect: Double,
    cap: Int = LocalEdits.MAX_STAMPS,
): List<BrushStamp> {
    if (fresh.isEmpty()) return existing
    val hasErase = fresh.any { it.erase }
    if (!hasErase) {
        return if (existing.size >= cap) existing else (existing + fresh).take(cap)
    }
    val combined = ArrayList<BrushStamp>(existing.size + fresh.size)
    combined.addAll(existing)
    combined.addAll(fresh)

    val n = combined.size
    val lx = DoubleArray(n)
    val ly = DoubleArray(n)
    val lr = DoubleArray(n)
    val residual = DoubleArray(n)
    for (i in 0 until n) {
        val s = combined[i]
        val (x, y) = LocalEdits.toLongEdge(s.x, s.y, aspect)
        lx[i] = x
        ly[i] = y
        lr[i] = s.radius.coerceIn(1e-4, 1.0)
        residual[i] = s.flow.coerceIn(0.0, 1.0)
    }

    // Any positive stamp whose entire disc is wiped below 2.5% by subsequent erasers can be removed.
    for (j in 0 until n) {
        val er = combined[j]
        if (!er.erase) continue
        val sr = lr[j]
        val soft = er.softness.coerceIn(0.001, 1.0)
        val sflow = residual[j]
        if (sflow <= 0.0) continue
        val sx = lx[j]
        val sy = ly[j]
        for (i in 0 until j) {
            if (combined[i].erase || residual[i] < 0.025) continue
            val dMax = hypot(lx[i] - sx, ly[i] - sy) + lr[i]
            if (dMax >= sr) continue
            val minF = sflow * (1.0 - smoothStep01(1.0 - soft, 1.0, dMax / sr))
            residual[i] *= (1.0 - minF)
        }
    }

    val kept = ArrayList<BrushStamp>(min(n, cap))
    var seenPositive = false
    for (i in 0 until n) {
        val s = combined[i]
        if (!s.erase) {
            if (residual[i] >= 0.025) {
                kept += s
                seenPositive = true
            }
        } else if (seenPositive && s.flow > 0.005) {
            // Leading erase stamps before the first surviving positive stamp act on 0 coverage and are no-ops.
            kept += s
        }
    }

    if (kept.size <= cap) return kept

    // Still above cap (e.g. tiny eraser strokes over 4,000 giant overlapping positive stamps):
    // attenuate overlapped positive stamps under the fresh erasers, then coalesce closest consecutive same-mode dabs.
    val freshStart = max(0, kept.size - fresh.size)
    for (j in freshStart until kept.size) {
        val er = kept[j]
        if (!er.erase) continue
        val (sx, sy) = LocalEdits.toLongEdge(er.x, er.y, aspect)
        val sr = er.radius.coerceIn(1e-4, 1.0)
        val soft = er.softness.coerceIn(0.001, 1.0)
        val sflow = er.flow.coerceIn(0.0, 1.0)
        for (i in 0 until j) {
            val p = kept[i]
            if (p.erase) continue
            val (px, py) = LocalEdits.toLongEdge(p.x, p.y, aspect)
            val pr = p.radius.coerceIn(1e-4, 1.0)
            val dist = hypot(px - sx, py - sy)
            if (dist >= pr + sr) continue
            val reach = max(sr, pr + sr)
            val w = sflow * (1.0 - smoothStep01((1.0 - soft) * 0.5, 1.0, dist / reach)) *
                min(1.0, (sr * sr) / max(pr * pr, 1e-6))
            val nextFlow = p.flow * (1.0 - w * 0.5)
            kept[i] = p.copy(flow = nextFlow)
        }
    }
    val compacted = ArrayList<BrushStamp>(kept.size)
    var hasPos = false
    for (s in kept) {
        if (!s.erase) {
            if (s.flow >= 0.025) { compacted += s; hasPos = true }
        } else if (hasPos && s.flow > 0.005) {
            compacted += s
        }
    }
    while (compacted.size > cap) {
        var bestIdx = -1
        var bestDist2 = Double.POSITIVE_INFINITY
        for (i in 0 until compacted.size - 1) {
            val a = compacted[i]
            val b = compacted[i + 1]
            if (a.erase != b.erase) continue
            val dx = a.x - b.x
            val dy = a.y - b.y
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist2) {
                bestDist2 = d2
                bestIdx = i
            }
        }
        if (bestIdx >= 0) {
            val a = compacted[bestIdx]
            val b = compacted[bestIdx + 1]
            val mergedFlow = (1.0 - (1.0 - a.flow) * (1.0 - b.flow)).coerceIn(0.01, 1.0)
            val wa = a.flow / max(a.flow + b.flow, 1e-6)
            val wb = 1.0 - wa
            compacted[bestIdx] = BrushStamp(
                x = a.x * wa + b.x * wb,
                y = a.y * wa + b.y * wb,
                radius = max(a.radius, b.radius),
                softness = a.softness * wa + b.softness * wb,
                flow = mergedFlow,
                erase = a.erase,
            )
            compacted.removeAt(bestIdx + 1)
        } else {
            compacted.removeAt(0)
        }
    }
    return compacted
}

/** The selected mask's coverage as a small red picture, scaled up under the handles. */
private fun coverImage(m: EditMask, aspect: Double): ImageBitmap {
    val long = if (m.kind == MaskKind.BRUSH) 96 else 160
    val bw = if (aspect >= 1) long else max(1, (long * aspect).roundToInt())
    val bh = if (aspect >= 1) max(1, (long / aspect).roundToInt()) else long
    val px = IntArray(bw * bh)
    val k = (m.amount / 100).coerceIn(0.0, 1.0)
    if (m.kind != MaskKind.BRUSH) {
        for (y in 0 until bh) for (x in 0 until bw) {
            val u = (x + 0.5) / bw
            val v = (y + 0.5) / bh
            val c = LocalEdits.coverage(m, u, v, aspect)
            val a = (c * k * 0.45 * 255).roundToInt().coerceIn(0, 255)
            px[y * bw + x] = (a shl 24) or 0xD92626
        }
        return Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    // Bin brush stamps into a 32x32 long-edge spatial grid (matching C++ layer2_local.hpp)
    // so each pixel only evaluates stamps overlapping its cell in paint order.
    val stamps = m.stamps
    val n = stamps.size
    val sx = DoubleArray(n)
    val sy = DoubleArray(n)
    val sr = DoubleArray(n)
    val sr2 = DoubleArray(n)
    val ssoft = DoubleArray(n)
    val sflow = DoubleArray(n)
    val serase = BooleanArray(n)
    val cx0 = IntArray(n)
    val cx1 = IntArray(n) { -1 }
    val cy0 = IntArray(n)
    val cy1 = IntArray(n) { -1 }
    val cells = MASK_GRID * MASK_GRID
    val counts = IntArray(cells)
    for (i in 0 until n) {
        val s = stamps[i]
        val (x, y) = LocalEdits.toLongEdge(s.x, s.y, aspect)
        val r = s.radius.coerceIn(1e-4, 1.0)
        sx[i] = x
        sy[i] = y
        sr[i] = r
        sr2[i] = r * r
        ssoft[i] = s.softness.coerceIn(0.001, 1.0)
        sflow[i] = s.flow.coerceIn(0.0, 1.0)
        serase[i] = s.erase
        if (x + r < 0.0 || x - r > 1.0 || y + r < 0.0 || y - r > 1.0) continue
        val x0 = floor((x - r) * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1)
        val x1 = floor((x + r) * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1)
        val y0 = floor((y - r) * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1)
        val y1 = floor((y + r) * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1)
        cx0[i] = x0; cx1[i] = x1; cy0[i] = y0; cy1[i] = y1
        for (cy in y0..y1) {
            val rowOff = cy * MASK_GRID
            for (cx in x0..x1) counts[rowOff + cx]++
        }
    }
    val offsets = IntArray(cells + 1)
    for (c in 0 until cells) offsets[c + 1] = offsets[c] + counts[c]
    val cursor = offsets.copyOf()
    val binned = IntArray(offsets[cells])
    for (i in 0 until n) {
        val x1 = cx1[i]
        if (x1 < 0) continue
        val x0 = cx0[i]
        for (cy in cy0[i]..cy1[i]) {
            val rowOff = cy * MASK_GRID
            for (cx in x0..x1) {
                val cell = rowOff + cx
                binned[cursor[cell]++] = i
            }
        }
    }

    for (y in 0 until bh) {
        val v = (y + 0.5) / bh
        for (x in 0 until bw) {
            val u = (x + 0.5) / bw
            val (lx, ly) = LocalEdits.toLongEdge(u, v, aspect)
            val cell = floor(ly * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1) * MASK_GRID +
                floor(lx * MASK_GRID).toInt().coerceIn(0, MASK_GRID - 1)
            var acc = 0.0
            for (idx in offsets[cell] until offsets[cell + 1]) {
                val i = binned[idx]
                val dx = lx - sx[i]
                val dy = ly - sy[i]
                val d2 = dx * dx + dy * dy
                if (d2 >= sr2[i]) continue
                val soft = ssoft[i]
                val t = ((sqrt(d2) / sr[i] - (1.0 - soft)) / soft).coerceIn(0.0, 1.0)
                val f = sflow[i] * (1.0 - t * t * (3.0 - 2.0 * t))
                acc = if (serase[i]) acc * (1.0 - f) else acc + f * (1.0 - acc)
            }
            val c = (if (m.inverted) 1.0 - acc else acc).coerceIn(0.0, 1.0)
            val a = (c * k * 0.45 * 255).roundToInt().coerceIn(0, 255)
            px[y * bw + x] = (a shl 24) or 0xD92626
        }
    }
    return Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/**
 * Over the print while the 蒙版 section is open: the selected mask's coverage
 * in red, its handles, and the brush. Placed inside the zoomed box, so it
 * moves and scales with the photo. It takes a gesture only when it starts on a
 * handle (or paints with one finger in brush mode); every other gesture goes
 * on to the photo (UI2.md 3.3). Drawn in Compose, never by Layer 2, so the red
 * can never reach an export.
 */
@Composable
internal fun MaskOverlay(ui: UiState, modifier: Modifier) {
    val vm = MaskUi.vm
    val image = ui.image
    val masks = ui.edit.look.masks
    val i = MaskUi.selected
    if (vm == null || image == null || !MaskUi.open || i !in masks.indices) return
    val mask = masks[i]
    val w = image.width
    val h = image.height
    val aspect = w.toDouble() / h
    val layout = remember(ui.edit.frame, w, h) { ui.edit.frame.layout(w, h) }
    val asked = MaskUi.peeking || MaskUi.dragging
    // Shown while asked for and 300 ms after, then faded out (fastEffects); never left on.
    var linger by remember { mutableStateOf(false) }
    LaunchedEffect(asked) {
        if (asked) linger = true else { kotlinx.coroutines.delay(300); linger = false }
    }
    val showCover = asked || linger
    val coverAlpha by androidx.compose.animation.core.animateFloatAsState(
        if (showCover) 1f else 0f, Motion.fastEffects(), label = "mask-cover")
    val cover by produceState<ImageBitmap?>(null, mask, aspect, showCover) {
        // Kept after release so the fade-out has something to fade; rebuilt only while shown.
        if (showCover) value = withContext(Dispatchers.Default) { coverImage(mask, aspect) }
    }
    val latest by rememberUpdatedState(mask)
    var cursor by remember { mutableStateOf<Offset?>(null) }
    val density = LocalDensity.current
    val grab = with(density) { 28.dp.toPx() }
    val dot = with(density) { 8.dp.toPx() }
    val line = with(density) { 1.5.dp.toPx() }

    fun place(sw: Float, sh: Float): Place {
        val k = min(sw / layout.width, sh / layout.height)
        val ox = (sw - layout.width * k) / 2
        val oy = (sh - layout.height * k) / 2
        return Place(ox + layout.x * k, oy + layout.y * k, w * k, h * k, aspect)
    }

    val gestures = Modifier.pointerInput(i, mask.kind, layout, w, h) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val p = place(size.width.toFloat(), size.height.toFloat())
            val start = latest
            if (start.kind == MaskKind.BRUSH) {
                var painting = false
                var last = p.le(down.position)
                try {
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.count { it.pressed } > 1) break   // two fingers: the photo's pinch
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        val fresh = ArrayList<BrushStamp>()
                        val r = MaskUi.brushSize / 100.0
                        fun dab(x: Double, y: Double) {
                            val (u, v) = LocalEdits.fromLongEdge(x, y, aspect)
                            fresh += BrushStamp(u, v, r, MaskUi.brushSoft / 100.0, MaskUi.brushFlow / 100.0, MaskUi.erase)
                        }
                        if (!painting) {
                            if ((ch.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                            painting = true
                            MaskUi.dragging = true
                            vm.setInteracting(true)
                            dab(last.first, last.second)
                        }
                        ev.changes.forEach { it.consume() }
                        cursor = ch.position
                        // Dabs a third of a radius apart along the path, so a fast stroke stays a stroke.
                        val (x, y) = p.le(ch.position)
                        val gap = max(r * 0.3, 1e-4)
                        val dist = hypot(x - last.first, y - last.second)
                        val n = floor(dist / gap).toInt()
                        for (k in 1..n) {
                            val f = k * gap / dist
                            val px = last.first + (x - last.first) * f
                            val py = last.second + (y - last.second) * f
                            dab(px, py)
                            if (k == n) last = px to py
                        }
                        if (fresh.isNotEmpty()) vm.setMask(i) { m ->
                            val updated = applyBrushStamps(m.stamps, fresh, aspect)
                            if (updated === m.stamps) m else m.copy(stamps = updated)
                        }
                    }
                } finally {
                    if (painting) { vm.setInteracting(false); MaskUi.dragging = false }
                    cursor = null
                }
                return@awaitEachGesture
            }
            val grip = grips(start, p).map { (g, o) -> g to (o - down.position).getDistance() }
                .filter { it.second <= grab }.minByOrNull { it.second }?.first ?: return@awaitEachGesture
            down.consume()
            MaskUi.dragging = true
            vm.setInteracting(true)
            try {
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    ev.changes.forEach { it.consume() }
                    if (!ch.pressed) break
                    val next = dragged(start, grip, down.position, ch.position, p)
                    vm.setMask(i) { next }
                }
            } finally {
                vm.setInteracting(false)
                MaskUi.dragging = false
            }
        }
    }

    Canvas(modifier.then(gestures)) {
        val p = place(size.width, size.height)
        val ca = coverAlpha
        if (ca > 0f) cover?.let {
            drawImage(it, dstOffset = IntOffset(p.left.roundToInt(), p.top.roundToInt()),
                dstSize = IntSize(p.width.roundToInt().coerceAtLeast(1), p.height.roundToInt().coerceAtLeast(1)),
                alpha = ca, filterQuality = FilterQuality.Low)
        }
        when (mask.kind) {
            MaskKind.LINEAR -> clipRect(p.left, p.top, p.left + p.width, p.top + p.height) {
                val a = p.at(mask.ax, mask.ay)
                val b = p.at(mask.bx, mask.by)
                val d = b - a
                val len = d.getDistance().coerceAtLeast(1f)
                val n = Offset(-d.y / len, d.x / len) * (p.long * 2)
                guide(a - n, a + n, line, dashed = true)
                guide((a + b) / 2f - n, (a + b) / 2f + n, line, dashed = true)
                guide(b - n, b + n, line, dashed = false)
            }
            MaskKind.RADIAL -> {
                val (cx, cy) = LocalEdits.toLongEdge(mask.ax, mask.ay, aspect)
                val a = Math.toRadians(mask.angle)
                fun ellipse(k: Double) = Path().apply {
                    for (s in 0..64) {
                        val th = s / 64.0 * 2 * Math.PI
                        val ex = k * mask.rx * cos(th)
                        val ey = k * mask.ry * sin(th)
                        val o = p.px(cx + ex * cos(a) - ey * sin(a), cy + ex * sin(a) + ey * cos(a))
                        if (s == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y)
                    }
                }
                outline(ellipse(1.0), line, dashed = false)
                val inner = 1 - (mask.feather / 100).coerceIn(0.0, 1.0)
                if (inner > 0.02) outline(ellipse(inner), line, dashed = true)
            }
            MaskKind.BRUSH -> cursor?.let {
                val r = MaskUi.brushSize / 100f * p.long
                drawCircle(Color.Black.copy(alpha = 0.5f), r, it, style = Stroke(line * 2))
                drawCircle(Color.White, r, it, style = Stroke(line))
            }
        }
        for ((_, o) in grips(mask, p)) {
            drawCircle(Color.Black.copy(alpha = 0.45f), dot + line * 1.5f, o)
            drawCircle(Color.White, dot, o, style = Stroke(line * 1.5f))
            drawCircle(Color.White, dot * 0.4f, o)
        }
    }
}

private fun DrawScope.guide(from: Offset, to: Offset, width: Float, dashed: Boolean) {
    val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(width * 6, width * 4)) else null
    drawLine(Color.Black.copy(alpha = 0.45f), from, to, width * 2.5f, pathEffect = effect)
    drawLine(Color.White, from, to, width, pathEffect = effect)
}

private fun DrawScope.outline(path: Path, width: Float, dashed: Boolean) {
    val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(width * 6, width * 4)) else null
    drawPath(path, Color.Black.copy(alpha = 0.45f), style = Stroke(width * 2.5f, pathEffect = effect))
    drawPath(path, Color.White, style = Stroke(width, pathEffect = effect))
}
