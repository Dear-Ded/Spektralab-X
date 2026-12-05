package com.dearded.spektralab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/*
 * The light table's light box (preview/ui-feel.html, scene 观片台): an object on a dark desk, not a
 * lit screen. An aluminium bezel; a panel lit from its edges like a real LED light box (5000 K,
 * brightest in the middle, falling off toward the frame; Kaiser Slimlite Plano: ~700 cd/m², CRI 95),
 * faint rows of LEDs behind its diffuser; the strip lies in a polyester sleeve on it. A touch switch
 * in its corner turns it on and off ([LIGHT_BOX], default on); off is the table's old black ground.
 *
 * The photos are never tinted: the light is only round them, through the perforations and the edge
 * print of the positive's black rebate.
 */

/** Settings key: the light box is lit (default true). */
internal const val LIGHT_BOX = "light_box"
/** Settings key: view strip on the light box as original negative (true) vs colour positive (false, default). */
internal const val LIGHT_BOX_NEGATIVE = "light_box_negative"

/** The panel's light, middle to edge. Brighter than any white in the film, as a light box is. */
internal val PanelLight = Color(0xFFF6F2EA)
private val PanelMid = Color(0xFFECE7DD)
private val PanelEdge = Color(0xFFCFC9BD)
/** The positive's rebate on the light box: dense black, the light only through its holes and print. */
internal val RebateBlack = Color(0xFF050505)
/** The edge print with the light through it. */
internal val EdgeLit = Color(0xFFF3ECDD)

/** Translucent C-41 orange-mask acetate film base when backlit vs unlit on the desk. */
internal val NegativeRebateLit = Color(0xFFC87941)
internal val NegativeRebateDark = Color(0xFF2B180C)
/** Pre-exposed latent edge markings developed into dark dye against the backlit orange base. */
internal val NegativeEdgeInkLit = Color(0xFF2B1508)
/** Translucent silver-halide triacetate base for B&W negatives on the lit box vs unlit desk. */
internal val SilverNegativeRebateLit = Color(0xFFBDC2C8)
internal val SilverNegativeRebateDark = Color(0xFF202226)
internal val SilverNegativeEdgeInkLit = Color(0xFF1A1C1E)

/**
 * 4x5 ColorMatrix (0..255 translation units) mapping positive RGB to C-41 colour negative
 * under its integral orange coupler mask: `out = (1 - in) * Mask + Base`.
 */
internal fun c41NegativeMatrixValues(): FloatArray = floatArrayOf(
    -0.92f, 0f, 0f, 0f, 244.8f,
    0f, -0.58f, 0f, 0f, 153.0f,
    0f, 0f, -0.34f, 0f, 89.25f,
    0f, 0f, 0f, 1f, 0f,
)

/** 4x5 ColorMatrix mapping positive RGB to silver-gelatin B&W negative on triacetate base. */
internal fun bwNegativeMatrixValues(): FloatArray {
    val kr = -0.2126f * 0.90f
    val kg = -0.7152f * 0.90f
    val kb = -0.0722f * 0.90f
    val off = 0.94f * 255f
    return floatArrayOf(
        kr, kg, kb, 0f, off,
        kr, kg, kb, 0f, off,
        kr, kg, kb, 0f, off,
        0f, 0f, 0f, 1f, 0f,
    )
}

/** Pure pixel evaluation of a 4x5 Android/Compose ColorMatrix on 0..255 RGB triples (for JVM tests). */
internal fun applyColorMatrix255(m: FloatArray, r: Int, g: Int, b: Int): Triple<Int, Int, Int> {
    fun ch(row: Int): Int {
        val o = row * 5
        val v = m[o] * r + m[o + 1] * g + m[o + 2] * b + m[o + 4]
        return kotlin.math.round(v).toInt().coerceIn(0, 255)
    }
    return Triple(ch(0), ch(1), ch(2))
}

@Composable
internal fun rememberLightBox(): Pair<Boolean, () -> Unit> {
    val prefs = LocalContext.current.getSharedPreferences("settings", 0)
    var on by remember { mutableStateOf(prefs.getBoolean(LIGHT_BOX, true)) }
    return on to { on = !on; prefs.edit().putBoolean(LIGHT_BOX, on).apply() }
}

@Composable
internal fun rememberLightBoxFilmMode(): Pair<Boolean, () -> Unit> {
    val prefs = LocalContext.current.getSharedPreferences("settings", 0)
    var neg by remember { mutableStateOf(prefs.getBoolean(LIGHT_BOX_NEGATIVE, false)) }
    return neg to { neg = !neg; prefs.edit().putBoolean(LIGHT_BOX_NEGATIVE, neg).apply() }
}

@Composable
internal fun LightBox(
    on: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    negativeFilm: Boolean? = null,
    onToggleFilmMode: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = androidx.compose.ui.platform.LocalView.current
    val bezel = RoundedCornerShape(16.dp)
    val panel = RoundedCornerShape(9.dp)
    Box(
        modifier
            .shadow(18.dp, bezel, ambientColor = Color.Black, spotColor = Color.Black)
            .clip(bezel)
            .background(Brush.linearGradient(listOf(Color(0xFF4B4945), Color(0xFF2A2926), Color(0xFF1D1C1A), Color(0xFF34322E))))
            .drawWithContent {
                drawContent()
                // the bezel's lit top edge and shaded bottom edge
                drawLine(Color.White.copy(alpha = 0.18f), Offset(16.dp.toPx(), 0.5f), Offset(size.width - 16.dp.toPx(), 0.5f), 1f)
                drawLine(Color.Black.copy(alpha = 0.6f), Offset(16.dp.toPx(), size.height - 0.5f), Offset(size.width - 16.dp.toPx(), size.height - 0.5f), 1f)
            }
            .padding(9.dp),
    ) {
        Box(
            Modifier.fillMaxSize().clip(panel)
                .drawWithContent {
                    if (on) {
                        drawRect(Brush.radialGradient(0f to PanelLight, 0.6f to PanelMid, 1f to PanelEdge,
                            center = center, radius = maxOf(size.width, size.height) * 0.62f))
                        // the diffuser: faint rows of LEDs behind it
                        val step = 22.dp.toPx()
                        var x = step; while (x < size.width) { drawRect(Color.Black.copy(alpha = 0.012f), Offset(x, 0f), Size(1f, size.height)); x += step }
                        var y = step; while (y < size.height) { drawRect(Color.White.copy(alpha = 0.02f), Offset(0f, y), Size(size.width, 1f)); y += step }
                    } else drawRect(Color(0xFF0B0B0A))
                    drawContent()
                    // the panel sits a little below the bezel
                    drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.45f), 1f to Color.Transparent, endY = 4.dp.toPx()),
                        size = Size(size.width, 4.dp.toPx()))
                },
            contentAlignment = Alignment.Center,
        ) { content() }
        // Film stock view toggle on bottom-left of bezel: 原胶片 (negative) <-> 彩色胶片 (positive)
        if (negativeFilm != null && onToggleFilmMode != null) {
            Box(
                Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 6.dp)
                    .height(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .clickable(role = Role.Switch) {
                        Feedback.play(view, Cue.Tab)
                        onToggleFilmMode()
                    }
                    .semantics {
                        contentDescription = if (negativeFilm) tr("切换为彩色胶片") else tr("切换为原胶片")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier.height(34.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(
                            if (on) Color(0xFF1F1E1B).copy(alpha = 0.78f)
                            else Color(0xFF262421).copy(alpha = 0.90f)
                        )
                        .border(
                            1.dp,
                            if (negativeFilm) Color(0xFFD98748).copy(alpha = 0.75f)
                            else Color.White.copy(alpha = 0.22f),
                            RoundedCornerShape(17.dp),
                        )
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(
                        Modifier.size(7.dp).background(
                            if (negativeFilm) Color(0xFFE08846) else Color(0xFF6ED49E),
                            CircleShape,
                        )
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (negativeFilm) tr("原胶片") else tr("彩色胶片"),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFF3EFE6),
                    )
                }
            }
        }
        // the touch switch, in the bezel's corner (48 dp target around 40 dp button)
        Box(
            Modifier.align(Alignment.BottomEnd).padding(6.dp).size(48.dp).clip(CircleShape)
                .clickable(role = Role.Switch) { Feedback.play(view, if (on) Cue.ToggleOff else Cue.ToggleOn); onToggle() }
                .semantics { contentDescription = if (on) tr("关灯箱") else tr("开灯箱") },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape)
                    .background(Brush.radialGradient(listOf(Color.White.copy(alpha = if (on) 0.5f else 0.14f), Color.White.copy(alpha = 0.06f)))),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(20.dp)) {
                    val ink = if (on) Color(0xFF3A3935) else Color(0xFFB9B4AA)
                    val r = size.minDimension
                    drawCircle(ink, r * 0.17f, style = Stroke(1.8.dp.toPx()))
                    for (k in 0 until 8) {
                        val a = k * Math.PI / 4
                        drawLine(ink, center + Offset((cos(a) * r * 0.32f).toFloat(), (sin(a) * r * 0.32f).toFloat()),
                            center + Offset((cos(a) * r * 0.44f).toFloat(), (sin(a) * r * 0.44f).toFloat()), 1.8.dp.toPx())
                    }
                }
            }
        }
    }
}

/** A polyester sleeve over the strip on the box: its sheen and its pressed edges. Draw over the strip. */
internal fun Modifier.sleeve(on: Boolean): Modifier = if (!on) this else drawWithContent {
    drawContent()
    drawRect(Brush.linearGradient(0f to Color.Transparent, 0.18f to Color.White.copy(alpha = 0.10f), 0.3f to Color.Transparent,
        0.64f to Color.Transparent, 0.76f to Color.White.copy(alpha = 0.07f), 0.86f to Color.Transparent,
        start = Offset(0f, 0f), end = Offset(size.width * 0.3f, size.height)))
    drawLine(Color.White.copy(alpha = 0.35f), Offset(0f, 0.5f), Offset(size.width, 0.5f), 1f)
    drawLine(Color.White.copy(alpha = 0.35f), Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1f)
}

/**
 * A frame on the strip held a little curved in front of the light: [d] its distance from the
 * centre in frame widths. On a drum of radius R it narrows by cos φ, shrinks with depth and moves
 * in; the centre frame is untouched. No 3D rotation: the same in every renderer.
 */
internal fun Modifier.drum(d: () -> Float?): Modifier = graphicsLayer {
    val dd = d() ?: return@graphicsLayer
    val r = 3.2f
    val phi = (dd / r).coerceIn(-1.3f, 1.3f)
    val s = 6f / (6f + r * (1f - cos(phi)))
    scaleX = cos(phi) * s
    scaleY = s
    translationX = (r * sin(phi) - dd) * size.width
}.drawWithContent {
    drawContent()
    val dd = d() ?: return@drawWithContent
    val dim = min(0.45f, abs(dd) * 0.14f)
    if (dim > 0.005f) drawRect(Color.Black.copy(alpha = dim))
}
