package com.dearded.spektralab

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.dearded.spektralab.advisor.director.DarkroomRecipeV4Parser
import com.dearded.spektralab.advisor.director.DirectorStrip
import com.dearded.spektralab.advisor.director.MultimodalDirectorClient
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.OpticalAnalysis
import com.dearded.spektralab.advisor.director.ReferenceColorMatcher
import com.dearded.spektralab.advisor.director.ReferenceMatchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Spektra AI Director ("端云双擎 · 多模态 AI 光谱暗房大脑"):
 * 1. Instant `<25 ms` on-device Zone System + illuminant + semantic spatial anchor telemetry & 1-Tap Auto Printer Lights.
 * 2. 3-Strip Darkroom Contact Sheet (offline physical baseline + optional cloud VLM multimodal refinement + `0%..150%` strength dial).
 * 3. Multimodal Reference Photo Film Deconstruction (3D Oklab Sliced Optimal Transport -> physical film/paper + `.spklook` export).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpektraDirectorSheet(
    ui: UiState,
    vm: EditorViewModel,
    preview: suspend (Edit) -> Bitmap?,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val runtimeState by vm.assistantRuntime.state.collectAsState()
    val cloudConfigured = runtimeState.requestSelection != null

    val baseEdit = remember(ui.previewSource) { ui.edit }
    var mode by rememberSaveable { mutableIntStateOf(0) } // 0 = 三联试条 & 校色, 1 = 参考图拆解
    var analysis by remember(ui.previewSource) { mutableStateOf<OpticalAnalysis?>(null) }
    var strips by remember(ui.previewSource) { mutableStateOf<List<DirectorStrip>>(emptyList()) }
    var selectedStripIdx by rememberSaveable { mutableIntStateOf(0) }
    var strengthPct by rememberSaveable { mutableIntStateOf(100) }
    var overallCritique by rememberSaveable { mutableStateOf("") }
    var cloudBrief by rememberSaveable { mutableStateOf("") }
    var sendVision by rememberSaveable { mutableStateOf(false) }
    var cloudBusy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    // Reference photo match state
    var refThumb by remember { mutableStateOf<Bitmap?>(null) }
    var refMatch by remember { mutableStateOf<ReferenceMatchResult?>(null) }
    var refStrengthPct by rememberSaveable { mutableIntStateOf(100) }
    var refBusy by remember { mutableStateOf(false) }

    // Run <25ms on-device optical analysis as soon as sheet opens
    val sourceBitmap = ui.before ?: ui.image
    LaunchedEffect(sourceBitmap, ui.previewSource) {
        val bmp = sourceBitmap ?: return@LaunchedEffect
        if (bmp.isRecycled) return@LaunchedEffect
        val computed = withContext(Dispatchers.Default) {
            val an = OnDeviceOpticalAnalyzer.analyzeBitmap(bmp)
            val three = OnDeviceOpticalAnalyzer.buildOfflineThreeStrips(an, baseEdit, ui.catalog)
            an to three
        }
        analysis = computed.first
        if (strips.isEmpty()) {
            strips = computed.second
            overallCritique = String.format(
                Locale.ROOT,
                tr("端侧测光：动态范围 %.1f 档 · 中灰 %.0f%% · 识别锚点 %d 处"),
                computed.first.dynamicRangeStops,
                computed.first.medianLuma * 100.0,
                computed.first.anchors.size,
            )
        }
    }

    val pickReferenceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val currentBmp = ui.before ?: ui.image ?: return@rememberLauncherForActivityResult
        refBusy = true
        statusMsg = null
        scope.launch {
            try {
                val (decodedRef, matched) = withContext(Dispatchers.IO) {
                    val src = ImageDecoder.createSource(context.contentResolver, uri)
                    val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val s = minOf(1.0, 512.0 / maxOf(info.size.width, info.size.height))
                        if (s < 1.0) {
                            decoder.setTargetSize(
                                (info.size.width * s).roundToInt().coerceAtLeast(16),
                                (info.size.height * s).roundToInt().coerceAtLeast(16),
                            )
                        }
                    }
                    val res = ReferenceColorMatcher.matchBitmaps(bmp, currentBmp, baseEdit, ui.catalog)
                    bmp to res
                }
                refThumb?.recycle()
                refThumb = decodedRef
                refMatch = matched
                refStrengthPct = 100
                vm.previewOverride(matched.edit)
                Feedback.play(view, Cue.Pick)
            } catch (e: Exception) {
                statusMsg = tr("参考图解析失败：{0}", e.message ?: "unknown")
            } finally {
                refBusy = false
            }
        }
    }

    fun dismissClean() {
        vm.previewOverride(null)
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = ::dismissClean,
        containerColor = Palette.PanelHigh,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 600.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("AI 光谱暗房导演"), style = MaterialTheme.typography.titleMedium, color = Palette.OnSurface)
                    if (overallCritique.isNotEmpty()) {
                        Text(overallCritique, style = MaterialTheme.typography.bodySmall, color = Palette.OnSurfaceSoft)
                    }
                }
                QuietButton(tr("模型设置")) {
                    vm.previewOverride(null)
                    onDismiss()
                    onOpenSettings()
                }
            }

            Segmented(
                options = listOf(tr("三联暗房试条"), tr("参考图拆解仿色")),
                selected = mode,
                enabled = !cloudBusy && !refBusy,
            ) { next ->
                mode = next
                vm.previewOverride(null)
            }

            if (mode == 0) {
                // 1-Tap Offline Auto Printer Lights
                val an = analysis
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TonalButton(
                        tr("一键离线自动校色冲印"),
                        enabled = an != null && !cloudBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        val currentAn = analysis ?: return@TonalButton
                        val balanced = OnDeviceOpticalAnalyzer.computeAutoPrinterLights(currentAn, baseEdit, ui.catalog)
                        vm.previewOverride(null)
                        vm.update(balanced)
                        Feedback.play(view, Cue.Saved)
                        vm.showMessage(tr("已完成离线校色与锚点遮挡冲印，可撤销"))
                        onDismiss()
                    }
                }

                // 3-Strip Darkroom Contact Sheet
                if (strips.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        strips.forEachIndexed { idx, strip ->
                            val selected = idx == selectedStripIdx
                            val thumb by produceState<Bitmap?>(null, strip.edit, ui.previewSource) {
                                value = preview(strip.edit)
                            }
                            Column(
                                Modifier.weight(1f)
                                    .clip(Corners.m)
                                    .background(if (selected) Palette.PanelHighest else Palette.Panel)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) Palette.Accent else Palette.OutlineSoft,
                                        shape = Corners.m,
                                    )
                                    .clickable {
                                        selectedStripIdx = idx
                                        val previewEdit = DarkroomRecipeV4Parser.interpolateEdit(
                                            baseEdit, strip.edit, strengthPct, ui.catalog
                                        )
                                        vm.previewOverride(previewEdit)
                                        Feedback.play(view, Cue.Pick)
                                    }
                                    .padding(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(1.15f).clip(Corners.s).background(Color(0xFF141413)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val bmp = thumb
                                    if (bmp != null && !bmp.isRecycled) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = strip.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Text(strip.title, style = MaterialTheme.typography.labelSmall, color = Palette.OnSurfaceSoft)
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(strip.title, style = MaterialTheme.typography.labelMedium, color = Palette.OnSurface, maxLines = 1)
                                Text(
                                    strip.subtitle.removePrefix("Kodak ").removePrefix("Fujifilm ").removePrefix("Ilford "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Palette.OnSurfaceSoft,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    val activeStrip = strips.getOrNull(selectedStripIdx) ?: strips.first()
                    Text(
                        activeStrip.critique,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.OnSurface,
                        modifier = Modifier.fillMaxWidth().clip(Corners.s).background(Palette.Panel).padding(10.dp),
                    )

                    LabeledSlider(
                        tr("试条冲印浓度"),
                        strengthPct.toDouble(),
                        0.0,
                        150.0,
                        100.0,
                        !cloudBusy,
                        "%.0f%%",
                    ) { v ->
                        strengthPct = v.roundToInt().coerceIn(0, 150)
                        val interpolated = DarkroomRecipeV4Parser.interpolateEdit(
                            baseEdit, activeStrip.edit, strengthPct, ui.catalog
                        )
                        vm.previewOverride(interpolated)
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QuietButton(tr("还原对比"), enabled = !cloudBusy) {
                            vm.previewOverride(null)
                        }
                        Spacer(Modifier.weight(1f))
                        PrimaryButton(tr("应用此试条"), enabled = !cloudBusy) {
                            val finalEdit = DarkroomRecipeV4Parser.interpolateEdit(
                                baseEdit, activeStrip.edit, strengthPct, ui.catalog
                            )
                            vm.previewOverride(null)
                            vm.update(finalEdit)
                            Feedback.play(view, Cue.Saved)
                            vm.showMessage(tr("已应用「{0}」暗房试条，可撤销", activeStrip.title))
                            onDismiss()
                        }
                    }
                }

                // Cloud Multimodal VLM Refinement
                GroupLabel(tr("云端多模态精调（可选）"))
                if (!cloudConfigured) {
                    Hint(tr("当前使用端侧物理光学引擎离线生成试条；配置云端多模态模型后可结合创作意图深度定制。"))
                } else {
                    OutlinedTextField(
                        value = cloudBrief,
                        onValueChange = { cloudBrief = it.take(240) },
                        singleLine = true,
                        enabled = !cloudBusy,
                        colors = windowFieldColors(),
                        modifier = Modifier.fillMaxWidth().windowField(),
                        label = { Text(tr("导演意图（如：王家卫霓虹雨夜、富士空气感人像）")) },
                    )
                    SettingRow(
                        tr("发送 768px 脱敏预览图给多模态模型"),
                        sendVision,
                        !cloudBusy,
                        note = tr("内存中重采样并剥离全部 EXIF 与位置信息；关闭时仅发送测光与空间锚点参数。"),
                    ) { sendVision = it }
                    TonalButton(
                        if (cloudBusy) tr("正在请求多模态暗房导演…") else tr("生成云端定制三联试条"),
                        enabled = !cloudBusy && analysis != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val curAn = analysis ?: return@TonalButton
                        cloudBusy = true
                        statusMsg = null
                        scope.launch {
                            try {
                                val client = MultimodalDirectorClient(context)
                                val recipe = client.generateThreeStrips(
                                    analysis = curAn,
                                    baseEdit = baseEdit,
                                    catalog = ui.catalog,
                                    userBrief = cloudBrief,
                                    previewBitmap = ui.image ?: ui.before,
                                    allowSendImage = sendVision,
                                )
                                strips = recipe.strips
                                selectedStripIdx = 0
                                strengthPct = 100
                                if (recipe.overallCritique.isNotBlank()) {
                                    overallCritique = recipe.overallCritique
                                }
                                vm.previewOverride(recipe.strips.first().edit)
                                Feedback.play(view, Cue.Segment)
                            } catch (e: Exception) {
                                statusMsg = tr("云端生成失败：{0}", e.message ?: "error")
                            } finally {
                                cloudBusy = false
                            }
                        }
                    }
                }
            } else {
                // Mode 1: Reference Photo Film Deconstruction (3D Sliced Optimal Transport)
                Hint(tr("选择任意参考照片，端侧 3D 最优传输引擎将逆向拆解其胶片型号、印相滤色头、曲线与冷暖分离。"))
                TonalButton(
                    if (refBusy) tr("正在逆向拆解参考图色彩…") else tr("从相册选择参考照片"),
                    enabled = !refBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    pickReferenceLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }

                val matched = refMatch
                if (matched != null) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(Corners.m)
                            .background(Palette.Panel)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        refThumb?.takeIf { !it.isRecycled }?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = tr("参考照片"),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)),
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(tr("匹配物理配方"), style = MaterialTheme.typography.labelSmall, color = Palette.Accent)
                            Text(matched.summary, style = MaterialTheme.typography.bodyMedium, color = Palette.OnSurface)
                        }
                    }

                    LabeledSlider(
                        tr("仿色强度"),
                        refStrengthPct.toDouble(),
                        0.0,
                        150.0,
                        100.0,
                        !refBusy,
                        "%.0f%%",
                    ) { v ->
                        refStrengthPct = v.roundToInt().coerceIn(0, 150)
                        val interpolated = DarkroomRecipeV4Parser.interpolateEdit(
                            baseEdit, matched.edit, refStrengthPct, ui.catalog
                        )
                        vm.previewOverride(interpolated)
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TonalButton(tr("存为 .spklook"), enabled = !refBusy) {
                            scope.launch {
                                val applied = DarkroomRecipeV4Parser.interpolateEdit(
                                    baseEdit, matched.edit, refStrengthPct, ui.catalog
                                )
                                vm.previewOverride(null)
                                vm.update(applied)
                                val file = vm.exportLook(tr("AI仿色_{0}", matched.matchedFilmId))
                                if (file != null) {
                                    val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/octet-stream"
                                        putExtra(Intent.EXTRA_STREAM, shareUri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(send, tr("导出 .spklook 风格")))
                                }
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        PrimaryButton(tr("应用仿色配方"), enabled = !refBusy) {
                            val finalEdit = DarkroomRecipeV4Parser.interpolateEdit(
                                baseEdit, matched.edit, refStrengthPct, ui.catalog
                            )
                            vm.previewOverride(null)
                            vm.update(finalEdit)
                            Feedback.play(view, Cue.Saved)
                            vm.showMessage(tr("已应用参考图胶片配方（{0}），可撤销", matched.summary))
                            onDismiss()
                        }
                    }
                }
            }

            statusMsg?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = Palette.Warning)
            }
        }
    }
}
