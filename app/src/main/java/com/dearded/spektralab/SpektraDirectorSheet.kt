package com.dearded.spektralab

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.dearded.spektralab.advisor.director.DarkroomRecipeV4Parser
import com.dearded.spektralab.advisor.director.DirectorStrip
import com.dearded.spektralab.advisor.director.EditDiffSummary
import com.dearded.spektralab.advisor.director.MultimodalDirectorClient
import com.dearded.spektralab.advisor.director.OfflinePromptInterpreter
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.OpticalAnalysis
import com.dearded.spektralab.advisor.director.ReferenceColorMatcher
import com.dearded.spektralab.advisor.director.ReferenceMatchResult
import com.dearded.spektralab.advisor.director.SmartFixEngine
import com.dearded.spektralab.advisor.director.SmartFixKind
import com.dearded.spektralab.advisor.preferences.AestheticTwin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Inline, non-occluding Darkroom Assistant panel embedded directly inside the editor's
 * bottom control drawer so the user always sees the full photo while testing strips,
 * toggling context-aware local fixes, matching reference photos, or refining with
 * multi-turn natural-language instructions (offline + optional cloud VLM).
 */
@Composable
internal fun DarkroomWorkbenchPanel(
    ui: UiState,
    vm: EditorViewModel,
    enabled: Boolean,
    preview: suspend (Edit) -> Bitmap?,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val runtimeState by vm.assistantRuntime.state.collectAsState()
    val selection = runtimeState.requestSelection
    val cloudConfigured = selection != null

    var baseEdit by remember(ui.previewSource) { mutableStateOf(ui.edit) }
    var mode by rememberSaveable { mutableIntStateOf(0) } // 0 = 智能试冲, 1 = 参考图仿色, 2 = 文字微调
    var analysis by remember(ui.previewSource) { mutableStateOf<OpticalAnalysis?>(null) }
    var strips by remember(ui.previewSource) { mutableStateOf<List<DirectorStrip>>(emptyList()) }
    var suggestedFixes by remember(ui.previewSource) { mutableStateOf<List<SmartFixKind>>(emptyList()) }
    var activeFixes by remember(ui.previewSource) { mutableStateOf<Set<SmartFixKind>>(emptySet()) }
    var selectedStripIdx by rememberSaveable(ui.previewSource) { mutableIntStateOf(-1) }
    var strengthPct by rememberSaveable(ui.previewSource) { mutableIntStateOf(100) }
    var photoReading by rememberSaveable(ui.previewSource) { mutableStateOf("") }
    var showingOriginal by remember { mutableStateOf(false) }

    // Reference photo match state
    var refThumb by remember { mutableStateOf<Bitmap?>(null) }
    var refMatch by remember { mutableStateOf<ReferenceMatchResult?>(null) }
    var refStrengthPct by rememberSaveable { mutableIntStateOf(100) }
    var protectSkin by rememberSaveable { mutableStateOf(true) }
    var refBusy by remember { mutableStateOf(false) }

    // Natural-language multi-turn refinement state (works 100% offline, plus optional cloud upgrade)
    var promptText by rememberSaveable { mutableStateOf("") }
    var promptDraft by remember(ui.previewSource) { mutableStateOf<Edit?>(null) }
    var promptUndoStack by remember(ui.previewSource) { mutableStateOf<List<Edit>>(emptyList()) }
    var promptTurns by remember(ui.previewSource) { mutableStateOf<List<String>>(emptyList()) }
    var sendVision by rememberSaveable { mutableStateOf(false) }
    var cloudBusy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    val twin = remember(context) { AestheticTwin.of(context) }

    // Sync baseEdit if the user triggers Undo / Redo / Reset from the top bar while workbench is open.
    LaunchedEffect(ui.edit) {
        if (ui.edit != baseEdit) {
            baseEdit = ui.edit
            selectedStripIdx = -1
            activeFixes = emptySet()
            refMatch = null
            promptDraft = null
            promptUndoStack = emptyList()
            promptTurns = emptyList()
            showingOriginal = false
            vm.previewOverride(null)
        }
    }

    fun closeClean() {
        vm.previewOverride(null)
        onClose()
    }

    BackHandler(onBack = ::closeClean)
    DisposableEffect(Unit) {
        onDispose { vm.previewOverride(null) }
    }

    // Run <25ms local light & colour reading as soon as the panel opens
    val sourceBitmap = ui.before ?: ui.image
    LaunchedEffect(sourceBitmap, ui.previewSource) {
        val bmp = sourceBitmap ?: return@LaunchedEffect
        if (bmp.isRecycled) return@LaunchedEffect
        val computed = withContext(Dispatchers.Default) {
            val an = OnDeviceOpticalAnalyzer.analyzeBitmap(bmp)
            val autoStrip = OnDeviceOpticalAnalyzer.buildAutoCorrectionStrip(an, baseEdit, ui.catalog)
            val baseThree = OnDeviceOpticalAnalyzer.buildOfflineThreeStrips(an, baseEdit, ui.catalog)
            val personal = twin.buildPersonalStrip(an, baseEdit, ui.catalog, title = tr("常用偏好"))
            val allStrips = buildList {
                add(autoStrip)
                if (personal != null) add(personal)
                addAll(baseThree)
            }
            val fixes = SmartFixEngine.suggestFixes(an)
            Triple(an, allStrips, fixes to OnDeviceOpticalAnalyzer.describeInPlainWords(an))
        }
        analysis = computed.first
        suggestedFixes = computed.third.first
        if (strips.isEmpty()) {
            strips = computed.second
            photoReading = computed.third.second
        }
    }

    fun composeStripAndFixes(): Edit? {
        val strip = strips.getOrNull(selectedStripIdx)
        val an = analysis
        if (strip == null && activeFixes.isEmpty()) return null
        val afterStrip = if (strip != null) {
            DarkroomRecipeV4Parser.interpolateEdit(baseEdit, strip.edit, strengthPct, ui.catalog)
        } else baseEdit
        return if (activeFixes.isNotEmpty() && an != null) {
            SmartFixEngine.applyFixes(afterStrip, activeFixes, an, ui.catalog)
        } else afterStrip
    }

    fun activePreviewEdit(): Edit? = when (mode) {
        0 -> composeStripAndFixes()
        1 -> refMatch?.let { matched ->
            DarkroomRecipeV4Parser.interpolateEdit(baseEdit, matched.edit, refStrengthPct, ui.catalog)
        }
        else -> promptDraft
    }

    val currentPreview = activePreviewEdit()
    val hasActivePreview = currentPreview != null

    fun shareRecipeCardFrom(finalEdit: Edit, title: String) {
        scope.launch {
            twin.observe(finalEdit, ui.catalog)
            vm.previewOverride(null)
            vm.update(finalEdit)
            val cardFile = vm.createRecipeShareCardFile(title)
            if (cardFile != null) {
                val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.share", cardFile)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, tr("分享胶片配方卡")))
            }
        }
    }

    fun exportLookFrom(finalEdit: Edit, filenameHint: String) {
        scope.launch {
            twin.observe(finalEdit, ui.catalog)
            vm.previewOverride(null)
            vm.update(finalEdit)
            val file = vm.exportLook(filenameHint)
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

    fun runOfflinePrompt(instruction: String) {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) return
        val working = promptDraft ?: baseEdit
        val res = OfflinePromptInterpreter.interpret(trimmed, working, analysis, ui.catalog)
        if (!res.matched) {
            statusMsg = tr("没听懂这句指令，可以试试“再暖一点、压暗天空、日系清透、王家卫夜景或换 Portra 400”。")
            return
        }
        statusMsg = null
        showingOriginal = false
        promptUndoStack = (promptUndoStack + working).takeLast(10)
        promptDraft = res.edit
        promptTurns = (promptTurns + "$trimmed → ${res.summary}").takeLast(5)
        promptText = ""
        vm.previewOverride(res.edit)
        Feedback.play(view, Cue.Pick)
    }

    val pickReferenceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val currentBmp = ui.before ?: ui.image ?: return@rememberLauncherForActivityResult
        refBusy = true
        statusMsg = null
        showingOriginal = false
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
                    val res = ReferenceColorMatcher.matchBitmaps(
                        reference = bmp,
                        source = currentBmp,
                        baseEdit = baseEdit,
                        catalog = ui.catalog,
                        protectSkin = protectSkin,
                    )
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

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(RowGap)) {
        // Header: Back, title + plain photo reading, and 1-tap before/after toggle
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::closeClean, modifier = Modifier.size(44.dp).padding(end = 2.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("返回"), tint = Palette.OnSurface)
            }
            Column(Modifier.weight(1f)) {
                Text(tr("暗房助手"), style = MaterialTheme.typography.titleMedium, color = Palette.OnSurface, maxLines = 1)
                if (photoReading.isNotEmpty()) {
                    Text(
                        photoReading,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.OnSurfaceSoft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasActivePreview) {
                QuietButton(if (showingOriginal) tr("返回预览") else tr("对比原片"), enabled = enabled) {
                    showingOriginal = !showingOriginal
                    vm.previewOverride(if (showingOriginal) null else activePreviewEdit())
                    Feedback.play(view, Cue.Tab)
                }
            } else if (mode == 2) {
                QuietButton(tr("模型设置"), enabled = enabled) { onOpenSettings() }
            }
        }

        // Three clear, self-explanatory workflows
        Segmented(
            options = listOf(tr("智能试冲"), tr("参考图仿色"), tr("文字微调")),
            selected = mode,
            enabled = enabled && !cloudBusy && !refBusy,
        ) { next ->
            mode = next
            showingOriginal = false
            statusMsg = null
            val nextPreview = when (next) {
                0 -> composeStripAndFixes()
                1 -> refMatch?.let { DarkroomRecipeV4Parser.interpolateEdit(baseEdit, it.edit, refStrengthPct, ui.catalog) }
                else -> promptDraft
            }
            vm.previewOverride(nextPreview)
        }

        when (mode) {
            0 -> {
                // Context-aware local problem-fix chips detected on-device for THIS photo
                if (suggestedFixes.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            tr("检测到可一键优化"),
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.OnSurfaceSoft,
                        )
                        PillRow {
                            for (fix in suggestedFixes) {
                                val on = fix in activeFixes
                                SelectPill(
                                    selected = on,
                                    onClick = {
                                        showingOriginal = false
                                        activeFixes = if (on) activeFixes - fix else activeFixes + fix
                                        vm.previewOverride(composeStripAndFixes())
                                        Feedback.play(view, Cue.Detent)
                                    },
                                    label = { Text(fix.label) },
                                    enabled = enabled && !cloudBusy,
                                )
                            }
                        }
                    }
                }

                if (!hasActivePreview) {
                    Hint(tr("点选下方小样即可在上方照片实时预览，调好浓淡后点「套用」。"))
                }

                if (strips.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        strips.forEachIndexed { idx, strip ->
                            val selected = idx == selectedStripIdx
                            val thumb by produceState<Bitmap?>(null, strip.edit, ui.previewSource) {
                                value = preview(strip.edit)
                            }
                            Column(
                                Modifier.width(104.dp)
                                    .clip(Corners.m)
                                    .background(if (selected) Palette.PanelHighest else Palette.Panel)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) Palette.Accent else Palette.OutlineSoft,
                                        shape = Corners.m,
                                    )
                                    .clickable(enabled = enabled && !cloudBusy) {
                                        showingOriginal = false
                                        selectedStripIdx = if (selectedStripIdx == idx) -1 else idx
                                        vm.previewOverride(composeStripAndFixes())
                                        Feedback.play(view, Cue.Pick)
                                    }
                                    .padding(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(1.18f).clip(Corners.s).background(Color(0xFF141413)),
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
                                    if (selected) {
                                        Box(
                                            Modifier.align(Alignment.TopEnd).padding(5.dp).size(18.dp)
                                                .background(Palette.Accent, CircleShape),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Box(Modifier.size(6.dp).background(Palette.OnAccent, CircleShape))
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    strip.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = Palette.OnSurface,
                                    maxLines = 1,
                                )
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

                    val activeStrip = strips.getOrNull(selectedStripIdx)
                    val combined = composeStripAndFixes()
                    if (combined != null) {
                        val diffTags = remember(baseEdit, combined, ui.catalog) {
                            EditDiffSummary.describe(baseEdit, combined, ui.catalog)
                        }
                        if (activeStrip != null || diffTags.isNotEmpty()) {
                            Column(
                                Modifier.fillMaxWidth().clip(Corners.m).background(Palette.Panel).padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (activeStrip != null) {
                                    Text(
                                        "${activeStrip.title} · ${activeStrip.subtitle}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Palette.Accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        activeStrip.critique,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Palette.OnSurface,
                                    )
                                }
                                if (diffTags.isNotEmpty()) {
                                    RecipeDiffRow(diffTags)
                                }
                            }
                        }

                        if (activeStrip != null) {
                            LabeledSlider(
                                tr("冲印浓淡"),
                                strengthPct.toDouble(),
                                0.0,
                                150.0,
                                100.0,
                                enabled && !cloudBusy,
                                "%.0f%%",
                                onDrag = vm::setInteracting,
                            ) { v ->
                                showingOriginal = false
                                strengthPct = v.roundToInt().coerceIn(0, 150)
                                vm.previewOverride(composeStripAndFixes())
                            }
                        }

                        val applyTitle = activeStrip?.title ?: tr("局部优化")
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            QuietButton(tr("放弃预览"), enabled = enabled && !cloudBusy) {
                                selectedStripIdx = -1
                                activeFixes = emptySet()
                                showingOriginal = false
                                vm.previewOverride(null)
                            }
                            Spacer(Modifier.weight(1f))
                            PrimaryButton(tr("套用「{0}」", applyTitle), enabled = enabled && !cloudBusy) {
                                twin.observe(combined, ui.catalog)
                                vm.previewOverride(null)
                                vm.update(combined)
                                Feedback.play(view, Cue.Saved)
                                vm.showMessage(tr("已套用「{0}」，可随时撤销", applyTitle))
                                onClose()
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TonalButton(tr("分享配方卡"), enabled = enabled && !cloudBusy, modifier = Modifier.weight(1f)) {
                                shareRecipeCardFrom(combined, applyTitle)
                            }
                            TonalButton(tr("存为 .spklook"), enabled = enabled && !cloudBusy, modifier = Modifier.weight(1f)) {
                                exportLookFrom(combined, tr("试冲_{0}", activeStrip?.id ?: "fix"))
                            }
                        }
                    }
                }
            }

            1 -> {
                val matched = refMatch
                if (matched == null) {
                    Hint(tr("选一张喜欢的样片或带白边的社交平台截图，自动匹配最接近的胶卷、相纸与冷暖色调。"))
                    PrimaryButton(
                        if (refBusy) tr("正在比对参考图色调…") else tr("从相册选择参考照片"),
                        enabled = enabled && !refBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        pickReferenceLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    SettingRow(
                        tr("人像肤色保护"),
                        protectSkin,
                        enabled && !refBusy,
                        note = tr("树林、冷青或夜景参考图套用到人像时，自动稳住自然肤色不发绿。"),
                    ) { protectSkin = it }
                } else {
                    val interpolated = remember(baseEdit, matched.edit, refStrengthPct, ui.catalog) {
                        DarkroomRecipeV4Parser.interpolateEdit(baseEdit, matched.edit, refStrengthPct, ui.catalog)
                    }
                    val diffTags = remember(baseEdit, interpolated, ui.catalog) {
                        EditDiffSummary.describe(baseEdit, interpolated, ui.catalog)
                    }
                    Column(
                        Modifier.fillMaxWidth().clip(Corners.m).background(Palette.Panel).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            refThumb?.takeIf { !it.isRecycled }?.let { bmp ->
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = tr("参考照片"),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(60.dp).clip(RoundedCornerShape(8.dp)),
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                Text(tr("匹配胶卷与相纸"), style = MaterialTheme.typography.labelSmall, color = Palette.Accent)
                                Text(matched.summary, style = MaterialTheme.typography.bodyMedium, color = Palette.OnSurface, maxLines = 2)
                                val badges = buildList {
                                    if (matched.skinProtected) add(tr("已启用人像肤色保护"))
                                    if (matched.trimmedBorders) add(tr("已自动裁除截图白边"))
                                }
                                if (badges.isNotEmpty()) {
                                    Text(badges.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = Palette.OnSurfaceSoft)
                                }
                            }
                            QuietButton(tr("换一张"), enabled = enabled && !refBusy) {
                                pickReferenceLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }
                        }
                        if (diffTags.isNotEmpty()) {
                            RecipeDiffRow(diffTags)
                        }
                    }

                    LabeledSlider(
                        tr("仿色浓淡"),
                        refStrengthPct.toDouble(),
                        0.0,
                        150.0,
                        100.0,
                        enabled && !refBusy,
                        "%.0f%%",
                        onDrag = vm::setInteracting,
                    ) { v ->
                        showingOriginal = false
                        refStrengthPct = v.roundToInt().coerceIn(0, 150)
                        val nextEdit = DarkroomRecipeV4Parser.interpolateEdit(baseEdit, matched.edit, refStrengthPct, ui.catalog)
                        vm.previewOverride(nextEdit)
                    }

                    SettingRow(
                        tr("人像肤色保护"),
                        protectSkin,
                        enabled && !refBusy,
                        note = tr("树林、冷青或夜景参考图套用到人像时，自动稳住自然肤色不发绿。"),
                    ) { next ->
                        protectSkin = next
                        val bmp = refThumb
                        val currentBmp = ui.before ?: ui.image
                        if (bmp != null && !bmp.isRecycled && currentBmp != null && !currentBmp.isRecycled) {
                            scope.launch {
                                val rematched = withContext(Dispatchers.Default) {
                                    ReferenceColorMatcher.matchBitmaps(bmp, currentBmp, baseEdit, ui.catalog, protectSkin = next)
                                }
                                refMatch = rematched
                                showingOriginal = false
                                val nextEdit = DarkroomRecipeV4Parser.interpolateEdit(baseEdit, rematched.edit, refStrengthPct, ui.catalog)
                                vm.previewOverride(nextEdit)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        QuietButton(tr("放弃"), enabled = enabled && !refBusy) {
                            refMatch = null
                            showingOriginal = false
                            vm.previewOverride(null)
                        }
                        Spacer(Modifier.weight(1f))
                        PrimaryButton(tr("套用仿色"), enabled = enabled && !refBusy) {
                            twin.observe(interpolated, ui.catalog)
                            vm.previewOverride(null)
                            vm.update(interpolated)
                            Feedback.play(view, Cue.Saved)
                            vm.showMessage(tr("已套用参考图色调（{0}），可随时撤销", matched.summary))
                            onClose()
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TonalButton(tr("分享配方卡"), enabled = enabled && !refBusy, modifier = Modifier.weight(1f)) {
                            shareRecipeCardFrom(interpolated, matched.summary.substringBefore(" · "))
                        }
                        TonalButton(tr("存为 .spklook"), enabled = enabled && !refBusy, modifier = Modifier.weight(1f)) {
                            exportLookFrom(interpolated, tr("参考仿色_{0}", matched.matchedFilmId))
                        }
                    }
                }
            }

            else -> {
                // Multi-turn natural-language darkroom refinement: instant offline engine + optional cloud VLM
                val chips = if (promptDraft == null) {
                    listOf(
                        tr("日系清透人像"),
                        tr("王家卫霓虹夜"),
                        tr("压暗天空高光"),
                        tr("暖调复古胶片"),
                        tr("黑白高反差"),
                    )
                } else {
                    listOf(
                        tr("再暖一点"),
                        tr("再冷一点"),
                        tr("亮一点"),
                        tr("更通透"),
                        tr("加高光光晕"),
                        tr("颗粒更细腻"),
                    )
                }
                PillRow {
                    for (chip in chips) {
                        SelectPill(
                            selected = false,
                            onClick = { runOfflinePrompt(chip) },
                            label = { Text(chip) },
                            enabled = enabled && !cloudBusy,
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = promptText,
                        onValueChange = { promptText = it.take(240) },
                        singleLine = true,
                        enabled = enabled && !cloudBusy,
                        colors = windowFieldColors(),
                        modifier = Modifier.weight(1f).windowField(),
                        label = {
                            Text(
                                if (promptDraft == null) tr("说说想要的光线或胶片感（离线直出）")
                                else tr("继续追问微调（如：再暖一点、压暗背景）"),
                            )
                        },
                    )
                    PrimaryButton(
                        tr("执行"),
                        enabled = enabled && !cloudBusy && promptText.isNotBlank(),
                    ) {
                        runOfflinePrompt(promptText)
                    }
                }

                val activeDraft = promptDraft
                if (activeDraft != null) {
                    val diffTags = remember(baseEdit, activeDraft, ui.catalog) {
                        EditDiffSummary.describe(baseEdit, activeDraft, ui.catalog)
                    }
                    Column(
                        Modifier.fillMaxWidth().clip(Corners.m).background(Palette.Panel).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (turn in promptTurns.takeLast(3)) {
                            Text(turn, style = MaterialTheme.typography.bodySmall, color = Palette.OnSurfaceSoft)
                        }
                        if (diffTags.isNotEmpty()) {
                            RecipeDiffRow(diffTags)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (promptUndoStack.isNotEmpty()) {
                            QuietButton(tr("回退一步"), enabled = enabled && !cloudBusy) {
                                val prev = promptUndoStack.last()
                                promptUndoStack = promptUndoStack.dropLast(1)
                                promptTurns = promptTurns.dropLast(1)
                                promptDraft = if (promptUndoStack.isEmpty() && prev == baseEdit) null else prev
                                showingOriginal = false
                                vm.previewOverride(promptDraft)
                                Feedback.play(view, Cue.Tab)
                            }
                        } else {
                            QuietButton(tr("清空"), enabled = enabled && !cloudBusy) {
                                promptDraft = null
                                promptTurns = emptyList()
                                showingOriginal = false
                                vm.previewOverride(null)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        PrimaryButton(tr("套用微调"), enabled = enabled && !cloudBusy) {
                            twin.observe(activeDraft, ui.catalog)
                            vm.previewOverride(null)
                            vm.update(activeDraft)
                            Feedback.play(view, Cue.Saved)
                            vm.showMessage(tr("已套用文字微调，可随时撤销"))
                            onClose()
                        }
                    }
                }

                // Optional cloud VLM upgrade bar (never blocks offline usage)
                if (cloudConfigured) {
                    val route = listOf(selection?.first?.label.orEmpty(), selection?.second?.remoteModelId.orEmpty())
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    Column(
                        Modifier.fillMaxWidth().clip(Corners.m).background(Palette.Panel).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (route.isNotEmpty()) {
                            Text(tr("云端模型：{0}", route), style = MaterialTheme.typography.labelSmall, color = Palette.Accent)
                        }
                        SettingRow(
                            tr("附带压缩预览图辅助识别"),
                            sendVision,
                            enabled && !cloudBusy,
                            note = tr("在内存中缩小至 768 px 并抹除全部拍摄时间与位置信息；关闭时仅发送亮度与色彩统计。"),
                        ) { sendVision = it }
                        TonalButton(
                            if (cloudBusy) tr("正在生成试冲小样…") else tr("用云端模型深度生成三款小样"),
                            enabled = enabled && !cloudBusy && analysis != null,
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
                                        baseEdit = promptDraft ?: baseEdit,
                                        catalog = ui.catalog,
                                        userBrief = promptText,
                                        previewBitmap = ui.image ?: ui.before,
                                        allowSendImage = sendVision,
                                        previousBriefs = promptTurns,
                                    )
                                    strips = recipe.strips
                                    selectedStripIdx = 0
                                    strengthPct = 100
                                    showingOriginal = false
                                    if (recipe.overallCritique.isNotBlank()) {
                                        photoReading = recipe.overallCritique
                                    }
                                    mode = 0
                                    vm.previewOverride(recipe.strips.first().edit)
                                    Feedback.play(view, Cue.Segment)
                                } catch (e: Exception) {
                                    statusMsg = tr("生成失败：{0}", e.message ?: "error")
                                } finally {
                                    cloudBusy = false
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().clip(Corners.m).background(Palette.Panel).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("以上指令均已本地离线执行；也可连接自有模型做更复杂创意描述。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.OnSurfaceSoft,
                            modifier = Modifier.weight(1f),
                        )
                        QuietButton(tr("配置模型"), enabled = enabled) { onOpenSettings() }
                    }
                }
            }
        }

        statusMsg?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Warning)
        }
    }
}

@Composable
private fun RecipeDiffRow(tags: List<String>) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (tag in tags) {
            Text(
                tag,
                style = MaterialTheme.typography.labelSmall,
                color = Palette.OnSurface,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Palette.PanelHigh)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
