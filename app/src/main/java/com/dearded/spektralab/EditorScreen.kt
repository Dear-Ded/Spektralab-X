package com.dearded.spektralab

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.animation.togetherWith
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.background
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.windowInsetsPadding
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun EditorScreen(vm: EditorViewModel, preview: suspend (Edit) -> android.graphics.Bitmap? = vm::selectionPreview,
                 onLightTable: () -> Unit = {}) {
    val ui by vm.ui.collectAsState()
    val jobs by vm.jobs.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val snackScope = androidx.compose.runtime.rememberCoroutineScope()
    var showSettings by remember { mutableStateOf(false) }
    var openMenu by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }
    // ui2_reactbits.md 3.4 C: when 保存 last queued an export, so its icon follows that job (Moments.kt SaveMark).
    var savedAt by remember { mutableLongStateOf(0L) }
    // Where the print and 保存 are on screen, for the save animation (SaveDevelop.kt).
    var photoBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var saveBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var saveShot by remember { mutableStateOf<SaveShot?>(null) }

    // Android 13+: the export's progress notification needs POST_NOTIFICATIONS.
    // Asked when an export starts; a refusal only hides the notification.
    val context = androidx.compose.ui.platform.LocalContext.current
    var queuedExport by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        queuedExport?.invoke()
        queuedExport = null
    }
    val exportView = androidx.compose.ui.platform.LocalView.current
    fun runExportWithNotice(action: () -> Unit) {
        savedAt = System.currentTimeMillis()
        Feedback.play(exportView, Cue.Shutter)
        val missing = android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (missing) {
            queuedExport = action
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }
    fun exportWithNotice(format: ExportFormat, size: ExportSize, tiffColorSpace: TiffColorSpace = TiffColorSpace.SRGB) =
        runExportWithNotice { vm.export(format, size, tiffColorSpace) }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        uri?.let(vm::open)
    }
    val pickHalfPair = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(2)) { uris: List<Uri> ->
        when {
            uris.size >= 2 -> vm.openHalfFramePair(uris[0], uris[1])
            uris.size == 1 -> {
                vm.open(uris[0])
                vm.showMessage(tr("半格双拼需要选 2 张照片；可在「边框」里继续拼入第二张"))
            }
        }
    }
    val pickSecondHalf = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        uri?.let(vm::appendHalfFrameSecondPhoto)
    }
    fun launchRecipeCardShare() {
        snackScope.launch {
            val file = vm.createRecipeShareCardFile() ?: return@launch
            val shareUri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.share", file)
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(android.content.Intent.EXTRA_STREAM, shareUri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(android.content.Intent.createChooser(send, tr("分享胶片配方卡")))
        }
    }
    // RAW files rarely carry an image/* type, so the document picker accepts anything.
    // It starts where the last file came from (the photo picker has no such option).
    val pickContext = androidx.compose.ui.platform.LocalContext.current
    val pickFile = rememberLauncherForActivityResult(OpenDocumentFromLast(pickContext)) { uri: Uri? ->
        uri?.let { OpenDocumentFromLast.remember(pickContext, it); vm.open(it) }
    }

    // Tap the photo to hide every control and the system bars (docs/UI.md,
    // 沉浸式). Anything that needs the user -- an error, the queue, the 1:1
    // viewer, no photo at all -- brings the chrome back by itself.
    var chrome by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val canHide = immersiveAllowed()
    val showChrome = chrome || !canHide || !ui.hasImage || ui.error != null || ui.showQueue ||
        ui.detail != null || ui.busy != null
    LaunchedEffect(ui.source) { chrome = true }
    SystemBarsHidden(!showChrome)
    // UI2.md 3.1: chrome recedes while a slider is dragged (the panel itself stays).
    var dragging by remember { mutableStateOf(false) }
    val barsShown = showChrome && !dragging
    // UI2.md 2.1: tapping the open entry again folds the panel down to the toolbar,
    // so the photo gets the screen; any entry opens it again.
    // Three heights (UI2.md 2.1): folded to the toolbar, half (the default), tall for every parameter.
    var panelLevel by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(1) }
    val panelOpen = panelLevel > 0
    val recede by androidx.compose.animation.core.animateFloatAsState(
        if (dragging) 0.15f else 1f, Motion.defaultEffects(), label = "recede")
    androidx.activity.compose.BackHandler(enabled = !showChrome) { chrome = true }
    val toggleChrome: () -> Unit = {
        if (canHide && ui.hasImage) {
            chrome = !chrome
        }
    }

    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    // UI2.md 2.1: 保存 sits at the right end of the bottom toolbar, under the thumb.
    // v0.5 Shutter-Style Save: 1-tap immediately queues full-resolution JPEG + SaveDevelop animation
    // + recipe card action; long-press opens ExportSheet (TIFF / HEIF / 50MP Extreme / Ultra HDR / Proof).
    val reduceMotion = rememberReduceMotion()
    fun triggerSaveDevelopAnimation() {
        val print = ui.image
        val from = photoBounds
        if (print != null && from != null && saveBounds != null && !reduceMotion && !print.isRecycled) {
            val snapshot = runCatching {
                print.copy(android.graphics.Bitmap.Config.ARGB_8888, false)?.asImageBitmap()
            }.getOrNull() ?: print.asImageBitmap()
            saveShot = SaveShot(snapshot, fitted(from, print.width, print.height), saveBounds!!, from)
        }
    }
    val nav = remember { EditorNav() }
    var showChanges by remember { mutableStateOf(false) }
    fun quickSaveJpeg() {
        val committedPreview = vm.commitPreviewOverrideIfPresent()
        nav.workbench = false
        runExportWithNotice {
            vm.export(ExportFormat.JPEG, ExportSize.FULL)
            triggerSaveDevelopAnimation()
            snackScope.launch {
                vm.consumeMessage()
                val msg = if (committedPreview) tr("已套用当前预览并开始保存（可随时撤销）")
                else tr("已开始冲印保存（点「保存」右侧箭头可选无损格式）")
                val res = snackbar.showSnackbar(
                    message = msg,
                    actionLabel = tr("分享配方卡"),
                    duration = androidx.compose.material3.SnackbarDuration.Short,
                )
                if (res == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                    launchRecipeCardShare()
                }
            }
        }
    }
    val saveButton: @Composable () -> Unit = {
                    Box {
                        val savePress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                        val saveDown by savePress.collectIsPressedAsState()
                        val saveSink by androidx.compose.animation.core.animateFloatAsState(if (saveDown) 1f else 0f, Motion.fastEffects(), label = "save-press")
                        val morePress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                        val moreDown by morePress.collectIsPressedAsState()
                        val moreSink by androidx.compose.animation.core.animateFloatAsState(if (moreDown) 1f else 0f, Motion.fastEffects(), label = "save-more-press")
                        val saveOn = ui.hasImage && !ui.exporting
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.onGloballyPositioned { saveBounds = it.boundsInWindow() },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.height(38.dp)
                                    .drawBehind { drawKey(12.dp.toPx(), 1f, saveSink, alpha = if (saveOn) 1f else 0.5f) }
                                    .combinedClickable(
                                        enabled = saveOn,
                                        interactionSource = savePress,
                                        indication = null,
                                        role = androidx.compose.ui.semantics.Role.Button,
                                        onClick = { quickSaveJpeg() },
                                        onLongClick = {
                                            Feedback.play(exportView, Cue.LongPress)
                                            exportMenu = true
                                        },
                                    )
                                    .padding(start = 10.dp, end = 9.dp),
                            ) {
                                SaveMark(jobs, savedAt)
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    tr("保存"),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (saveOn) Palette.OnAccent else Palette.OnAccent.copy(alpha = 0.5f),
                                )
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.height(38.dp).width(28.dp)
                                    .drawBehind { drawKey(10.dp.toPx(), 1f, moreSink, alpha = if (saveOn) 1f else 0.5f) }
                                    .clickable(
                                        enabled = saveOn,
                                        interactionSource = morePress,
                                        indication = null,
                                        role = androidx.compose.ui.semantics.Role.Button,
                                        onClick = {
                                            Feedback.play(exportView, Cue.Tab)
                                            exportMenu = true
                                        },
                                    )
                                    .semantics { contentDescription = tr("导出格式与画质") },
                            ) {
                                Text(
                                    "▾",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (saveOn) Palette.OnAccent.copy(alpha = 0.85f) else Palette.OnAccent.copy(alpha = 0.4f),
                                )
                            }
                        }
                        if (exportMenu) ExportSheet(
                            heif = HeifExport.isSupported(),
                            proofEnabled = !ui.loadingDetail && ui.busy == null,
                            sourceWidth = ui.source?.width ?: 0,
                            sourceHeight = ui.source?.height ?: 0,
                            wideGamut = ui.wideGamut,
                            ultraHdrMode = ui.ultraHdrMode,
                            onUltraHdrMode = vm::setUltraHdrMode,
                            onShareRecipeCard = { exportMenu = false; vm.commitPreviewOverrideIfPresent(); nav.workbench = false; launchRecipeCardShare() },
                            onProof = { target -> exportMenu = false; vm.commitPreviewOverrideIfPresent(); vm.loadExportProof(target) },
                            onDismiss = { exportMenu = false },
                        ) { choice ->
                            exportMenu = false
                            vm.commitPreviewOverrideIfPresent()
                            nav.workbench = false
                            runExportWithNotice {
                                when (choice) {
                                    is SaveChoice.File -> vm.export(choice.format, choice.size, choice.space)
                                    SaveChoice.Highest -> vm.exportExtreme()
                                }
                                triggerSaveDevelopAnimation()
                            }
                        }
                    }
    }
    // The light table's view model is the activity's, so its 复制调整 is visible here too.
    val table: LightTableViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val tableState by table.state.collectAsState()
    var showPaste by remember { mutableStateOf(false) }
    androidx.compose.runtime.CompositionLocalProvider(LocalSliderDrag provides { on: Boolean -> dragging = on },
        LocalEditorNav provides nav) {
    Scaffold(
        snackbarHost = { SwipeNotice(snackbar) },
        contentWindowInsets = WindowInsets.systemBarsIgnoringVisibility,
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                modifier = Modifier.chrome(showChrome).graphicsLayer { alpha = recede },
                windowInsets = WindowInsets.systemBarsIgnoringVisibility.only(
                    androidx.compose.foundation.layout.WindowInsetsSides.Horizontal +
                        androidx.compose.foundation.layout.WindowInsetsSides.Top),
                navigationIcon = {
                    if (ui.hasImage) {
                        IconButton(
                            onClick = onLightTable,
                            modifier = Modifier.semantics { contentDescription = tr("观片台") },
                        ) {
                            androidx.compose.foundation.Canvas(Modifier.size(20.dp)) {
                                val u = size.width / 20f
                                val c = Palette.OnSurface
                                val gap = 2.5f * u
                                val cell = (size.width - gap) / 2f
                                val r = androidx.compose.ui.geometry.CornerRadius(2.2f * u)
                                val st = androidx.compose.ui.graphics.drawscope.Stroke(1.5f * u)
                                drawRoundRect(c, Offset(0f, 0f), androidx.compose.ui.geometry.Size(cell, cell), r, style = st)
                                drawRoundRect(c, Offset(cell + gap, 0f), androidx.compose.ui.geometry.Size(cell, cell), r, style = st)
                                drawRoundRect(c, Offset(0f, cell + gap), androidx.compose.ui.geometry.Size(cell, cell), r, style = st)
                                drawRoundRect(c, Offset(cell + gap, cell + gap), androidx.compose.ui.geometry.Size(cell, cell), r, style = st)
                            }
                        }
                    }
                },
                title = {
                    Column {
                        Text(ui.source?.name ?: "Spektralab-X", style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        ui.source?.let { s ->
                            Text(
                                listOf(s.camera, "${s.width}×${s.height}").filter { it.isNotBlank() }
                                    .joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    if (!ui.hasImage) {
                        UpdateEntry(onPhoto = false)
                        Box {
                            IconButton(onClick = { openMenu = true }, enabled = ui.ready && !ui.exporting) {
                                Icon(Icons.Default.Add, contentDescription = tr("打开"))
                            }
                            DropdownMenu(expanded = openMenu, onDismissRequest = { openMenu = false }) {
                                DropdownMenuItem(text = { Text(tr("从相册选择")) }, onClick = {
                                    openMenu = false
                                    pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                })
                                DropdownMenuItem(text = { Text(tr("半格双拼（选 2 张）")) }, onClick = {
                                    openMenu = false
                                    pickHalfPair.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                })
                                DropdownMenuItem(text = { Text(tr("从文件选择")) }, onClick = {
                                    openMenu = false
                                    pickFile.launch(arrayOf("*/*"))
                                })
                                DropdownMenuItem(text = { Text(tr("拿样片试冲")) }, onClick = {
                                    openMenu = false
                                    vm.openSamplePhoto()
                                })
                            }
                        }
                    }
                    val active = jobs.count { it.active }
                    val canUndo = ui.canUndo && !ui.exporting
                    val canRedo = ui.canRedo && !ui.exporting
                    if (ui.hasImage) {
                        IconButton(onClick = vm::undo, enabled = canUndo, modifier = Modifier.size(40.dp)) {
                            HistoryIcon(redo = false, tint = if (canUndo) Palette.OnSurface else Palette.OnSurfaceSoft.copy(alpha = 0.38f))
                        }
                        IconButton(onClick = vm::redo, enabled = canRedo, modifier = Modifier.size(40.dp)) {
                            HistoryIcon(redo = true, tint = if (canRedo) Palette.OnSurface else Palette.OnSurfaceSoft.copy(alpha = 0.38f))
                        }
                        Spacer(Modifier.width(2.dp))
                        saveButton()
                    }
                    Box {
                        var moreMenu by remember { mutableStateOf(false) }
                        IconButton(onClick = { moreMenu = true }, modifier = Modifier.size(42.dp)) {
                            androidx.compose.material3.BadgedBox(badge = {
                                if (active > 0) androidx.compose.material3.Badge(containerColor = Palette.Accent,
                                    contentColor = Palette.OnAccent) { Text("$active") }
                            }) {
                                Icon(Icons.Default.MoreVert, contentDescription = tr("更多"))
                            }
                        }
                        DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                            if (ui.hasImage) {
                                DropdownMenuItem(
                                    text = { Text(tr("打开新照片")) },
                                    enabled = ui.ready && !ui.exporting,
                                    onClick = {
                                        moreMenu = false
                                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("从文件选择")) },
                                    enabled = ui.ready && !ui.exporting,
                                    onClick = {
                                        moreMenu = false
                                        pickFile.launch(arrayOf("*/*"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("半格双拼（选 2 张）")) },
                                    enabled = ui.ready && !ui.exporting,
                                    onClick = {
                                        moreMenu = false
                                        pickHalfPair.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    },
                                )
                                androidx.compose.material3.HorizontalDivider(color = Palette.OutlineSoft)
                            }
                            if (!ui.hasImage) {
                                DropdownMenuItem(text = { Text(tr("观片台")) }, onClick = { moreMenu = false; onLightTable() })
                            }
                            if (assistantBuildAllowed && ui.hasImage) DropdownMenuItem(
                                text = { Text(tr("暗房助手")) },
                                enabled = !ui.exporting,
                                onClick = {
                                    moreMenu = false
                                    panelLevel = maxOf(1, panelLevel)
                                    nav.workbench = true
                                },
                            )
                            if (ui.hasImage) {
                                DropdownMenuItem(
                                    text = { Text(tr("分享胶片配方卡")) },
                                    enabled = !ui.exporting,
                                    onClick = { moreMenu = false; launchRecipeCardShare() },
                                )
                                DropdownMenuItem(text = { Text(tr("修改记录")) },
                                    onClick = { moreMenu = false; showChanges = true })
                                DropdownMenuItem(
                                    text = { Text(tableState.copied?.let { tr("粘贴调整（来自「{0}」）", it.fromName) } ?: tr("粘贴调整（先在观片台复制）")) },
                                    enabled = !ui.exporting && tableState.copied != null,
                                    onClick = { moreMenu = false; showPaste = true },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("重置全部"), color = Palette.Warning) },
                                    enabled = !ui.exporting,
                                    onClick = {
                                        moreMenu = false
                                        vm.resetAll()
                                        Feedback.play(exportView, Cue.Zero)
                                        snackScope.launch {
                                            if (snackbar.showSnackbar(tr("已恢复原图"), actionLabel = tr("撤销"), duration = androidx.compose.material3.SnackbarDuration.Short) ==
                                                androidx.compose.material3.SnackbarResult.ActionPerformed) vm.undo()
                                        }
                                    },
                                )
                                androidx.compose.material3.HorizontalDivider(color = Palette.OutlineSoft)
                            }
                            DropdownMenuItem(
                                text = { Text(if (active > 0) tr("正在处理（{0}）", active) else tr("正在处理")) },
                                onClick = { moreMenu = false; vm.showQueue(true) },
                            )
                            val update by Updater.state.collectAsState()
                            if (updateWaiting(update) == null) DropdownMenuItem(
                                text = { Text(tr("检查更新")) },
                                onClick = { moreMenu = false; Updater.show(); Updater.check(context, manual = true) },
                            )
                            DropdownMenuItem(
                                text = { Text(tr("设置")) },
                                leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                onClick = { moreMenu = false; showSettings = true },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val boxHeight = maxHeight
            val landscape = maxWidth > boxHeight
            val launchDirectPhoto = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            val launchDirectPair = { pickHalfPair.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            val landscapeAssistant = LocalAssistant.current
            if (landscape) {
                Row(Modifier.fillMaxSize()) {
                    Preview(ui, Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { photoBounds = it.boundsInWindow() }, onDetail = { vm.loadDetail() }, onOpen = launchDirectPhoto,
                        onLightTable = onLightTable, onSample = vm::openSamplePhoto, onHalfPair = launchDirectPair,
                        chrome = barsShown, onToggleChrome = toggleChrome, sliderDragging = { dragging },
                        cropMode = nav.tab == 4, onCropEdit = vm::update, onCropInteracting = vm::setInteracting)
                    if (ui.hasImage) Controls(ui, vm, saveButton, true, {}, Modifier.width(360.dp).fillMaxHeight().chrome(showChrome), preview,
                        onOpenSettings = { landscapeAssistant?.openSettings() ?: run { showSettings = true } },
                        onPickSecondHalf = { pickSecondHalf.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    Preview(ui, Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { photoBounds = it.boundsInWindow() }, onDetail = { vm.loadDetail() }, onOpen = launchDirectPhoto,
                        onLightTable = onLightTable, onSample = vm::openSamplePhoto, onHalfPair = launchDirectPair,
                        chrome = barsShown, onToggleChrome = toggleChrome, sliderDragging = { dragging },
                        cropMode = nav.tab == 4, onCropEdit = vm::update, onCropInteracting = vm::setInteracting)
                    // shots_review_1 P1: the empty page is the whole screen.
                    if (!ui.hasImage) return@Column
                    // The handle follows the finger 1:1; on release the panel springs to the
                    // nearest of its three heights, a fling carrying it one further.
                    // UI2.md 3.1: the height lives in an Animatable read only in the layout
                    // phase below, so a drag frame re-measures the panel and recomposes nothing.
                    val collapsedHeight = 128.dp
                    val heights = listOf(
                        collapsedHeight,
                        (boxHeight * 0.55f).coerceAtLeast(collapsedHeight),
                        (boxHeight * 0.75f).coerceAtLeast(collapsedHeight),
                    )
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    val anchors = remember(heights, density) { with(density) { heights.map { it.toPx() } } }
                    val panelPx = remember { androidx.compose.animation.core.Animatable(anchors[panelLevel]) }
                    var handleDown by remember { mutableStateOf(false) }
                    // Set on release: the finger's speed carried into the spring (px/s, + = taller).
                    var releaseVelocity by remember { mutableFloatStateOf(0f) }
                    var settleKey by remember { mutableIntStateOf(0) }
                    val panelScope = androidx.compose.runtime.rememberCoroutineScope()
                    val view = androidx.compose.ui.platform.LocalView.current
                    // Any level change (a drag, an entry tapped again, back) or a new screen size springs there.
                    LaunchedEffect(panelLevel, anchors, settleKey) {
                        if (handleDown) return@LaunchedEffect
                        val v = releaseVelocity
                        releaseVelocity = 0f
                        panelPx.settle(anchors[panelLevel], v)
                    }
                    // UI2.md 3.8: back from the tall panel folds it to half, following the finger.
                    val panelBack = rememberBackProgress()
                    PredictiveBack(enabled = showChrome && panelLevel == 2, progress = panelBack, resetOnCommit = true) {
                        panelLevel = 1
                    }
                    Column(
                        Modifier.fillMaxWidth()
                            .layout { measurable, constraints ->
                                val full = panelPx.value
                                val h = (full - (full - anchors[1]).coerceAtLeast(0f) * panelBack.value)
                                    .roundToInt().coerceIn(0, constraints.maxHeight)
                                val p = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                                layout(p.width, h) { p.place(0, 0) }
                            }
                            .chrome(showChrome),
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(48.dp).background(Palette.Surface)
                                .pointerInput(anchors) {
                                    val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
                                    var at = 0f
                                    // bughunt_main 5: new anchors restart this block mid-drag, and a cancelled
                                    // coroutine never calls onDragCancel; the finally lets go of the panel
                                    // (and the 120 Hz vote) and springs it back to a height.
                                    try {
                                    detectVerticalDragGestures(
                                        onDragStart = {
                                            handleDown = true
                                            tracker.resetTracking()
                                            at = panelPx.value
                                            view.haptic(HapticEvent.GestureStart)
                                        },
                                        onDragEnd = {
                                            // A finger moving up (negative y) makes the panel taller.
                                            val v = -tracker.calculateVelocity().y
                                            val best = snapIndex(anchors, at, v, from = panelLevel)
                                            if (best != panelLevel) view.haptic(HapticEvent.Segment)
                                            releaseVelocity = v
                                            panelLevel = best
                                            handleDown = false
                                            settleKey++
                                        },
                                        onDragCancel = { handleDown = false; settleKey++ },
                                    ) { change, dy ->
                                        change.consume()
                                        tracker.addPosition(change.uptimeMillis, change.position)
                                        at = (at - dy).coerceIn(anchors.first(), anchors.last())
                                        val now = at
                                        panelScope.launch { panelPx.snapTo(now) }
                                    }
                                    } finally {
                                        if (handleDown) { handleDown = false; settleKey++ }
                                    }
                                }
                                .semantics {
                                    contentDescription = tr("面板高度")
                                    stateDescription = listOf(tr("收起"), tr("半屏"), tr("展开"))[panelLevel]
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.width(36.dp).height(4.dp).background(Palette.Outline, RoundedCornerShape(2.dp)))
                        }
                        val assistantPort = LocalAssistant.current
                        Controls(ui, vm, saveButton, panelOpen, { panelLevel = if (it) maxOf(1, panelLevel) else 0 },
                            Modifier.fillMaxWidth().weight(1f), preview,
                            onOpenSettings = { assistantPort?.openSettings() ?: run { showSettings = true } },
                            onPickSecondHalf = { pickSecondHalf.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                    }
                }
            }
            // The assistant's rendering light, under the photo and outside it (AssistantLight.kt).
            LocalAssistant.current.takeIf { assistantBuildAllowed }?.let { port ->
                val av by port.view.collectAsState()
                var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
                val img = ui.image
                val photo = photoBounds?.let { b -> if (img != null) fitted(b, img.width, img.height).translate(-origin) else null }
                Box(Modifier.matchParentSize().onGloballyPositioned { origin = it.positionInWindow() }) {
                    // Out quickly when the work stopped (cancel, failure, a new photo), slowly as the draft lands.
                    PhotoRim(photo, nav.assistant && av.phase == AssistantPhase.Rendering && ui.image != null,
                        quick = av.error != null || av.phase == AssistantPhase.Ready || av.phase == AssistantPhase.Failed)
                }
            }
            ui.busy?.let { BusyOverlay(it) }
            saveShot?.let { SaveDevelop(it) { saveShot = null } }
        }
    }
    }

    ui.error?.let { error ->
        val clipboard = LocalClipboardManager.current
        val report = remember(error, ui.deviceSummary, ui.engineSummary) {
            "$error\n\n${BuildConfig.VERSION_NAME} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · " +
                "Android ${android.os.Build.VERSION.RELEASE}\n${ui.deviceSummary}\n${ui.engineSummary}"
        }
        AlertDialog(
            onDismissRequest = vm::dismissError,
            confirmButton = { TextButton(onClick = vm::dismissError) { Text(tr("好")) } },
            dismissButton = {
                // The copy carries the whole diagnostics report, not just the message.
                TextButton(onClick = { clipboard.setText(AnnotatedString(report + "\n\n" + vm.diagnostics())) }) {
                    Text(tr("复制"))
                }
            },
            title = { Text(tr("出错了")) },
            text = {
                // Scrollable and selectable: an engine error is often long and is
                // what a bug report needs verbatim.
                SelectionContainer {
                    Text(report, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()))
                }
            },
        )
    }

    if (showSettings) SettingsScreen(ui, vm) { showSettings = false }
    val copied = tableState.copied
    val pasteSrc = ui.source
    if (showPaste && copied != null && pasteSrc != null) PasteSheet(
        from = copied, count = 1, initial = tableState.pasteGroups,
        onDismiss = { showPaste = false },
        onPaste = { groups ->
            showPaste = false
            table.setPasteGroups(groups)
            // The open photo as a frame: its own shape, RAW-ness and EXIF date, so a pasted
            // date back takes this photo's date and a film edge gets this photo's gate crop.
            val here = Frame(id = "", uri = "", name = pasteSrc.name, size = 0, date = 0, mime = "",
                raw = pasteSrc.kind == "raw", width = pasteSrc.width, height = pasteSrc.height,
                exifDate = ui.exif.dateTimeOriginal.orEmpty())
            val p = pasteLook(Sidecar(ui.edit, pasteSrc.wbK, pasteSrc.wbTint), here, copied, groups, ui.catalog)
            vm.update(p.edit)
            if (here.raw && (p.wbK != pasteSrc.wbK || p.wbTint != pasteSrc.wbTint)) vm.setWhiteBalance(p.wbK, p.wbTint)
            vm.showMessage(tr("已粘贴「{0}」的调整，可撤销", copied.fromName))
        },
    )
    if (showChanges) ChangesSheet(ui, vm, onGo = { c ->
        nav.workbench = false
        nav.assistant = false
        nav.tab = c.tab
        if (c.step >= 0) nav.step = c.step
        if (c.seg >= 0) nav.adjustSeg = c.seg
        panelLevel = maxOf(1, panelLevel)
        showChanges = false
    }) { showChanges = false }
    if (ui.showQueue) QueueSheet(jobs, vm::cancelJob, vm::retryJob, vm::clearFinishedJobs) { vm.showQueue(false) }
    ui.detail?.let {
        val target = ui.detailTarget
        val region = ui.detailRegion
        DetailViewer(
            bitmap = it,
            onClose = vm::closeDetail,
            title = when {
                target != null -> tr("JPEG 颜色预览 · {0}", target)
                region != null -> tr("1:1 局部放大")
                else -> "1:1"
            },
            note = when {
                target != null -> tr("预览尺寸；不含纸框和 JPEG 压缩")
                region != null -> tr("物理微米等比局部渲染；点底部方位切换区域")
                else -> null
            },
            region = region,
            loading = ui.loadingDetail,
            onSelectRegion = if (region != null) { cx, cy -> vm.loadDetail(cx, cy) } else null,
        )
    }
    UpdateDialog()
}

@Composable
private fun Preview(
    ui: UiState, modifier: Modifier, onDetail: () -> Unit = {}, onOpen: () -> Unit = {},
    onLightTable: () -> Unit = {}, onSample: (() -> Unit)? = null, onHalfPair: (() -> Unit)? = null,
    chrome: Boolean = true, onToggleChrome: () -> Unit = {},
    /** True while a dial is under the finger or still turning: its renders swap in, never cross. */
    sliderDragging: () -> Boolean = { false },
    cropMode: Boolean = false,
    onCropEdit: (Edit) -> Unit = {},
    onCropInteracting: (Boolean) -> Unit = {},
) {
    val toggle by androidx.compose.runtime.rememberUpdatedState(onToggleChrome)
    var scale by remember(ui.source) { mutableFloatStateOf(1f) }
    var offset by remember(ui.source) { mutableStateOf(Offset.Zero) }
    var holding by remember { mutableStateOf(false) }
    var splitCompare by remember(ui.source) { mutableStateOf(false) }
    var splitPos by remember(ui.source) { mutableFloatStateOf(0.5f) }
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(cropMode) {
        if (cropMode) {
            scale = 1f
            offset = Offset.Zero
            splitCompare = false
        }
    }
    androidx.activity.compose.BackHandler(enabled = scale > 1.01f || offset != Offset.Zero || splitCompare) {
        if (splitCompare) splitCompare = false
        else { scale = 1f; offset = Offset.Zero }
    }
    // The surround the user chose in 设置 (18 % 灰 / 黑 / 白), never a hue (UI2.md 1.1).
    val surround = rememberSurround()
    Box(modifier.background(surround), contentAlignment = Alignment.Center) {
        // Held down: the frame as it went into the engine, before any film.
        val image = if (holding && !splitCompare && ui.before != null) ui.before else ui.image
        val version = if (holding && !splitCompare && ui.before != null) -1L else ui.imageVersion
        if (image != null) {
            val bitmap = remember(image, version) { image.asImageBitmap() }
            val gestures = Modifier
                    .fillMaxSize()
                    .then(
                        if (!cropMode) Modifier
                            .pointerInput(splitCompare) {
                                detectTapGestures(
                                    onTap = { toggle() },
                                    onDoubleTap = { scale = 1f; offset = Offset.Zero },
                                    onLongPress = {
                                        if (!splitCompare) {
                                            holding = true
                                            Feedback.play(view, Cue.LongPress)
                                        }
                                    },
                                    onPress = {
                                        tryAwaitRelease()
                                        holding = false
                                    },
                                )
                            }
                            .pointerInput(Unit) {
                                detectTransformGestures { centroid, pan, zoom, _ ->
                                    // Keep the point under the fingers fixed, and the image on screen.
                                    val next = (scale * zoom).coerceIn(1f, 8f)
                                    val q = centroid - Offset(size.width / 2f, size.height / 2f)
                                    var o = q + pan - (q - offset) * (next / scale)
                                    val maxX = size.width * (next - 1f) / 2f
                                    val maxY = size.height * (next - 1f) / 2f
                                    o = Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
                                    scale = next
                                    offset = if (next == 1f) Offset.Zero else o
                                }
                            }
                        else Modifier
                    )
                    // Lambda form: read in the draw phase, so a pinch frame does not recompose.
                    .graphicsLayer {
                        scaleX = scale; scaleY = scale
                        translationX = offset.x; translationY = offset.y
                    }
            // When comparing with border enabled, original and print must align pixel-perfect.
            // Pass the real frame to maintain identical photo positioning, but suppress decoration.
            val frame = ui.edit.frame
            val showFrameDecoration = !(holding && ui.before != null)
            val caption = remember(ui.exif, ui.edit.film, ui.catalog) {
                Caption.of(ui.exif, ui.catalog.film(ui.edit.film)?.label ?: "")
            }
            // A new look crosses over from the old print; a dial's renders, finer tiers and the
            // held original swap instantly, so live feedback is never delayed by an animation.
            var shownEdit by remember(ui.previewSource) { mutableStateOf(ui.edit) }
            var back by remember(ui.previewSource) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
            var backVersion by remember(ui.previewSource) { mutableLongStateOf(0L) }
            var front by remember(ui.previewSource) { mutableStateOf(bitmap) }
            var frontVersion by remember(ui.previewSource) { mutableLongStateOf(version) }
            val fade = remember(ui.previewSource) { androidx.compose.animation.core.Animatable(1f) }
            var swapSeed by remember { mutableFloatStateOf(0.37f) }
            var swapToken by remember(ui.previewSource) { mutableIntStateOf(0) }
            var nextSwap by remember(ui.previewSource) { mutableIntStateOf(0) }
            LaunchedEffect(bitmap, version) {
                if (bitmap === front && version == frontVersion) return@LaunchedEffect
                if (holding || sliderDragging()) {
                    shownEdit = ui.edit
                    back = null
                    front = bitmap
                    frontVersion = version
                    swapToken = 0
                    fade.snapTo(1f)
                    return@LaunchedEffect
                }
                if (ui.edit != shownEdit) {
                    val under = front
                    val underVersion = frontVersion
                    shownEdit = ui.edit
                    back = under
                    backVersion = underVersion
                    front = bitmap
                    frontVersion = version
                    swapSeed = (swapSeed + 0.618f) % 10f
                    fade.snapTo(0f)
                    swapToken = ++nextSwap
                } else {
                    // Finer tier ("preview" 3400px arriving ~150ms after "live") or look repack
                    // for the same edit: upgrade `front` in-place so the 560ms chemical sweep
                    // sharpens mid-flight instead of cancelling early.
                    front = bitmap
                    frontVersion = version
                    if (back == null) fade.snapTo(1f)
                }
            }
            LaunchedEffect(swapToken) {
                val token = swapToken
                if (token == 0) return@LaunchedEffect
                fade.snapTo(0f)
                // The new look comes up through the old as the site's opening print does (FilmDevelop.swapEffect),
                // about 0.56 s; below API 33 a 110 ms cross-fade. With animations off it is a cut either way.
                val developing = android.os.Build.VERSION.SDK_INT >= 33
                try {
                    if (developing) fade.animateTo(1f, androidx.compose.animation.core.tween(560, easing = androidx.compose.animation.core.LinearOutSlowInEasing))
                    else fade.animateTo(1f, Motion.fastEffects())
                } finally {
                    if (swapToken == token) back = null
                }
            }
            Box(gestures) {
                val under = back
                if (under != null) {
                    FramedImage(under, frame, caption, showFrameDecoration, Modifier.fillMaxSize(), imageVersion = backVersion)
                    FramedImage(front, frame, caption, showFrameDecoration, Modifier.fillMaxSize().graphicsLayer {
                        val effect = FilmDevelop.swapEffect(size, fade.value, swapSeed)
                        if (effect != null) renderEffect = effect else alpha = fade.value
                    }, imageVersion = frontVersion)
                } else {
                    FramedImage(bitmap, frame, caption, showFrameDecoration, Modifier.fillMaxSize(), imageVersion = version)
                }
                if (splitCompare && ui.before != null && !cropMode) {
                    val beforeBmp = remember(ui.before) { ui.before.asImageBitmap() }
                    FramedImage(
                        beforeBmp, frame, caption, false,
                        Modifier.fillMaxSize().drawWithContent {
                            clipRect(left = 0f, top = 0f, right = size.width * splitPos, bottom = size.height) {
                                this@drawWithContent.drawContent()
                            }
                        },
                        imageVersion = -1L,
                    )
                    SplitCompareHandle(
                        fraction = splitPos,
                        onDrag = { splitPos = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (!holding && cropMode) {
                    CropGuideOverlay(
                        ui = ui,
                        modifier = Modifier.fillMaxSize(),
                        onEdit = onCropEdit,
                        onInteracting = onCropInteracting,
                    )
                }
                if (!holding && !cropMode && !splitCompare) MaskOverlay(ui, Modifier.fillMaxSize())   // edit-effects: mask handles and brush (MaskPanel.kt)
            }
        } else if (ui.ready && !ui.hasImage) {
            Aura(Modifier.matchParentSize(), strength = 0.8f)
            EmptyState(onPick = onOpen, onLightTable = onLightTable, onSample = onSample, onHalfPair = onHalfPair)
        }
        // Shown only after 400 ms, so quick drag renders never flicker a bar.
        val showProgress by androidx.compose.runtime.produceState(false, ui.rendering) {
            value = false
            if (ui.rendering) { kotlinx.coroutines.delay(400); value = true }
        }
        if (showProgress) {
            // ui2_reactbits.md 8.2: next to the photo only a neutral line, never the coloured AuraBar.
            WorkLine(Modifier.align(Alignment.TopCenter))
        }
        // Histogram of what is on screen (the print, or the original while held).
        if (image != null) {
            var showHistogram by remember { mutableStateOf(false) }
            val histogram by androidx.compose.runtime.produceState<Histogram?>(null, image, version, showHistogram) {
                value = if (showHistogram)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Histogram.of(image) }
                else null
            }
            Column(Modifier.align(Alignment.TopStart).padding(8.dp).chrome(chrome)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OverlayChip(if (showHistogram) tr("隐藏直方图") else tr("直方图"), on = showHistogram) { showHistogram = !showHistogram }
                    OverlayChip(if (ui.loadingDetail) tr("渲染中…") else "1:1",
                        enabled = !ui.loadingDetail && ui.imageTier.isNotEmpty(), onClick = onDetail)
                    if (ui.before != null && !cropMode) {
                        OverlayChip(tr("对比"), on = splitCompare) { splitCompare = !splitCompare }
                    }
                    // ui2_icecream.md 6.9: zoomed in, a visible way back besides the double tap.
                    if (scale != 1f || offset != Offset.Zero) OverlayChip(tr("适应")) { scale = 1f; offset = Offset.Zero }
                    UpdateEntry(onPhoto = true)
                }
                Spacer(Modifier.height(6.dp))
                histogram?.let { h ->
                    // Grey luminance only: no colour over the photo while judging it (UI2.md 1.1).
                    MonoHistogram(h, Modifier.width(160.dp).height(80.dp)
                        .clip(Corners.s).background(Color.Black.copy(alpha = 0.5f)))
                    if (h.clippedLow > 0.005f || h.clippedHigh > 0.005f) {
                        Text(
                            String.format(Locale.ROOT, tr("暗部溢出 %.1f%% · 高光溢出 %.1f%%"), h.clippedLow * 100, h.clippedHigh * 100),
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
        if (ui.image != null && holding && ui.before != null) {
            Text(
                tr("原图"),
                color = Color.White.copy(alpha = 0.75f),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).chrome(chrome)
                    .clip(Corners.s).background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * The photo's histogram as one grey luminance curve (ui2_snapseed.md 10): the
 * RGB curves in Histogram.kt paint red, green and blue next to the print being
 * judged. Square-root scale like HistogramView; clipping is a white tick at the
 * edge, as tall as the clipped share x10.
 */
@Composable
private fun MonoHistogram(h: Histogram, modifier: Modifier) {
    androidx.compose.foundation.Canvas(modifier) {
        val scale = kotlin.math.sqrt(maxOf(1, h.y.max()).toFloat())
        val bw = size.width / Histogram.BINS
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(0f, size.height)
            for (i in h.y.indices) {
                val top = size.height * (1f - kotlin.math.sqrt(h.y[i].toFloat()) / scale)
                lineTo(i * bw, top); lineTo((i + 1) * bw, top)
            }
            lineTo(size.width, size.height); close()
        }
        // Backlit grey under smoked glass: a soft glow, then the counts.
        drawPath(path, Color.White.copy(alpha = 0.1f), style = androidx.compose.ui.graphics.drawscope.Stroke(4.dp.toPx()))
        drawPath(path, Color(0xFFF0ECE4).copy(alpha = 0.72f))
        drawWindowGlass(8.dp.toPx())
        fun tick(x: Float, share: Float) {
            if (share <= 0.001f) return
            val hgt = size.height * minOf(1f, share * 10)
            drawRect(Color.White, androidx.compose.ui.geometry.Offset(x, size.height - hgt),
                androidx.compose.ui.geometry.Size(3f, hgt))
        }
        tick(0f, h.clippedLow); tick(size.width - 3f, h.clippedHigh)
    }
}

/**
 * A pill over the photo: a dark scrim so it reads on a white sky as well as
 * a black one; "on" is shown by fill and a near-white label, not colour alone.
 * Pressed it shrinks to 0.96 (UI.md 1, 按钮按下).
 */
@Composable
private fun OverlayChip(text: String, on: Boolean = false, enabled: Boolean = true,
                        lead: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        if (pressed) 0.96f else 1f, Motion.fastSpatial(), label = "chip")
    // 36 dp to see, 48 dp to touch: the clickable is the taller box, the block sits in its middle.
    Box(
        Modifier.heightIn(min = 48.dp)
            .clickable(enabled = enabled, interactionSource = press, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 36.dp).graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(Corners.s)   // photo overlays: 8 dp blocks, not pills (ui_ai_flavor_audit 8)
                .background(if (on) Palette.PanelHighest.copy(alpha = 0.9f) else Color.Black.copy(alpha = 0.45f))
                .indication(press, androidx.compose.material3.ripple())
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            lead?.invoke()
            Text(text, style = MaterialTheme.typography.labelLarge, color = when {
                !enabled -> Color.White.copy(alpha = 0.4f)
                on -> Palette.Accent
                else -> Color.White.copy(alpha = 0.9f)
            })
        }
    }
}

/** What the update entry says: 有新版本 (Available), 可安装 (Ready, verified and downloaded), or nothing. */
private fun updateWaiting(s: Updater.State): String? = when (s) {
    is Updater.State.Available -> tr("有新版本")
    is Updater.State.Ready -> tr("可安装")
    else -> null
}

/**
 * The update entry: shown while Updater.state is Available or Ready, whatever happened to the sheet;
 * a tap opens the existing sheet (Updater.show) and nothing else -- no check, no download, no install.
 * Over the photo it is an overlay chip; in the empty editor's bar a quiet block of the same shape.
 * The dot is the safelight amber of the edge print, the one warm mark that says something is waiting.
 */
@Composable
internal fun UpdateEntry(onPhoto: Boolean) {
    val state by Updater.state.collectAsState()
    val text = updateWaiting(state) ?: return
    val view = androidx.compose.ui.platform.LocalView.current
    val dot: @Composable () -> Unit = {
        Box(Modifier.size(6.dp).background(Palette.Index, androidx.compose.foundation.shape.CircleShape))
        Spacer(Modifier.width(8.dp))
    }
    val open = { Feedback.play(view, Cue.Tab); Updater.show() }
    if (onPhoto) OverlayChip(text, lead = dot, onClick = open)
    else Box(
        Modifier.heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = open)
            .semantics { contentDescription = tr("{0}，打开更新", text) },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 36.dp).clip(Corners.s).background(Palette.PanelHigh).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            dot()
            Text(text, style = MaterialTheme.typography.labelLarge, color = Palette.OnSurface)
        }
    }
}

@Composable
private fun BusyOverlay(text: String) {
    // The Gemini-style glow (Aura.kt) over a dark scrim: engine start, opening
    // and decoding all wait on this, with nothing to judge colour against yet.
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Aura(Modifier.matchParentSize(), strength = 0.9f, ground = Palette.Background.copy(alpha = 0.92f))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = Palette.OnSurface.copy(alpha = 0.8f), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Controls(
    ui: UiState, vm: EditorViewModel, save: @Composable () -> Unit,
    open: Boolean, onOpen: (Boolean) -> Unit, modifier: Modifier,
    preview: suspend (Edit) -> android.graphics.Bitmap?,
    onOpenSettings: () -> Unit = {},
    onPickSecondHalf: () -> Unit = {},
) {
    // Held by the screen (ChangesSheet.kt), so 修改记录 can open an entry at its step.
    val nav = LocalEditorNav.current
    var tab by nav::tab
    var step by nav::step
    val e = ui.edit
    val enabled = ui.hasImage && !ui.exporting
    val workbenchPage = if (nav.workbench) -1 else tab
    Surface(modifier, tonalElevation = 2.dp) {
        Column {
            // Pages slide in the direction of travel and fade; the panel height is
            // fixed, so the photo above never moves.
            Box(Modifier.weight(1f).clipToBounds()) {
            androidx.compose.animation.AnimatedContent(
                targetState = workbenchPage,
                transitionSpec = { directionalSwap(targetState > initialState) },
                label = "tab",
            ) { page ->
            // This page is the AnimatedVisibilityScope shared frames read (LocalNavScope).
            androidx.compose.runtime.CompositionLocalProvider(LocalNavScope provides this) {
            Column(
                // UI2.md 7.2 point 1: rows 12 dp apart, groups 20; no dividers.
                Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(RowGap),
            ) {
                    when (page) {
                        -1 -> {
                            DarkroomWorkbenchPanel(
                                ui = ui,
                                vm = vm,
                                enabled = enabled,
                                preview = preview,
                                onOpenSettings = onOpenSettings,
                                onClose = { nav.workbench = false },
                            )
                        }
                        0 -> {
                            PanelHeader(
                                title = tr("风格"),
                                summary = if (e.noFilm) tr("原图") else ui.catalog.film(e.film)?.label.orEmpty(),
                                action = if (assistantBuildAllowed) ({
                                    QuietButton(tr("暗房助手"), enabled) {
                                        onOpen(true)
                                        nav.workbench = true
                                    }
                                }) else null,
                            )
                        StyleStrip(ui, enabled, onEdit = vm::update, onNone = vm::clearStyle, preview = preview) { vm.applyStyle(it) }
                        LaunchedEffect(Unit) { vm.loadPresets() }
                        if (ui.presets.isNotEmpty()) PresetRow(ui, vm, enabled)
                        }
                        1 -> {
                            // A dot on each step that differs from what a new photo opens on (Edit.NONE, 无):
                            // a film chosen, a paper chosen, exposure moved, or the film's effects on or tuned.
                            val d = Edit()
                            val positive = ui.catalog.film(e.film)?.positive == true
                            val stepEdited = listOf(
                                !e.noFilm || e.filmFormatMm != d.filmFormatMm || e.negativeScan,
                                !e.noFilm && !e.paperNone(positive),
                                !e.autoExposure || e.exposureEv != 0.0 || !e.sceneCurve.isIdentity || e.printExposure != 1.0 || e.yShift != 0.0 || e.mShift != 0.0,
                                !e.effectsNone || e.scatterAmount != d.scatterAmount || e.couplersAmount != d.couplersAmount ||
                                    e.grainLayered != d.grainLayered || e.grainArea != d.grainArea || e.unsharpSigma != d.unsharpSigma ||
                                    e.extraEffectsTuned(d),
                            )
                            // The panel head names the pair being developed (ui2_derivatives.md).
                            PanelHeader(
                                title = tr("胶片"),
                                // Collapsed state at a glance (upstream SectionHeader): film · paper · exposure.
                                summary = listOfNotNull(
                                    if (e.negativeScan) tr("底片反转") else null,
                                    if (e.noFilm) tr("无胶卷") else ui.catalog.film(e.film)?.label,
                                    if (e.noFilm) null else if (e.scanFilm) tr("直接扫描") else if (e.digitalIntermediate) tr("数字中间片") else ui.catalog.paper(e.paper)?.label,
                                    if (e.exposureEv != 0.0) String.format(java.util.Locale.ROOT, "%+.1f EV", e.exposureEv) else null,
                                ).joinToString(" · "),
                            )
                            DevelopSteps(step, stepEdited, enabled) { step = it }
                            if (e.noFilm && ui.source?.kind == "raw") {
                                GroupLabel(tr("RAW 显影"))
                                Segmented(options = listOf(tr("线性显示"), tr("标准显色（实验）")),
                                    selected = if (e.rawDevelopment == RawDevelopmentMode.NEUTRAL) 0 else 1,
                                    enabled = enabled) { i ->
                                    vm.update(e.copy(rawDevelopment = if (i == 0) RawDevelopmentMode.NEUTRAL else RawDevelopmentMode.STANDARD_V1))
                                }
                                if (e.rawDevelopment == RawDevelopmentMode.STANDARD_V1) {
                                    SwitchRow(tr("RAW 自动曝光"), e.rawAutoExposure, enabled) { vm.update(e.copy(rawAutoExposure = it)) }
                                    LabeledSlider(tr("RAW 曝光"), e.rawExposureEv, -8.0, 8.0, 0.0, enabled, "%+.2f EV", onDrag = vm::setInteracting) {
                                        vm.update(e.copy(rawExposureEv = it))
                                    }
                                    TextButton(enabled = enabled, onClick = {
                                        vm.update(e.copy(rawDevelopment = RawDevelopmentMode.NEUTRAL, rawAutoExposure = true, rawExposureEv = 0.0))
                                    }) { Text(tr("重置 RAW 显影")) }
                                }
                            }
                            // 胶片「无」: the steps after the film have nothing to develop; they keep their settings.
                            val enabled = enabled && !(e.noFilm && step > 0)
                            if (e.noFilm && step > 0) FoldHint(tr("没有选胶卷，这一步不起作用。"))
                            when (step) {
                                0 -> {
                                FilmStrip(ui, enabled, onNone = vm::pickNoFilm, preview = preview) { vm.pickFilm(it) }
                                SwitchRow(tr("底片翻拍反转"), e.negativeScan, enabled) { on ->
                                    if (on && !e.noFilm) {
                                        vm.update(e.copy(negativeScan = true, noFilm = true))
                                        vm.showMessage(tr("已切换为中性底片反转，如需叠加相纸可再选胶卷"))
                                    } else {
                                        vm.update(e.copy(negativeScan = on))
                                    }
                                }
                                if (e.negativeScan) {
                                    Segmented(
                                        options = listOf(tr("彩色负片去橙罩"), tr("黑白底片反转")),
                                        selected = if (e.negativeScanMode == NegativeScanMode.COLOR_C41) 0 else 1,
                                        enabled = enabled,
                                    ) { idx ->
                                        vm.update(e.copy(negativeScanMode = if (idx == 0) NegativeScanMode.COLOR_C41 else NegativeScanMode.BW))
                                    }
                                    GroupLabel(tr("反转反差"))
                                    val negContrasts = listOf(
                                        tr("柔和") to 0.85,
                                        tr("标准") to 1.00,
                                        tr("通透") to 1.15,
                                        tr("高反差") to 1.35,
                                    )
                                    Segmented(
                                        options = negContrasts.map { it.first },
                                        selected = negContrasts.indexOfFirst { kotlin.math.abs(e.negativeScanContrast - it.second) < 0.05 }.coerceAtLeast(1),
                                        enabled = enabled,
                                    ) { idx ->
                                        vm.update(e.copy(negativeScanContrast = negContrasts[idx].second))
                                    }
                                    Hint(tr("自动采样片基最低密度去除 C-41 橙色色罩，长按画布可对比原始底片。"))
                                }
                                GroupLabel(tr("画幅"))
                                // One set, one track (UI2.md 7.2 point 8); a size not in the list selects nothing.
                                Segmented(
                                    options = FORMATS.map { it.first },
                                    selected = FORMATS.indexOfFirst { kotlin.math.abs(e.filmFormatMm - it.second) < 0.5 },
                                    enabled = enabled,
                                ) { i -> vm.update(e.copy(filmFormatMm = FORMATS[i].second)) }
                                    NextStep(tr("相纸")) { step = 1 }
                                }
                                1 -> {
                                PaperStrip(ui, enabled, preview = preview) { vm.update(it) }
                                    NextStep(tr("曝光")) { step = 2 }
                                }
                                2 -> {
                                    val d = Edit()
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Spacer(Modifier.weight(1f))
                                    StepReset(enabled, what = tr("曝光"), changed = !e.autoExposure || e.exposureEv != 0.0 || e.printExposure != 1.0 ||
                                        e.yShift != 0.0 || e.mShift != 0.0 || !e.sceneCurve.isIdentity) {
                                        vm.update(e.copy(autoExposure = d.autoExposure, exposureEv = d.exposureEv,
                                            sceneCurve = SceneCurve.IDENTITY,
                                            printExposure = d.printExposure, yShift = d.yShift, mShift = d.mShift))
                                    }
                                    }
                                LabeledSlider(tr("曝光补偿"), e.exposureEv, -4.0, 4.0, 0.0, enabled, "%+.1f EV", onDrag = vm::setInteracting) {
                                    vm.update(e.copy(exposureEv = it))
                                }
                                LabeledSlider(tr("冲印曝光"), e.printExposure, 0.2, 3.0, 1.0, enabled, "×%.2f", onDrag = vm::setInteracting) {
                                    vm.update(e.copy(printExposure = it))
                                }
                                SwitchRow(tr("自动测光"), e.autoExposure, enabled) { vm.update(e.copy(autoExposure = it)) }
                                if (!e.noFilm) {
                                    GroupLabel(tr("胶片前曲线"))
                                    CurveEditor(e.sceneCurve.display, null, enabled,
                                        includeLuma = true, editable = !e.sceneCurve.isSampled,
                                        onDrag = vm::setInteracting) { curves ->
                                        vm.update(e.copy(sceneCurve = SceneCurve.fromControls(curves)))
                                    }
                                    if (!e.sceneCurve.isIdentity) TextButton(enabled = enabled,
                                        onClick = { vm.update(e.copy(sceneCurve = SceneCurve.IDENTITY)) }) {
                                        Text(if (e.sceneCurve.isSampled) tr("重置采样曲线并开始编辑") else tr("重置所有通道"))
                                    }
                                }
                                // UI2.md 2.3 ③: the colour filters and the RAW white balance behind 更多参数.
                                val expandAll = rememberExpandAll()
                                var moreExposure by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(expandAll) }
                                MoreRow(open = moreExposure, edited = e.yShift != 0.0 || e.mShift != 0.0 ||
                                    (ui.source?.wbK ?: 0.0) > 0) { moreExposure = !moreExposure }
                                Expandable(moreExposure, verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(RowGap)) {
                                    LabeledSlider(tr("冷暖"), e.yShift, -1.0, 1.0, 0.0, enabled && !e.scanFilm, "%+.2f", onDrag = vm::setInteracting,
                                        ends = tr("偏黄") to tr("偏蓝"), tint = DialTints.warmCool) {
                                        vm.update(e.copy(yShift = it))
                                    }
                                    // Upstream measured it through the engine (EnlargerSection.swift): more
                                    // magenta filtration is a greener print, so the ends read the other way.
                                    LabeledSlider(tr("色调"), e.mShift, -1.0, 1.0, 0.0, enabled && !e.scanFilm, "%+.2f", onDrag = vm::setInteracting,
                                        ends = tr("偏品红") to tr("偏绿"), tint = DialTints.magentaGreen) {
                                        vm.update(e.copy(mShift = it))
                                    }
                                    // A control that cannot be used says why (ui2_derivatives.md 10).
                                    if (e.scanFilm) Hint(tr("直接扫描没有放大机滤镜。"))
                                    ui.source?.takeIf { it.kind == "raw" && it.asShotK > 0 }?.let { s ->
                                        WhiteBalance(s, ui.hasImage && !ui.exporting) { k, t -> vm.setWhiteBalance(k, t) }
                                    }
                                }
                                    NextStep(tr("效果")) { step = 3 }
                                }
                                else -> {
                                    val d = Edit()
                                    val fx = d.copy(film = e.film, paper = e.paper)
                                    fun Edit.effects() = listOf(grainActive, grainAmount, grainArea, grainLayered, halationActive,
                                        halationAmount, scatterAmount, glareActive, glareAmount, unsharpAmount, unsharpSigma, couplersAmount)
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Spacer(Modifier.weight(1f))
                                    StepReset(enabled, what = tr("效果"), changed = e.effects() != fx.effects() || e.extraEffectsTuned(d)) {
                                        vm.update(e.copy(grainActive = d.grainActive, grainAmount = d.grainAmount, grainArea = d.grainArea,
                                            grainLayered = d.grainLayered, halationActive = d.halationActive, halationAmount = d.halationAmount,
                                            scatterAmount = d.scatterAmount, glareActive = d.glareActive, glareAmount = d.glareAmount,
                                            unsharpAmount = d.unsharpAmount, unsharpSigma = d.unsharpSigma, couplersAmount = d.couplersAmount)
                                            .withExtraEffectsReset(d))
                                    }
                                    }
                                    // 无 first (tools/work/no_film_research.md 4): no grain, halation, glare or sharpening.
                                    Segmented(options = listOf(tr("无"), tr("胶片自带")), selected = if (e.effectsNone) 0 else 1, enabled = enabled) { i ->
                                        vm.update(if (i == 0) e.withoutEffects() else e.copy(grainActive = true, halationActive = true,
                                            glareActive = true, unsharpAmount = if (e.unsharpAmount == 0.0) Edit.SCAN_UNSHARP else e.unsharpAmount))
                                    }
                                EffectsSection(e, enabled, onDrag = vm::setInteracting) { vm.update(it) }
                                DustSection(e.look, enabled, onDrag = vm::setInteracting) { vm.update(e.copy(look = it)) }   // edit-effects: 灰尘 (MaskPanel.kt)
                                }
                            }
                        }
                        2 -> {
                            // The assistant takes the controls' place for a moment: a short rise and fade
                            // (about 200 ms), the panel and the photo above it staying where they are.
                            val assistant = LocalAssistant.current.takeIf { assistantBuildAllowed }
                            androidx.compose.animation.AnimatedContent(
                                targetState = assistant != null && nav.assistant,
                                transitionSpec = {
                                    (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200, delayMillis = 40)) +
                                        androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(220)) { it / 24 }) togetherWith
                                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160))
                                },
                                label = "assistant",
                            ) { open ->
                                Column(verticalArrangement = Arrangement.spacedBy(RowGap)) {
                                    if (open && assistant != null) AssistantPanel(assistant, enabled) { nav.assistant = false }
                                    else AdjustPage(ui, vm, enabled)
                                }
                            }
                        }
                        3 -> {
                            val src = ui.source
                            // UI2.md 7.2 point 2: the head says which border is on and offers to take it off.
                            val border = Borders.byId(e.borderId)
                            PanelHeader(
                                title = tr("边框"),
                                summary = listOfNotNull(
                                    border?.takeIf { it.id != "none" }?.label ?: tr("无边框"),
                                    if (e.filmEdge) tr("片边") else null,
                                    if (e.frame.perf != null) tr("齿孔") else null,
                                    if (e.dateImprint) tr("日期") else null,
                                ).joinToString(" · "),
                            )
                        BorderPicker(e.borderId, enabled && src != null, noFilm = e.noFilm, photo = borderPhoto(ui)) { p ->
                            if (src != null) {
                                if (p.id == "edge_half_pair" && !e.edgePair) {
                                    onPickSecondHalf()
                                } else {
                                    val baseEdit = if (e.noFilm && (p.edge != null || p.date != null)) {
                                        vm.showMessage(tr("已自动装入胶卷以冲印片边，可在「胶片」随时更换"))
                                        vm.ensureFilmReady(e)
                                    } else e
                                    vm.update(Edit.withBorder(baseEdit, p, src.width, src.height).withCropMasksFrom(e, src.width, src.height))
                                }
                            }
                        }
                        Borders.byId(e.borderId)?.let { p ->
                            Hint(p.hint)
                        }
                        if (e.edgePair || ui.hasDiptychSources) {
                            GroupLabel(tr("半格双联构图"))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (ui.hasDiptychSources) {
                                    TonalButton(tr("左右/上下互换"), enabled = enabled, modifier = Modifier.weight(1f)) {
                                        vm.swapHalfFrameOrder()
                                    }
                                    TonalButton(tr("切换横竖排"), enabled = enabled, modifier = Modifier.weight(1f)) {
                                        vm.cycleHalfFrameOrientation()
                                    }
                                }
                                TonalButton(tr("换第二张"), enabled = enabled, modifier = Modifier.weight(1f)) {
                                    onPickSecondHalf()
                                }
                            }
                            if (ui.hasDiptychSources) {
                                QuietButton(tr("退出半格双拼（保留第一张）"), enabled = enabled) {
                                    vm.exitHalfFrameDiptych()
                                }
                            }
                            if (e.edgePair && e.dateImprint) {
                                androidx.compose.material3.OutlinedTextField(
                                    colors = windowFieldColors(),
                                    value = e.dateTextB,
                                    onValueChange = { vm.update(e.copy(dateTextB = it.take(18))) },
                                    singleLine = true,
                                    enabled = enabled,
                                    modifier = Modifier.fillMaxWidth().windowField(),
                                    label = { Text(tr("第二格日期（如 '26 5 16）")) },
                                )
                            }
                        } else if (src != null) {
                            TonalButton(tr("拼入第二张照片（半格双联）"), enabled = enabled) {
                                onPickSecondHalf()
                            }
                        }
                        // Sprocket strips only: any photo, any film, no crop, nothing re-developed.
                        val perf = e.frame.perf
                        SwitchRow(tr("只加齿孔"), perf != null, enabled && !e.filmEdge,
                            reason = if (enabled && e.filmEdge) tr("胶片边框已经带齿孔；关掉胶片边框才能单独加。") else "") { on ->
                            vm.update(e.copy(frame = e.frame.copy(perf = if (on) Perforation() else null)))
                        }
                        if (perf != null) {
                            fun setPerf(p: Perforation) = vm.update(e.copy(frame = e.frame.copy(perf = p)))
                            // Two separate either-or sets, each in its own track (UI2.md 7.2 point 8).
                            val wheres = listOf("both" to tr("上下"), "top" to tr("只上"), "bottom" to tr("只下"))
                            Segmented(wheres.map { it.second }, wheres.indexOfFirst { it.first == perf.where }, enabled) { i ->
                                setPerf(perf.copy(where = wheres[i].first))
                            }
                            val shapes = listOf("ks" to tr("方孔 KS"), "bh" to tr("圆孔 BH"))
                            Segmented(shapes.map { it.second }, shapes.indexOfFirst { it.first == perf.shape }, enabled) { i ->
                                setPerf(perf.copy(shape = shapes[i].first))
                            }
                            GroupLabel(tr("片基颜色"))
                            PillRow {
                                for ((c, label) in Perforation.BASES) {
                                    SelectPill(selected = perf.base == c,
                                        onClick = { setPerf(perf.copy(base = c, holes = Perforation.holesFor(c))) },
                                        label = { Text(label) }, enabled = enabled)
                                }
                            }
                            SwitchRow(tr("片基字"), perf.edgeText, enabled) { setPerf(perf.copy(edgeText = it)) }
                            androidx.compose.material3.OutlinedTextField(colors = windowFieldColors(), value = perf.text, onValueChange = { setPerf(perf.copy(text = it.take(32))) },
                                singleLine = true, enabled = enabled && perf.edgeText, modifier = Modifier.fillMaxWidth().windowField(),
                                label = { Text(tr("片基文字（留空用胶片名）")) },
                            )
                            SwitchRow(tr("帧号"), perf.numbers, enabled && perf.edgeText,
                                reason = if (enabled && !perf.edgeText) tr("片基字打开后才印文字和帧号。") else "") { setPerf(perf.copy(numbers = it)) }
                        }
                        if (e.filmEdge) {
                            GroupLabel(tr("片边"))
                            val modes = listOf("strip" to tr("整条底片"), "filed" to tr("锉边"))
                            Segmented(modes.map { it.second }, modes.indexOfFirst { it.first == e.edgeMode }, enabled) { i ->
                                vm.update(e.copy(edgeMode = modes[i].first))
                            }
                            val holes = listOf("white" to tr("扫描 · 白孔"), "black" to tr("相纸 · 黑孔"))
                            Segmented(holes.map { it.second }, holes.indexOfFirst { it.first == e.edgeHoles }, enabled) { i ->
                                vm.update(e.copy(edgeHoles = holes[i].first))
                            }
                            LabeledSlider(tr("边缘雾化"), e.edgeFog, 0.0, 3.0, 1.0, enabled, "%.1f", onDrag = vm::setInteracting) {
                                vm.update(e.copy(edgeFog = it))
                            }
                            LabeledSlider(tr("片轴漏光"), e.edgeLeaks, 0.0, 3.0, 0.0, enabled, "%.1f", onDrag = vm::setInteracting) {
                                vm.update(e.copy(edgeLeaks = it))
                            }
                            // Upstream's gate families and carriers (overscan.cpp accepts exactly these).
                            GroupLabel(tr("片门"))
                            PillRow {
                                for ((v, label) in listOf("auto" to tr("随机"), "square" to tr("直角"), "rounded" to tr("圆角"), "eared" to tr("耳朵"),
                                    "shouldered" to tr("肩形"), "kicked" to tr("斜角"))) {
                                    SelectPill(selected = e.edgeGate == v, onClick = { vm.update(e.copy(edgeGate = v)) },
                                        label = { Text(label) }, enabled = enabled)
                                }
                            }
                            GroupLabel(tr("片夹"))
                            PillRow {
                                for ((v, label) in listOf("none" to tr("无"), "black" to tr("黑色片夹"), "open" to tr("开口片夹"))) {
                                    SelectPill(selected = e.edgeCarrier == v, onClick = { vm.update(e.copy(edgeCarrier = v)) },
                                        label = { Text(label) }, enabled = enabled)
                                }
                            }
                            SwitchRow(tr("使用真实片名"), e.edgeRealName, enabled) { vm.update(e.copy(edgeRealName = it)) }
                            if (e.edgeRealName && e.edgeText.isNotBlank()) {
                                Hint(tr("片边印字：{0}", e.edgeText))
                            }
                            LabeledSlider(tr("画幅编号"), e.edgeFrameNumber.toDouble(), 0.0, 99.0, 0.0, enabled, "%.0f", onDrag = vm::setInteracting) {
                                vm.update(e.copy(edgeFrameNumber = Math.round(it).toInt().coerceIn(0, 99)))
                            }
                            Hint(tr("0 为随机编号。"))
                            TonalButton(tr("重新抽取片门和漏光"), enabled = enabled) {
                                // New "camera" and "this frame": gate centring, weave and leak positions re-drawn.
                                val r = java.util.Random()
                                vm.update(e.copy(edgeCameraSeed = 1 + r.nextInt(Int.MAX_VALUE - 1),
                                    edgeFrameSeed = 1 + r.nextInt(Int.MAX_VALUE - 1)))
                            }
                        }
                        if (!e.frame.isNone) {
                            GroupLabel(tr("相纸"))
                            // 48 dp targets around 30 dp swatches; the chosen one wears the card's ring (UI2.md 1.2).
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (c in FrameSpec.PAPERS) {
                                    val on = e.frame.paper == c
                                    Box(
                                        Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.RadioButton) {
                                                vm.update(e.copy(frame = e.frame.copy(paper = c)))
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(Modifier.size(42.dp).border(2.dp, if (on) Palette.Accent else Color.Transparent,
                                            androidx.compose.foundation.shape.CircleShape))
                                        Box(Modifier.size(30.dp).background(Color(c), androidx.compose.foundation.shape.CircleShape)
                                            .border(1.dp, Palette.Outline, androidx.compose.foundation.shape.CircleShape))
                                    }
                                }
                            }
                            // A data bar has only a bottom band; every other card scales as a whole.
                            val bar = e.frame.side == 0f && e.frame.top == 0f
                            val cur = if (bar) e.frame.bottom else maxOf(e.frame.side, e.frame.top)
                            val presetFrame = Borders.byId(e.borderId)?.frame
                            val def = presetFrame?.let { if (bar) it.bottom else maxOf(it.side, it.top) } ?: cur
                            LabeledSlider(tr("边宽"), cur.toDouble(), 0.01, 0.3, def.toDouble(), enabled, "%.2f", onDrag = vm::setInteracting) { v ->
                                val f = e.frame
                                val next = if (bar) f.copy(bottom = v.toFloat()) else {
                                    val r = (v / cur.coerceAtLeast(0.001f)).toFloat()
                                    f.copy(side = f.side * r, top = f.top * r, bottom = f.bottom * r)
                                }
                                vm.update(e.copy(frame = next))
                            }
                            SwitchRow(tr("参数文字"), e.frame.caption, enabled) { vm.update(e.copy(frame = e.frame.copy(caption = it))) }
                            BrandPanel(ui, vm, enabled)
                            if (e.frame.sign) {
                                androidx.compose.material3.OutlinedTextField(colors = windowFieldColors(), value = e.frame.signText,
                                    onValueChange = { vm.update(e.copy(frame = e.frame.copy(signText = it.take(40)))) },
                                    singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth().windowField(),
                                    label = { Text(tr("签名")) },
                                )
                            }
                        }
                        // v0.5: Turning on 胶片边框 or 日期戳 while 胶片「无」 automatically mounts a film stock instead of greying out.
                        SwitchRow(tr("胶片边框"), e.filmEdge, enabled && src != null) { on ->
                            if (src != null) {
                                val baseEdit = if (on && e.noFilm) {
                                    vm.showMessage(tr("已自动装入胶卷以冲印片边，可在「胶片」随时更换"))
                                    vm.ensureFilmReady(e)
                                } else e
                                vm.update(Edit.withFilmEdge(baseEdit, src.width, src.height, on).let {
                                    if (!on && Borders.byId(e.borderId)?.edge != null && e.frame.isNone) it.copy(borderId = "none") else it
                                }.let {
                                    // An instant card crops to its own shape, which the gate would cut (UI.md E.3.1).
                                    if (on && (Borders.byId(e.borderId)?.crop ?: 0.0) > 0.0) it.copy(frame = FrameSpec(), borderId = "none") else it
                                }.withCropMasksFrom(e, src.width, src.height))
                            }
                        }
                        if (e.filmEdge && src != null) {
                            PillRow {
                                for ((id, label, _) in Edit.EDGE_FORMATS) {
                                    SelectPill(
                                        selected = e.edgeFormat == id,
                                        onClick = {
                                            var next = Edit.withFilmEdge(e, src.width, src.height, true, id)
                                            if (!Edit.dateBackFits(id)) next = next.copy(dateImprint = false)
                                            vm.update(next.withCropMasksFrom(e, src.width, src.height))
                                        },
                                        label = { Text(label) },
                                        enabled = enabled,
                                    )
                                }
                            }
                            Hint(tr("边框打开时画面会裁成片门的比例；裁剪比例按钮暂时不可用。"))
                        }
                        val dateOk = !e.filmEdge || Edit.dateBackFits(e.edgeFormat)
                        SwitchRow(tr("日期戳"), e.dateImprint, enabled && dateOk && e.dateText.isNotBlank(), reason = when {
                            !enabled -> ""
                            e.dateText.isBlank() -> tr("这张照片没有拍摄时间，不能加日期戳。")
                            !dateOk -> tr("宽幅画幅没有日期后背。")
                            else -> ""
                        }) { on ->
                            val baseEdit = if (on && e.noFilm) {
                                vm.showMessage(tr("已自动装入胶卷以冲印日期戳，可在「胶片」随时更换"))
                                vm.ensureFilmReady(e)
                            } else e
                            vm.update(baseEdit.copy(dateImprint = on))
                        }
                        Hint(when {
                                e.dateText.isBlank() -> tr("这张照片没有拍摄时间，不能加日期戳。")
                                !dateOk -> tr("宽幅画幅没有日期后背。")
                                else -> tr("日期：{0}（取自拍摄时间）", e.dateText)
                            })
                        if (e.dateImprint && dateOk) {
                            // Upstream's limits (FilmEdge.swift): the data face and between-frames
                            // placement need a film edge; 120 backs print in the margin.
                            GroupLabel(tr("日期后背"))
                            PillRow {
                                for ((v, label) in listOf("lcd" to tr("橙色 LCD"), "dots" to tr("点阵"), "data" to tr("数据后背"))) {
                                    SelectPill(selected = e.dateStyle == v, onClick = { vm.update(e.copy(dateStyle = v)) },
                                        label = { Text(label) }, enabled = enabled && (v != "data" || e.filmEdge))
                                }
                            }
                            if (!e.filmEdge) Hint(tr("数据后背印在片边上，要先打开胶片边框。"))
                            if (e.dateStyle == "data") Hint(tr("数据后背按相机的格式印，顺序不能改。"))
                            val orders = listOf("japan" to tr("年 月 日"), "us" to tr("月 日 年"))
                            Segmented(orders.map { it.second }, orders.indexOfFirst { it.first == e.dateOrder },
                                enabled && e.dateStyle != "data") { i ->
                                val v = orders[i].first
                                vm.update(e.copy(dateOrder = v, dateText = Edit.dateInOrder(e.dateText, v)))
                            }
                            // Where first, then which corner: the corner only matters on the picture.
                            val places = listOf("frame" to tr("印在画面"), "rebate" to tr("印在帧间"))
                            Segmented(places.map { it.second }, places.indexOfFirst { it.first == e.datePlacement }, enabled,
                                optionEnabled = { places[it].first == "frame" || e.rebateDateFits }) { i ->
                                vm.update(e.copy(datePlacement = places[i].first))
                            }
                            if (!e.rebateDateFits) Hint(tr("印在帧间需要 135 或半格的胶片边框。"))
                            else if (e.datePlacement != "frame") Hint(tr("印在帧间时位置由片边决定，不用选角落。"))
                            val corners = listOf("br" to tr("右下"), "bl" to tr("左下"), "tr" to tr("右上"), "tl" to tr("左上"))
                            Segmented(corners.map { it.second }, corners.indexOfFirst { it.first == e.dateCorner },
                                enabled && e.datePlacement == "frame") { i ->
                                vm.update(e.copy(dateCorner = corners[i].first))
                            }
                            LabeledSlider(tr("字号"), e.dateSize, 0.4, 3.0, 1.0, enabled, "%.1f", onDrag = vm::setInteracting) {
                                vm.update(e.copy(dateSize = it))
                            }
                            LabeledSlider(tr("亮度"), e.dateEv, -2.0, 8.0, 3.5, enabled, "%+.1f EV", onDrag = vm::setInteracting) {
                                vm.update(e.copy(dateEv = it))
                            }
                            // ui2_icecream.md 6.4: greyed with the reason, not hidden, so the user knows they exist.
                            val onPicture = e.datePlacement == "frame"
                            LabeledSlider(tr("横向边距"), e.dateInsetX, 0.0, 30.0, 3.0, enabled && onPicture, "%.1f mm", onDrag = vm::setInteracting) {
                                vm.update(e.copy(dateInsetX = it))
                            }
                            LabeledSlider(tr("纵向边距"), e.dateInsetY, 0.0, 30.0, 2.4, enabled && onPicture, "%.1f mm", onDrag = vm::setInteracting) {
                                vm.update(e.copy(dateInsetY = it))
                            }
                            // One reason for both margins, under the pair (shots_review_3).
                            if (enabled && !onPicture) Hint(tr("边距只在印在画面时有用。"))
                            if (e.dateStyle != "data") {
                                SwitchRow(tr("同时印拍摄参数"), e.dateWithData, enabled && e.filmEdge && e.dateDataText.isNotBlank(), reason = when {
                                    !enabled -> ""
                                    !e.filmEdge -> tr("拍摄参数印在片边上，要先打开胶片边框。")
                                    e.dateDataText.isBlank() -> tr("这张照片没有快门、光圈或焦距信息。")
                                    else -> ""
                                }) {
                                    vm.update(e.copy(dateWithData = it))
                                }
                            }
                            // The switch above already says why it is off (no data, no film edge);
                            // this line only shows what will print (shots_review_3).
                            if (e.dateDataText.isNotBlank() && e.filmEdge) Hint(tr("拍摄参数：{0}", e.dateDataText))
                            // 数据后背 has no switch to carry the reason, so it is said here once.
                            else if (e.dateStyle == "data" && e.dateDataText.isBlank()) Hint(tr("这张照片没有快门、光圈或焦距信息，数据后背无内容。"))
                            // A RAW without lens or exposure data: the user picks the
                            // same-shot JPEG (one URI through the picker, no permission).
                            // Registered unconditionally, so a result survives recreation.
                            val pickJpeg = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
                                uri?.let(vm::fillExifFrom)
                            }
                            if (ui.source?.kind == "raw" && ui.exif.missingShooting) {
                                androidx.compose.material3.TextButton(enabled = enabled, onClick = {
                                    pickJpeg.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }) { Text(tr("从同名 JPEG 补全参数")) }
                            }
                        }
                        }
                        else -> {
                        val src = ui.source
                        val curZoom = if (src != null) Edit.cropZoom(e, src.width, src.height) else 1.0
                        val (curPanX, curPanY) = if (src != null) Edit.cropPan(e, src.width, src.height) else (0.0 to 0.0)
                        PanelHeader(
                            title = tr("裁剪"),
                            summary = listOfNotNull(
                                ASPECTS.firstOrNull { kotlin.math.abs(e.cropAspect - it.second) < 1e-3 }?.first ?: tr("自定"),
                                if (curZoom > 1.01) String.format(Locale.ROOT, "%.2f×", curZoom) else null,
                                if (e.quarterTurns % 4 != 0) tr("转 {0}°", e.quarterTurns % 4 * 90) else null,
                                if (e.flipH) tr("翻转") else null,
                            ).joinToString(" · "),
                        )
                        // With the film edge on, the crop must stay the gate's shape in the new orientation.
                        fun reframe(next: Edit): Edit {
                            if (src == null) return next
                            val cropped = if (next.filmEdge) {
                                Edit.withFilmEdge(next.copy(cropX = 0.0, cropY = 0.0, cropW = 1.0, cropH = 1.0),
                                    src.width, src.height, on = true)
                            } else {
                                val z = Edit.cropZoom(e, src.width, src.height)
                                val (px, py) = Edit.cropPan(e, src.width, src.height)
                                Edit.positionedCrop(next, src.width, src.height, next.cropAspect, z, px, py)
                            }
                            return cropped.withCropMasksFrom(e, src.width, src.height)
                        }
                        // UI2.md 2.2: the ratio is the first thing on the page; turning and flipping under it.
                        PillRow {
                            for ((label, aspect) in ASPECTS) {
                                SelectPill(
                                    selected = kotlin.math.abs(e.cropAspect - aspect) < 1e-3,
                                    onClick = { vm.update(reframe(e.copy(cropAspect = aspect))) },
                                    label = {
                                        // The shape of the ratio, drawn before its name.
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            val ink = androidx.compose.material3.LocalContentColor.current
                                            androidx.compose.foundation.Canvas(Modifier.size(16.dp)) {
                                                val r = if (aspect <= 0.0) 1.5f else aspect.toFloat()
                                                val w = if (r >= 1f) size.width else size.width * r
                                                val h = if (r >= 1f) size.height / r else size.height
                                                drawRoundRect(ink, Offset((size.width - w) / 2f, (size.height - h) / 2f), androidx.compose.ui.geometry.Size(w, h),
                                                    androidx.compose.ui.geometry.CornerRadius(1.5.dp.toPx()),
                                                    style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx(),
                                                        pathEffect = if (aspect <= 0.0) androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx())) else null))
                                            }
                                            Spacer(Modifier.width(6.dp))
                                            Text(label)
                                        }
                                    },
                                    enabled = enabled && !e.filmEdge,
                                )
                            }
                        }
                        if (e.filmEdge) Hint(tr("胶片边框打开时，比例跟着片门走；关掉边框才能选。"))
                        if (src != null && !e.filmEdge) {
                            GroupLabel(tr("裁剪构图"))
                            Hint(tr("可在上方照片直接双指缩放与单指拖动构图，或用下方滑杆精调。"))
                            LabeledSlider(
                                tr("裁剪缩放"), curZoom, 1.0, 4.0, 1.0, enabled, "%.2f×",
                                onDrag = vm::setInteracting,
                            ) { z ->
                                val next = Edit.positionedCrop(e, src.width, src.height, e.cropAspect, z, curPanX, curPanY)
                                    .withCropMasksFrom(e, src.width, src.height)
                                vm.update(next)
                            }
                            val (maxW, maxH) = Edit.maxCropBox(src.width, src.height, e.quarterTurns, e.cropAspect)
                            val turns = ((e.quarterTurns % 4) + 4) % 4
                            val canPanX = (if (turns % 2 == 1) maxH / curZoom else maxW / curZoom) < 0.999
                            val canPanY = (if (turns % 2 == 1) maxW / curZoom else maxH / curZoom) < 0.999
                            LabeledSlider(
                                tr("水平构图"), curPanX * 100.0, -100.0, 100.0, 0.0, enabled && canPanX, "%+.0f%%",
                                onDrag = vm::setInteracting,
                            ) { px ->
                                val next = Edit.positionedCrop(e, src.width, src.height, e.cropAspect, curZoom, px / 100.0, curPanY)
                                    .withCropMasksFrom(e, src.width, src.height)
                                vm.update(next)
                            }
                            LabeledSlider(
                                tr("垂直构图"), curPanY * 100.0, -100.0, 100.0, 0.0, enabled && canPanY, "%+.0f%%",
                                onDrag = vm::setInteracting,
                            ) { py ->
                                val next = Edit.positionedCrop(e, src.width, src.height, e.cropAspect, curZoom, curPanX, py / 100.0)
                                    .withCropMasksFrom(e, src.width, src.height)
                                vm.update(next)
                            }
                            if (curZoom > 1.005 || kotlin.math.abs(curPanX) > 0.01 || kotlin.math.abs(curPanY) > 0.01) {
                                QuietButton(tr("居中复位裁剪"), enabled = enabled) {
                                    vm.update(Edit.centredCrop(e, src.width, src.height, e.cropAspect).withCropMasksFrom(e, src.width, src.height))
                                }
                            }
                        }
                        GroupLabel(tr("方向"))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TonalButton(tr("向左转 90°"), enabled = enabled, modifier = Modifier.weight(1f)) { vm.update(reframe(e.turned(3))) }
                            TonalButton(tr("向右转 90°"), enabled = enabled, modifier = Modifier.weight(1f)) { vm.update(reframe(e.turned(1))) }
                        }
                        SwitchRow(tr("水平翻转"), e.flipH, enabled) { vm.update(e.withFlipH(it)) }
                        }
                    }
            }
            }
            }
            }
            // Bottom category bar: icon + short label, thumb-reachable (docs/UI.md 2.2).
            // A dot on each entry whose part of the edit differs from a fresh one (UI2.md 7.2 point 10).
            val fresh = Edit()
            val entryEdited = listOf(
                false,
                e.film != fresh.film || e.paper != fresh.paper || e.scanFilm != fresh.scanFilm || e.negativeScan ||
                    e.filmFormatMm != fresh.filmFormatMm || !e.autoExposure || e.exposureEv != 0.0 || !e.sceneCurve.isIdentity || e.rawDevelopmentChanged ||
                    e.printExposure != 1.0 || e.yShift != 0.0 || e.mShift != 0.0,
                e.look != Look.NEUTRAL,
                e.borderId != "none" || e.filmEdge || e.frame.perf != null || e.dateImprint,
                e.cropAspect != 0.0 || e.cropW < 0.999 || e.cropH < 0.999 || e.quarterTurns % 4 != 0 || e.flipH,
            )
            CategoryBar(selected = if (nav.workbench) -1 else tab, enabled = true, trailing = null, edited = entryEdited) { i ->
                if (nav.workbench) {
                    nav.workbench = false
                    tab = i
                    onOpen(true)
                } else if (i == tab) {
                    onOpen(!open)
                } else {
                    tab = i
                    onOpen(true)
                }
            }
        }
    }
}

/** One line under a panel's title: what this step is for, in plain words (UI2.md 2.6). */
@Composable
private fun PanelHint(text: String) = FoldHint(text)

/** The darkroom order (UI2.md 2.3): film, paper, exposure and enlarging, the film's own effects. */
private val DEVELOP_STEPS get() = listOf(tr("胶卷"), tr("相纸"), tr("曝光"), tr("效果"))

@Composable
private fun DevelopSteps(step: Int, edited: List<Boolean>, enabled: Boolean, onStep: (Int) -> Unit) {
    val view = androidx.compose.ui.platform.LocalView.current
    // ui_ai_flavor_audit 9: four equal segments, all on one row; order is the darkroom's.
    FilmRail(DEVELOP_STEPS, step, enabled, edited = { edited.getOrElse(it) { false } }, Modifier.padding(bottom = 4.dp)) { i ->
        Feedback.play(view, Cue.Segment); onStep(i)
    }
}

/**
 * 重置这一项 (UI2.md 2.5): one step back to its defaults, no confirmation, one undo.
 * Upstream's rule: a reset says what it resets (ui2_derivatives.md). Shown only
 * once something changed, so an untouched step has nothing to second-guess.
 */
@Composable
private fun StepReset(enabled: Boolean, changed: Boolean, what: String = tr("这一项"), onReset: () -> Unit) {
    if (!changed) return
    QuietButton(tr("重置{0}", what), enabled = enabled, onClick = onReset)
}

/** The step's last row: the next step as a quiet pill on the right, after a group's worth of space. */
@Composable
private fun NextStep(name: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = GroupGap - RowGap), horizontalArrangement = Arrangement.End) {
        QuietButton(tr("下一步：{0}", name), onClick = onClick,
            modifier = Modifier.background(Palette.Panel, Corners.m))
    }
}

private val FORMATS get() = listOf(tr("半格") to 24.0, "135" to 36.0, "645" to 56.0, "6×7" to 70.0, "4×5" to 127.0)

/**
 * RAW white balance. It is applied at decode, so a change re-opens the file:
 * the sliders move freely and commit only when released.
 */
@Composable
private fun WhiteBalance(s: SourceInfo, enabled: Boolean, onCommit: (Double, Double) -> Unit) {
    // The same slider as every other parameter (ui-audit.md, 冲洗 ③). A drag only moves the
    // readout and commits on release; a tap, a typed value or a reset commits at once.
    // The default is the camera's as-shot setting, so ↺ and the default dot mean 原始.
    val currentK = if (s.wbK > 0) s.wbK else s.asShotK
    val currentTint = if (s.wbK > 0) s.wbTint else s.asShotTint
    var k by remember(s) { mutableFloatStateOf(currentK.toFloat().coerceIn(2000f, 12000f)) }
    var tint by remember(s) { mutableFloatStateOf(currentTint.toFloat().coerceIn(-150f, 150f)) }
    var dragging by remember { mutableStateOf(false) }
    fun commit() {
        val asShot = kotlin.math.abs(k - s.asShotK) < 1 && kotlin.math.abs(tint - s.asShotTint) < 0.5
        if (asShot) { if (s.wbK > 0) onCommit(0.0, 0.0) } else onCommit(k.toDouble(), tint.toDouble())
    }
    GroupLabel(tr("RAW 白平衡"))
    LabeledSlider(tr("色温"), k.toDouble(), 2000.0, 12000.0, s.asShotK.coerceIn(2000.0, 12000.0), enabled, "%.0f K",
        tint = DialTints.coolWarm, onDrag = { on -> dragging = on; if (!on) commit() }) { k = it.toFloat(); if (!dragging) commit() }
    LabeledSlider(tr("色调"), tint.toDouble(), -150.0, 150.0, s.asShotTint.coerceIn(-150.0, 150.0), enabled, "%+.0f",
        tint = DialTints.greenMagenta, onDrag = { on -> dragging = on; if (!on) commit() }) { tint = it.toFloat(); if (!dragging) commit() }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, reason: String = "", onChange: (Boolean) -> Unit) =
    SettingRow(label, checked, enabled, disabledReason = reason, onChange = onChange)

/** FilmStrip's two extra groups, after the four kinds (0..3). */
private const val FAV = 10
private const val RECENT = 11

/** The film cards: each film on the open photo. Films whose card has not rendered yet show their name only. */
@Composable
internal fun FilmStrip(ui: UiState, enabled: Boolean, onNone: () -> Unit = {},
                      preview: suspend (Edit) -> android.graphics.Bitmap? = { null }, onPick: (String) -> Unit) {
    if (!ui.hasImage || ui.catalog.films.isEmpty()) return
    // UI2.md 2.3 ①: four kinds of film, the current one's kind open first.
    val kinds = listOf(tr("彩色负片"), tr("反转片"), tr("电影胶片"), tr("黑白"))
    fun kindOf(s: Stock) = when {
        s.bw -> 3
        s.positive -> 1
        s.id.contains("vision3") || s.id.startsWith("cinestill") -> 2
        else -> 0
    }
    var kind by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(ui.catalog.film(ui.edit.film)?.let(::kindOf) ?: 0)
    }
    // 收藏 and 最近 come first, each only once it has something (ui2_derivatives.md 9).
    val picks = rememberPicks("film")
    val favs = picks.favourites.mapNotNull { id -> ui.catalog.films.firstOrNull { it.id == id } }
    val recents = picks.recent.mapNotNull { id -> ui.catalog.films.firstOrNull { it.id == id } }
    if ((kind == FAV && favs.isEmpty()) || (kind == RECENT && recents.isEmpty())) kind = 0
    PillRow(Modifier.padding(bottom = 4.dp)) {
        if (favs.isNotEmpty()) SelectPill(selected = kind == FAV, onClick = { kind = FAV }, label = { Text(tr("收藏")) })
        if (recents.isNotEmpty()) SelectPill(selected = kind == RECENT, onClick = { kind = RECENT }, label = { Text(tr("最近")) })
        kinds.forEachIndexed { i, name ->
            val n = ui.catalog.films.count { kindOf(it) == i }
            if (n > 0) SelectPill(selected = kind == i, onClick = { kind = i }, label = { Text(name) })
        }
    }
    val films = when (kind) {
        FAV -> favs
        RECENT -> recents
        else -> ui.catalog.films.filter { kindOf(it) == kind }
    }
    val view = androidx.compose.ui.platform.LocalView.current
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    // The current film is brought into view when the strip appears or the film
    // changes from elsewhere (a preset, undo), with the motion spring.
    // Item 0 is 无.
    val selectedIndex = if (ui.edit.noFilm) 0 else films.indexOfFirst { it.id == ui.edit.film }.let { if (it < 0) -1 else it + 1 }
    LaunchedEffect(selectedIndex) {
        if (selectedIndex < 0) return@LaunchedEffect
        val visible = state.layoutInfo.visibleItemsInfo
        val shown = visible.any { it.index == selectedIndex && it.offset >= 0 &&
            it.offset + it.size <= state.layoutInfo.viewportEndOffset }
        if (!shown) state.animateScrollToItem(maxOf(0, selectedIndex - 1))
    }
    LazyRow(
        state = state,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp),
        // Flings settle on a card edge rather than halfway through one.
        flingBehavior = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state),
        modifier = Modifier.fillMaxWidth(),
    ) {
        // 无 leads the strip and is a new photo's default (tools/work/no_film_research.md).
        item(key = "_none") {
            val original = rememberSelectionPreview(ui, ui.edit.copy(noFilm = true), preview)
            NoneCard(selected = ui.edit.noFilm, original = original, enabled = enabled, size = 88.dp) {
                if (!ui.edit.noFilm) { view.tick(); onNone() }
            }
        }
        items(films, key = { it.id }) { film ->
            val selected = !ui.edit.noFilm && film.id == ui.edit.film
            val candidate = EditorViewModel.withFilm(ui.edit, ui.catalog, film.id)
            val bitmap = rememberSelectionPreview(ui, candidate, preview)
            // UI2.md 7.2 points 3-4: a 104 dp square, the name, and ISO · balance · one trait.
            // Before its card renders, the stock's own name stands in for the picture.
            ThumbCard(
                selected = selected,
                image = bitmap,
                title = film.label.removePrefix("Kodak ").removePrefix("Fujifilm ").removePrefix("Ilford "),
                // Its speed and kind are on the cassette; the card carries the name only.
                subtitle = "",
                enabled = enabled,
                placeholder = film.label, size = 88.dp,
                starred = picks.isFavourite(film.id),
                onLongClick = { view.tick(strong = true); picks.toggleFavourite(film.id) },
                overlay = { CassetteBadge(film, selected, Modifier.align(Alignment.BottomStart)) },
            ) { if (!selected) { Feedback.play(view, Cue.Load); picks.used(film.id); onPick(film.id) } }
        }
    }
}

private val ASPECTS get() = listOf(
    tr("原始") to 0.0, "3:2" to 1.5, "2:3" to 2.0 / 3.0, "4:3" to 4.0 / 3.0, "3:4" to 0.75,
    "1:1" to 1.0, "16:9" to 16.0 / 9.0, "XPan 65:24" to 65.0 / 24.0,
)

@Composable
private fun PresetRow(ui: UiState, vm: EditorViewModel, enabled: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { vm.loadPresets() }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TonalButton(tr("+ 存为预设"), enabled = enabled) { naming = true }
        if (ui.presets.isNotEmpty()) {
            Box {
                TonalButton(tr("套用旧预设（{0}）", ui.presets.size),
                    enabled = enabled) { menu = true }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for (p in ui.presets) {
                        DropdownMenuItem(
                            text = { Text(p.name) },
                            onClick = { menu = false; vm.applyPreset(p) },
                            trailingIcon = {
                                TextButton(onClick = { menu = false; deleting = p.name }) { Text(tr("删除")) }
                            },
                        )
                    }
                }
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false },
            confirmButton = {
                TextButton(onClick = { naming = false; vm.savePreset(name) }, enabled = name.isNotBlank()) { Text(tr("保存")) }
            },
            dismissButton = { TextButton(onClick = { naming = false }) { Text(tr("取消")) } },
            title = { Text(tr("存为预设")) },
            text = {
                Column {
                    androidx.compose.material3.OutlinedTextField(colors = windowFieldColors(), modifier = Modifier.windowField(), value = name, onValueChange = { name = it.take(40) }, singleLine = true,
                        label = { Text(tr("名称")) },)
                    Text(
                        tr("保存胶片、相纸、放大和效果参数；曝光、裁剪和白平衡属于单张照片，不保存。同名会覆盖。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            confirmButton = { TextButton(onClick = { deleting = null; vm.deletePreset(target) }) { Text(tr("删除")) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(tr("取消")) } },
            title = { Text(tr("删除预设")) },
            text = { Text(tr("删除“{0}”？", target)) },
        )
    }
}

/**
 * The print on its paper frame, scaled to fit. With no frame it is a plain
 * fitted image. Drawn rather than composed, so the frame costs no bitmap.
 */
@Composable
private fun FramedImage(
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    frame: FrameSpec,
    caption: Caption,
    showDecoration: Boolean,
    modifier: Modifier,
    imageVersion: Long = 0L,
) {
    if (frame.isNone) {
        androidx.compose.runtime.key(imageVersion) {
            Image(bitmap = bitmap, contentDescription = null, contentScale = ContentScale.Fit, modifier = modifier)
        }
        return
    }
    val androidBitmap = remember(bitmap, imageVersion) { bitmap.asAndroidBitmap() }
    androidx.compose.foundation.Canvas(modifier) {
        // Read imageVersion inside the draw scope so pooled bitmap reuse (B1 -> B2 -> B3 -> B1)
        // always invalidates the Canvas display list even when the Bitmap reference repeats.
        if (imageVersion == Long.MIN_VALUE) return@Canvas
        val l = frame.layout(bitmap.width, bitmap.height)
        val k = minOf(size.width / l.width, size.height / l.height)
        val ox = (size.width - l.width * k) / 2f
        val oy = (size.height - l.height * k) / 2f
        drawIntoCanvas { c ->
            val n = c.nativeCanvas
            n.save(); n.translate(ox, oy); n.scale(k, k)
            if (showDecoration) {
                // Full card: paper or blur, strips, print, hairline, text.
                FrameSpec.drawCard(n, frame, l, androidBitmap, caption)
            } else {
                // Compare mode: draw only the photo itself, aligned to where it would be with the frame.
                // The photo rect within the card is at (l.x, l.y).
                n.drawBitmap(androidBitmap, null,
                    android.graphics.RectF(l.x.toFloat(), l.y.toFloat(),
                        (l.x + bitmap.width).toFloat(), (l.y + bitmap.height).toFloat()),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
            n.restore()
        }
    }
}

/**
 * The document picker opened in the folder of the last file picked with it
 * (DocumentsContract.EXTRA_INITIAL_URI, API 26+). The provider decides whether
 * to honour it; a stale or foreign URI simply opens the picker's own default.
 */
private class OpenDocumentFromLast(private val context: android.content.Context) : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: android.content.Context, input: Array<String>): android.content.Intent =
        super.createIntent(context, input).also { intent ->
            this.context.getSharedPreferences("settings", 0).getString(KEY, null)?.let {
                intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(it))
            }
        }

    companion object {
        private const val KEY = "last_document"
        fun remember(context: android.content.Context, uri: Uri) =
            context.getSharedPreferences("settings", 0).edit().putString(KEY, uri.toString()).apply()
    }
}

/** Where a [w] by [h] print sits when fitted (ContentScale.Fit) into [box]. */
private fun fitted(box: androidx.compose.ui.geometry.Rect, w: Int, h: Int): androidx.compose.ui.geometry.Rect {
    val k = minOf(box.width / w, box.height / h)
    val fw = w * k
    val fh = h * k
    return androidx.compose.ui.geometry.Rect(box.center.x - fw / 2f, box.center.y - fh / 2f, box.center.x + fw / 2f, box.center.y + fh / 2f)
}

/** The photo on screen, small, for the border cards' miniatures (scaled once per photo). */
@Composable
private fun borderPhoto(ui: UiState): androidx.compose.ui.graphics.ImageBitmap? {
    val img = ui.image ?: return null
    return remember(img, ui.imageVersion) {
        if (img.isRecycled || img.width <= 0 || img.height <= 0) null
        else {
            val w = 160
            val h = (w * img.height / img.width.toFloat()).roundToInt().coerceAtLeast(1)
            android.graphics.Bitmap.createScaledBitmap(img, w, h, true).asImageBitmap()
        }
    }
}

@Composable
private fun SplitCompareHandle(
    fraction: Float,
    onDrag: (Float) -> Unit,
    modifier: Modifier,
) {
    val cur by androidx.compose.runtime.rememberUpdatedState(fraction)
    val update by androidx.compose.runtime.rememberUpdatedState(onDrag)
    Box(
        modifier.pointerInput(Unit) {
            detectHorizontalDragGestures { change, dragAmount ->
                if (size.width > 0) {
                    change.consume()
                    update((cur + dragAmount / size.width.toFloat()).coerceIn(0.05f, 0.95f))
                }
            }
        },
    ) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            val x = size.width * cur
            drawLine(Color.Black.copy(alpha = 0.45f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 3.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.92f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5.dp.toPx())
            val cy = size.height / 2f
            val r = 14.dp.toPx()
            drawCircle(Color.Black.copy(alpha = 0.55f), r + 1.dp.toPx(), Offset(x, cy))
            drawCircle(Palette.Accent, r, Offset(x, cy))
            val arrow = 4.dp.toPx()
            val ink = Palette.OnAccent
            val st = 1.8.dp.toPx()
            drawLine(ink, Offset(x - 2.dp.toPx(), cy - arrow), Offset(x - 6.dp.toPx(), cy), st)
            drawLine(ink, Offset(x - 2.dp.toPx(), cy + arrow), Offset(x - 6.dp.toPx(), cy), st)
            drawLine(ink, Offset(x + 2.dp.toPx(), cy - arrow), Offset(x + 6.dp.toPx(), cy), st)
            drawLine(ink, Offset(x + 2.dp.toPx(), cy + arrow), Offset(x + 6.dp.toPx(), cy), st)
        }
        Text(
            tr("原图"),
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                .clip(Corners.s).background(Color.Black.copy(alpha = 0.48f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
        Text(
            tr("冲印"),
            color = Color.White.copy(alpha = 0.85f),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                .clip(Corners.s).background(Color.Black.copy(alpha = 0.48f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun CropGuideOverlay(
    ui: UiState,
    modifier: Modifier,
    onEdit: (Edit) -> Unit,
    onInteracting: (Boolean) -> Unit,
) {
    if (ui.edit.filmEdge) return
    val img = ui.image ?: return
    val src = ui.source ?: return
    val editState by androidx.compose.runtime.rememberUpdatedState(ui.edit)
    val srcState by androidx.compose.runtime.rememberUpdatedState(src)
    val commit by androidx.compose.runtime.rememberUpdatedState(onEdit)
    val interact by androidx.compose.runtime.rememberUpdatedState(onInteracting)

    androidx.compose.foundation.Canvas(
        modifier.pointerInput(src.width, src.height, ui.edit.filmEdge) {
            if (ui.edit.filmEdge) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val first = awaitPointerEvent()
                    if (first.changes.none { it.pressed }) continue
                    interact(true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            val cur = editState
                            val s = srcState
                            var z = Edit.cropZoom(cur, s.width, s.height)
                            var (px, py) = Edit.cropPan(cur, s.width, s.height)
                            if (pressed.size >= 2) {
                                val p0 = pressed[0].position
                                val p1 = pressed[1].position
                                val prev0 = pressed[0].previousPosition
                                val prev1 = pressed[1].previousPosition
                                val distNow = (p0 - p1).getDistance()
                                val distPrev = (prev0 - prev1).getDistance()
                                if (distPrev > 8f && distNow > 8f) {
                                    z = (z * (distNow / distPrev).toDouble()).coerceIn(1.0, 4.0)
                                }
                                val cNow = (p0 + p1) * 0.5f
                                val cPrev = (prev0 + prev1) * 0.5f
                                val delta = cNow - cPrev
                                px = (px - delta.x * 2.2 / size.width.coerceAtLeast(1)).coerceIn(-1.0, 1.0)
                                py = (py - delta.y * 2.2 / size.height.coerceAtLeast(1)).coerceIn(-1.0, 1.0)
                            } else {
                                val ch = pressed[0]
                                val delta = ch.position - ch.previousPosition
                                if (delta.getDistance() > 0.5f) {
                                    px = (px - delta.x * 2.2 / size.width.coerceAtLeast(1)).coerceIn(-1.0, 1.0)
                                    py = (py - delta.y * 2.2 / size.height.coerceAtLeast(1)).coerceIn(-1.0, 1.0)
                                }
                            }
                            pressed.forEach { it.consume() }
                            val next = Edit.positionedCrop(cur, s.width, s.height, cur.cropAspect, z, px, py)
                                .withCropMasksFrom(cur, s.width, s.height)
                            if (next != cur) commit(next)
                        }
                    } finally {
                        interact(false)
                    }
                }
            }
        }
    ) {
        val box = androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height)
        val rect = fitted(box, img.width, img.height)
        val ruleColor = Color.White.copy(alpha = 0.36f)
        val stroke = 1.dp.toPx()
        for (i in 1..2) {
            val x = rect.left + rect.width * (i / 3f)
            val y = rect.top + rect.height * (i / 3f)
            drawLine(ruleColor, Offset(x, rect.top), Offset(x, rect.bottom), strokeWidth = stroke)
            drawLine(ruleColor, Offset(rect.left, y), Offset(rect.right, y), strokeWidth = stroke)
        }
        drawRect(
            color = Color.White.copy(alpha = 0.72f),
            topLeft = rect.topLeft,
            size = rect.size,
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx()),
        )
        val arm = minOf(20.dp.toPx(), rect.width * 0.12f, rect.height * 0.12f)
        val thick = 2.8.dp.toPx()
        val accent = Palette.Accent
        drawLine(accent, rect.topLeft, Offset(rect.left + arm, rect.top), thick)
        drawLine(accent, rect.topLeft, Offset(rect.left, rect.top + arm), thick)
        drawLine(accent, rect.topRight, Offset(rect.right - arm, rect.top), thick)
        drawLine(accent, rect.topRight, Offset(rect.right, rect.top + arm), thick)
        drawLine(accent, rect.bottomLeft, Offset(rect.left + arm, rect.bottom), thick)
        drawLine(accent, rect.bottomLeft, Offset(rect.left, rect.bottom - arm), thick)
        drawLine(accent, rect.bottomRight, Offset(rect.right - arm, rect.bottom), thick)
        drawLine(accent, rect.bottomRight, Offset(rect.right, rect.bottom - arm), thick)
    }
}
