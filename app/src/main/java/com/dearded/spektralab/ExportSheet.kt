package com.dearded.spektralab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** What 保存 was asked for. */
internal sealed interface SaveChoice {
    data class File(val format: ExportFormat, val size: ExportSize, val space: TiffColorSpace = TiffColorSpace.SRGB) : SaveChoice
    /** The largest the phone can render (ProcessingQueue's extreme job). */
    data object Highest : SaveChoice
}

/**
 * 保存 (ui-polish): the format first, as three cards, then its one option, then one button.
 * Replaces a menu of eight lines with brackets in them. The JPEG colour proofs stay, as two quiet
 * buttons at the foot: they show, they do not save.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExportSheet(
    heif: Boolean,
    proofEnabled: Boolean,
    sourceWidth: Int = 0,
    sourceHeight: Int = 0,
    wideGamut: Boolean = true,
    ultraHdrSupported: Boolean = UltraHdrWriter.isSupported(),
    ultraHdrMode: UltraHdrMode = UltraHdrMode.AUTO_SLIDE,
    onUltraHdrMode: (UltraHdrMode) -> Unit = {},
    onShareRecipeCard: (() -> Unit)? = null,
    onProof: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (SaveChoice) -> Unit,
) {
    val view = LocalView.current
    val formats = buildList {
        add(Triple(ExportFormat.JPEG, "JPEG", tr("通用")))
        if (heif) add(Triple(ExportFormat.HEIF, "HEIF", tr("体积更小")))
        add(Triple(ExportFormat.TIFF, "TIFF", tr("16 位，后期用")))
    }
    var fmt by rememberSaveable { mutableIntStateOf(0) }
    var jpegSize by rememberSaveable { mutableIntStateOf(0) }
    var space by rememberSaveable { mutableIntStateOf(0) }
    // Short names on the segments; the file gets the full profile (TiffColorSpace).
    val spaces = listOf(TiffColorSpace.SRGB, TiffColorSpace.DISPLAY_P3, TiffColorSpace.PROPHOTO, TiffColorSpace.ADOBE_RGB)
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Palette.Panel) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 12.dp)) {
            Text(tr("保存到相册"), style = MaterialTheme.typography.titleMedium, color = Palette.OnSurface,
                modifier = Modifier.padding(bottom = 14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                formats.forEachIndexed { i, (_, name, note) ->
                    val on = fmt.coerceIn(formats.indices) == i
                    Column(
                        Modifier.weight(1f).heightIn(min = 72.dp).clip(Corners.l)
                            .background(if (on) Palette.Accent else Palette.PanelHigh)
                            .selectable(on, role = Role.RadioButton) { if (!on) { fmt = i; Feedback.play(view, Cue.DetentMajor) } }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(name, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (on) Palette.OnAccent else Palette.OnSurface)
                        Spacer(Modifier.height(8.dp))
                        Text(note, style = MaterialTheme.typography.labelSmall,
                            color = (if (on) Palette.OnAccent else Palette.OnSurface).copy(alpha = 0.7f))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            val format = formats[fmt.coerceIn(formats.indices)].first
            when (format) {
                ExportFormat.TIFF -> Segmented(listOf("sRGB", "P3", "ProPhoto", "Adobe RGB"), space, true) { space = it; Feedback.play(view, Cue.Detent) }
                ExportFormat.HEIF -> {}
                else -> {
                    Segmented(listOf(tr("原尺寸"), tr("适合分享"), tr("最高画质")), jpegSize, true) { jpegSize = it; Feedback.play(view, Cue.Detent) }
                    if (ultraHdrSupported) {
                        Spacer(Modifier.height(10.dp))
                        val hdrLabels = listOf(tr("反转片透光"), tr("全部透光"), tr("标准 SDR"))
                        val hdrModes = listOf(UltraHdrMode.AUTO_SLIDE, UltraHdrMode.ON, UltraHdrMode.OFF)
                        Segmented(hdrLabels, hdrModes.indexOf(ultraHdrMode).coerceAtLeast(0), true) { idx ->
                            onUltraHdrMode(hdrModes[idx])
                            Feedback.play(view, Cue.Detent)
                        }
                    }
                }
            }
            val specLine = buildList {
                if (sourceWidth > 0 && sourceHeight > 0) {
                    val longEdge = maxOf(sourceWidth, sourceHeight)
                    if (format == ExportFormat.JPEG && jpegSize == 1 && longEdge > 2048) {
                        val s = 2048.0 / longEdge
                        val w = (sourceWidth * s).toInt().coerceAtLeast(1)
                        val h = (sourceHeight * s).toInt().coerceAtLeast(1)
                        add("$w × $h px")
                    } else if (format == ExportFormat.JPEG && jpegSize == 2) {
                        add(tr("最高 50 MP 分块原图"))
                    } else {
                        add("$sourceWidth × $sourceHeight px")
                    }
                }
                when (format) {
                    ExportFormat.TIFF -> add(listOf("sRGB", "Display P3", "ProPhoto RGB", "Adobe RGB")[space])
                    ExportFormat.HEIF -> add(if (wideGamut) "Display P3" else "sRGB")
                    else -> {
                        add(if (wideGamut) "Display P3" else "sRGB")
                        if (ultraHdrSupported && ultraHdrMode != UltraHdrMode.OFF) {
                            add(if (ultraHdrMode == UltraHdrMode.ON) "Ultra HDR" else tr("反转片 Ultra HDR"))
                        }
                    }
                }
            }.joinToString(" · ")
            if (specLine.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(specLine, style = Readout, color = Palette.OnSurfaceSoft)
            }
            Spacer(Modifier.height(16.dp))
            PrimaryButton(
                text = tr("保存到相册"),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                onSave(when (format) {
                    ExportFormat.TIFF -> SaveChoice.File(ExportFormat.TIFF, ExportSize.FULL, spaces[space])
                    ExportFormat.HEIF -> SaveChoice.File(ExportFormat.HEIF, ExportSize.FULL)
                    else -> when (jpegSize) {
                        1 -> SaveChoice.File(ExportFormat.JPEG, ExportSize.SHARE)
                        2 -> SaveChoice.Highest
                        else -> SaveChoice.File(ExportFormat.JPEG, ExportSize.FULL)
                    }
                })
            }
            if (onShareRecipeCard != null) {
                Spacer(Modifier.height(8.dp))
                TonalButton(
                    text = tr("生成胶片配方二维码分享卡"),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onShareRecipeCard,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (target in listOf("sRGB", "Display P3")) {
                    QuietButton(
                        text = tr("颜色预览 · {0}", target),
                        enabled = proofEnabled,
                        modifier = Modifier.weight(1f),
                        onClick = { onProof(target) },
                    )
                }
            }
        }
    }
}
