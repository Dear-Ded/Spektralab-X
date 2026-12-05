package com.dearded.spektralab

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException

private val WORKING_EDGES get() = listOf(
    2048 to "2048 px",
    3072 to "3072 px",
    4096 to tr("4096 px（默认）"),
    6144 to "6144 px",
    0 to tr("原始尺寸"),
)

/** 照片四周's names, keyed as Theme.kt SURROUNDS. */
private val SURROUND_LABELS get() = mapOf("dark" to tr("深灰（默认）"), "grey18" to tr("18% 灰"), "black" to tr("黑"), "white" to tr("白"))

private val HIGHLIGHT_STOPS get() = listOf(0f to tr("关（默认）"), 1f to tr("1 档"), 2f to tr("2 档"))

private val ULTRA_HDR_OPTIONS get() = listOf(
    UltraHdrMode.AUTO_SLIDE to tr("仅反转片（默认）"),
    UltraHdrMode.ON to tr("始终开启"),
    UltraHdrMode.OFF to tr("关闭"),
)

private val LAUNCH_INTRO_OPTIONS get() = listOf(
    LaunchIntroMode.AUTO to tr("自动（首次完整）"),
    LaunchIntroMode.FULL to tr("每次完整"),
    LaunchIntroMode.OFF to tr("关闭"),
)

/**
 * 设置 (ui-screens_research.md 2): a full page over the editor, not a sheet,
 * grouped from most to least used. Each group is one card of joined rows with
 * a 2 dp seam between them (M3 Expressive segmented list): the outer corners
 * 20 dp, the inner 4. A row names the setting, says in one line what it does,
 * and shows its current value; choosing among several values opens in place.
 * The back gesture shrinks the page under the finger.
 */
@Composable
fun SettingsScreen(ui: UiState, vm: EditorViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    var back by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { events ->
        try {
            events.collect { back = it.progress }
            onClose()
        } catch (e: CancellationException) {
            back = 0f
            throw e
        }
    }
    Box(
        Modifier.fillMaxSize().zIndex(10f)
            .graphicsLayer {
                val k = 1f - 0.1f * back
                scaleX = k; scaleY = k
                shape = RoundedCornerShape((24 * back).dp); clip = back > 0f
            }
            .background(Palette.Background)
            // Same window as the editor: without a pointer node here, taps on blank
            // space would fall through to the editor underneath.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } },
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("返回编辑器"))
                }
            }
            Text(tr("设置"), style = MaterialTheme.typography.headlineSmall, color = Palette.OnSurface,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 8.dp))

            var languageError by remember { mutableStateOf(false) }
            // The first card sits under 设置 with no group name: its one row already says 语言 / Language.
            SettingsGroup(null, listOf<@Composable () -> Unit>({
                ChoiceRow(tr("语言 / Language"), tr("应用界面语言。切换后保留当前照片和编辑。"),
                    AppLocale.language.nativeName) {
                    Segmented(options = UiLanguage.entries.map { it.nativeName }, selected = AppLocale.language.ordinal) { i ->
                        languageError = !AppLocale.select(context, UiLanguage.entries[i])
                    }
                }
                if (languageError) Hint(tr("无法保存语言设置，请重试。"))
            }))

            // 编辑: how the editor starts.
            // UI2.md 0.1: the key is ui-visual's (Pill.kt EXPAND_ALL); the editor reads it with rememberExpandAll().
            val prefs = remember(context) { context.getSharedPreferences("settings", 0) }
            var expandAll by remember { mutableStateOf(prefs.getBoolean(EXPAND_ALL, false)) }
            SettingsGroup(tr("编辑"), buildList<@Composable () -> Unit> {
                add {
                    SettingRow(
                        tr("默认展开全部参数"), expandAll, true,
                    ) { expandAll = it; prefs.edit().putBoolean(EXPAND_ALL, it).apply() }
                }
                // ui-visual's key (Theme.kt SURROUND_KEY / SURROUNDS); the editor follows it while it changes.
                add {
                    var surround by remember { mutableStateOf(prefs.getString(SURROUND_KEY, "dark") ?: "dark") }
                    ChoiceRow(
                        tr("照片四周"),
                        "",
                        value = SURROUND_LABELS[surround] ?: SURROUND_LABELS.getValue("dark"),
                    ) {
                        PillRow {
                            for ((key, colour) in SURROUNDS) {
                                SelectPill(
                                    selected = surround == key,
                                    onClick = { surround = key; prefs.edit().putString(SURROUND_KEY, key).apply() },
                                    label = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.size(14.dp).background(colour, CircleShape)
                                                .border(1.dp, Palette.Outline, CircleShape))
                                            Spacer(Modifier.width(8.dp))
                                            Text(SURROUND_LABELS[key] ?: key)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                add { NewPhotoStocks(ui, vm) }
                add {
                    var smartPhoneFilm by remember { mutableStateOf(prefs.getBoolean("smart_phone_film", true)) }
                    SettingRow(
                        tr("手机照片打开自动冲印日常彩负"),
                        smartPhoneFilm,
                        !prefs.contains("new_photo_mode") && !prefs.contains("default_film"),
                        note = tr("相机 RAW 原片始终保持中性直解；手机日常照片首次打开默认套用 70% 日常彩负，可一键撤销。"),
                    ) {
                        smartPhoneFilm = it
                        prefs.edit().putBoolean("smart_phone_film", it).apply()
                    }
                }
                add {
                    val twin = remember(context) { com.dearded.spektralab.advisor.preferences.AestheticTwin.of(context) }
                    var twinCount by remember { mutableStateOf(twin.profile().sampleCount) }
                    ActionRow(
                        tr("清空常用冲印偏好"),
                        if (twinCount > 0) tr("已记录 {0} 次常用胶卷与调色偏好", twinCount) else tr("尚未记录偏好"),
                    ) {
                        twin.reset()
                        twinCount = 0
                        vm.showMessage(tr("已清空常用冲印偏好"))
                    }
                }
                add {
                    var introMode by remember { mutableStateOf(launchIntroMode(context)) }
                    ChoiceRow(
                        tr("开屏显影动画"),
                        tr("首次打开播放完整暗房显影；日常再次启动自动精简，轻点画面可随时跳过。"),
                        value = LAUNCH_INTRO_OPTIONS.firstOrNull { it.first == introMode }?.second ?: introMode.wire,
                    ) {
                        Segmented(
                            options = LAUNCH_INTRO_OPTIONS.map { it.second },
                            selected = LAUNCH_INTRO_OPTIONS.indexOfFirst { it.first == introMode }.coerceAtLeast(0),
                        ) { i ->
                            introMode = LAUNCH_INTRO_OPTIONS[i].first
                            setLaunchIntroMode(context, introMode)
                        }
                    }
                }
                // Feedback.kt: the shutter, the advance lever, the tank and the back closing. Never
                // the dials. They follow media volume.
                add {
                    var sound by remember { mutableStateOf(prefs.getBoolean(CAMERA_SOUND, true)) }
                    SettingRow(tr("相机声音"), sound, true) { sound = it; prefs.edit().putBoolean(CAMERA_SOUND, it).apply() }
                }
                // Every vibration in the app (Feedback.vibrationOn); the system switch still applies too.
                add {
                    var vibrate by remember { mutableStateOf(prefs.getBoolean(VIBRATION, true)) }
                    SettingRow(tr("振动反馈"), vibrate, true) { vibrate = it; prefs.edit().putBoolean(VIBRATION, it).apply() }
                }
            })

            // 画质与导出: size, colour, what goes into the file.
            SettingsGroup(tr("画质与导出"), listOf<@Composable () -> Unit>(
                {
                    ChoiceRow(
                        tr("工作尺寸（长边）"),
                        tr("预览和导出都用这个尺寸，越大越慢。原始尺寸仍受 GPU 和内存上限限制。"),
                        value = WORKING_EDGES.firstOrNull { it.first == ui.workingEdge }?.second ?: "${ui.workingEdge} px",
                    ) {
                        PillRow {
                            for ((edge, label) in WORKING_EDGES) {
                                SelectPill(selected = ui.workingEdge == edge, onClick = { vm.setWorkingEdge(edge) },
                                    label = { Text(label) })
                            }
                        }
                    }
                },
                {
                    SettingRow(
                        // The name carries the scope (TIFF picks its space in the save sheet), no note under it.
                        tr("JPEG 广色域（Display P3）"), ui.wideGamut, true,
                    ) { vm.setWideGamut(it) }
                },
                {
                    if (UltraHdrWriter.isSupported()) {
                        ChoiceRow(
                            tr("幻灯透光导出（Ultra HDR）"),
                            tr("为反转片自动附加高光增益图，在 OLED 屏幕上呈现幻灯片背光透射层次；相纸白边保持柔和不刺眼。"),
                            value = ULTRA_HDR_OPTIONS.firstOrNull { it.first == ui.ultraHdrMode }?.second ?: ui.ultraHdrMode.wire,
                        ) {
                            Segmented(
                                options = ULTRA_HDR_OPTIONS.map { it.second },
                                selected = ULTRA_HDR_OPTIONS.indexOfFirst { it.first == ui.ultraHdrMode }.coerceAtLeast(0),
                            ) { i -> vm.setUltraHdrMode(ULTRA_HDR_OPTIONS[i].first) }
                        }
                    }
                },
                {
                    SettingRow(
                        tr("预览色域与导出一致（CAM16）"), ui.wysiwygGamut, true,
                        note = tr("开启后预览使用与导出文件相同的 CAM16 色域压缩，高饱和色彩所见即所得。"),
                    ) { vm.setWysiwygGamut(it) }
                },
                {
                    SettingRow(
                        tr("手机照片自动高光舒展（Auto-IDT）"), ui.autoIdt, ui.highlightStops == 0f,
                        note = tr("识别手机拍摄的普通照片并自动舒展 0.5 档高光肩部；手动高光恢复开启时以手动档位为准。"),
                    ) { vm.setAutoIdt(it) }
                },
                {
                    ChoiceRow(
                        tr("手机照片高光恢复"),
                        tr("展开手机照片中灰以上的高光，结果更亮更浓，和桌面版不同。"),
                        value = HIGHLIGHT_STOPS.firstOrNull { it.first == ui.highlightStops }?.second ?: tr("{0} 档", ui.highlightStops),
                    ) {
                        Segmented(
                            options = HIGHLIGHT_STOPS.map { it.second },
                            selected = HIGHLIGHT_STOPS.indexOfFirst { it.first == ui.highlightStops }.coerceAtLeast(0),
                        ) { i -> vm.setHighlightStops(HIGHLIGHT_STOPS[i].first) }
                    }
                },
                {
                    var on by remember { mutableStateOf(LocationSetting.enabled(context)) }
                    SettingRow(tr("导出保留拍摄位置"), on, true) {
                        on = it; LocationSetting.set(context, it)
                    }
                },
            ))

            // 我的风格: what the user brought in.
            SettingsGroup(tr("我的风格"), listOf<@Composable () -> Unit>({ Column(Modifier.padding(vertical = 8.dp)) { UserLibrarySection(vm) } }))

            // 更新
            SettingsGroup(tr("更新"), listOf<@Composable () -> Unit>(
                {
                    var auto by remember { mutableStateOf(Updater.autoCheck(context)) }
                    var wifi by remember { mutableStateOf(Updater.wifiDownload(context)) }
                    Column {
                        SettingRow(tr("自动检查更新"), auto, true,
                            note = tr("只连 GitHub 上本项目的发布页，不上传任何内容。")) { auto = it; Updater.setAutoCheck(context, it) }
                        SettingRow(tr("Wi-Fi 下自动下载新版本"), wifi, auto) { wifi = it; Updater.setWifiDownload(context, it) }
                    }
                },
                {
                    ActionRow(tr("立即检查更新"), tr("当前 {0}", BuildConfig.VERSION_NAME)) {
                        onClose(); Updater.show(); Updater.check(context, manual = true)
                    }
                },
            ))

            // 关于与诊断
            // 暗房助手 (AssistantSettings.kt): internal builds with a session only.
            LocalAssistantSettings.current.takeIf { assistantBuildAllowed }?.let { port ->
                var serviceSheet by remember { mutableStateOf(false) }
                var preferenceSheet by remember { mutableStateOf(false) }
                val st by port.settings.collectAsState()
                SettingsGroup(tr("暗房助手"), listOf<@Composable () -> Unit>(
                    { ActionRow(tr("服务"), listOf(st.service, st.model).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { tr("未配置") }) { serviceSheet = true } },
                    { ActionRow(tr("本地偏好")) { preferenceSheet = true } },
                ))
                if (serviceSheet) AssistantSettingsSheet(port) { serviceSheet = false }
                if (preferenceSheet) AssistantPreferencesSheet(port) { preferenceSheet = false }
            }

            SettingsGroup(tr("关于与诊断"), listOf<@Composable () -> Unit>(
                { InfoRow(tr("设备"), ui.deviceSummary.ifEmpty { "—" }) },
                { InfoRow(tr("引擎"), ui.engineSummary.ifEmpty { "—" }) },
                {
                    var vkBatch by remember { mutableStateOf(prefs.getBoolean(EngineHost.VK_BATCH_KEY, true)) }
                    SettingRow(
                        tr("Vulkan 批量计算提交"), vkBatch, true,
                        note = tr("合并多次 GPU 计算指令以降低驱动同步开销；切换后下次启动生效。"),
                    ) {
                        vkBatch = it
                        prefs.edit().putBoolean(EngineHost.VK_BATCH_KEY, it).apply()
                    }
                },
                {
                    ActionRow(tr("性能测试"), tr("测量本机的预览、切换风格、导出速度，给出工作尺寸建议。")) {
                        vm.startBenchmark()
                    }
                },
                {
                    val lines = vm.benchmarkLines()
                    if (lines.isNotEmpty()) Column(Modifier.padding(vertical = 12.dp)) {
                        lines.forEach { Hint(it, Modifier.padding(vertical = 3.dp)) }
                    }
                },
                {
                    val clipboard = LocalClipboardManager.current
                    var copied by remember { mutableStateOf(false) }
                    ActionRow(if (copied) tr("已复制诊断信息") else tr("复制诊断信息")) {
                        clipboard.setText(AnnotatedString(vm.diagnostics())); copied = true
                    }
                },
                { Column(Modifier.padding(vertical = 12.dp)) { AboutSection() } },
            ))
            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * One group: its name, then the rows in one container (ui_corners.md 5):
 * the container's outer corners are Corners.l, the rows inside are square,
 * a hairline between them, no seams.
 */
@Composable
private fun SettingsGroup(title: String?, rows: List<@Composable () -> Unit>) {
    if (title != null) Text(title, style = MaterialTheme.typography.labelLarge, color = Palette.OnSurfaceSoft,
        modifier = Modifier.padding(start = 4.dp, top = GroupGap, bottom = 8.dp))
    else Spacer(Modifier.height(8.dp))
    Column(Modifier.fillMaxWidth().clip(Corners.l).background(Palette.Panel)) {
        rows.forEachIndexed { i, row ->
            if (i > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(Palette.OutlineSoft))
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) { row() }
        }
    }
}

/** A name and one line on the left, a chevron on the right; the whole row is the button. */
@Composable
private fun ActionRow(label: String, note: String = "", onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = Palette.OnSurface)
            if (note.isNotBlank()) Hint(note)
        }
        Chevron(0f)
    }
}

/** A fact, not a control: the name over its value. */
@Composable
private fun InfoRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Palette.OnSurface)
        Hint(value)
    }
}

/**
 * A setting with several values: collapsed it shows the current one on the
 * right (the upstream's "a closed section says what is set"); tapped, the
 * choices open under it in place.
 */
@Composable
private fun ChoiceRow(label: String, note: String, value: String, choices: @Composable () -> Unit) {
    var open by rememberSaveable(label) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = if (open) tr("已展开") else tr("已收起") }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = Palette.OnSurface)
                if (!open) Text(value, style = MaterialTheme.typography.bodySmall, color = Palette.OnSurfaceSoft,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val turn by animateFloatAsState(if (open) 90f else 0f, Motion.defaultSpatial(), label = "choice-turn")
            Chevron(turn)
        }
        AnimatedVisibility(open, enter = expandVertically(Motion.defaultSpatial()) + fadeIn(Motion.defaultEffects()),
            exit = shrinkVertically(Motion.defaultSpatial()) + fadeOut(Motion.fastEffects())) {
            Column(Modifier.padding(bottom = 12.dp)) {
                Hint(note, Modifier.padding(bottom = 10.dp))
                choices()
            }
        }
    }
}

/** A right-pointing chevron, turned by [degrees] (90 = open, pointing down). */
@Composable
private fun Chevron(degrees: Float) {
    Canvas(Modifier.size(20.dp).graphicsLayer { rotationZ = degrees }) {
        val u = size.width / 20f
        val w = 1.6f * u
        drawLine(Palette.OnSurfaceSoft, Offset(8 * u, 5 * u), Offset(13 * u, 10 * u), w, StrokeCap.Round)
        drawLine(Palette.OnSurfaceSoft, Offset(13 * u, 10 * u), Offset(8 * u, 15 * u), w, StrokeCap.Round)
    }
}

/** 新照片的胶片和相纸: 无 (the photo as it is), remember the last pair, or a fixed pair picked from the lists. */
@Composable
private fun NewPhotoStocks(ui: UiState, vm: EditorViewModel) {
    val mode = ui.newPhotoMode
    val fixed = mode == EditorViewModel.NEW_FIXED
    val value = if (mode == EditorViewModel.NEW_NONE) tr("无，打开就是原图") else if (!fixed) tr("记住上次用的") else listOf(
        ui.catalog.film(ui.defaultFilm)?.label ?: ui.defaultFilm,
        ui.catalog.paper(ui.defaultPaper)?.label ?: ui.defaultPaper,
    ).joinToString(" · ")
    var picking by remember { mutableStateOf<String?>(null) }
    ChoiceRow(tr("新照片的胶片和相纸"), tr("只对没编辑过的照片生效。"), value) {
        Segmented(options = listOf(tr("无"), tr("记住上次用的"), tr("固定为")),
            selected = when (mode) { EditorViewModel.NEW_NONE -> 0; EditorViewModel.NEW_REMEMBER -> 1; else -> 2 }) { i ->
            if (i == 0) vm.setNewPhotoNone()
            else if (i == 1) vm.setNewPhotoStocks("", "")
            else vm.setNewPhotoStocks(ui.defaultFilm.ifEmpty { ui.edit.film }, ui.defaultPaper.ifEmpty { ui.edit.paper })
        }
        if (fixed) {
            Spacer(Modifier.height(RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton(tr("胶片：") + (ui.catalog.film(ui.defaultFilm)?.label ?: ui.defaultFilm),
                    modifier = Modifier.weight(1f)) { picking = "film" }
                TonalButton(tr("相纸：") + (ui.catalog.paper(ui.defaultPaper)?.label ?: ui.defaultPaper),
                    modifier = Modifier.weight(1f)) { picking = "paper" }
            }
        }
    }
    when (picking) {
        "film" -> StockSheet(tr("新照片的胶片"), ui.catalog.films, ui.defaultFilm, { picking = null }) {
            vm.setNewPhotoStocks(it, ui.defaultPaper)
        }
        "paper" -> StockSheet(tr("新照片的相纸"), ui.catalog.papers, ui.defaultPaper, { picking = null }) {
            vm.setNewPhotoStocks(ui.defaultFilm, it)
        }
    }
}

/** A stock list in a sheet: one 56 dp row per stock, the current one on the inverted fill. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StockSheet(title: String, stocks: List<Stock>, selected: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Palette.PanelHigh) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            PanelHeader(title)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(stocks, key = { it.id }) { s ->
                    val on = s.id == selected
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(Corners.m)
                            .background(if (on) Palette.Accent else Palette.Panel)
                            .clickable(role = Role.RadioButton) { onPick(s.id); onDismiss() }
                            .semantics { contentDescription = s.label + if (on) tr("，当前") else "" }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(s.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.Medium else androidx.compose.ui.text.font.FontWeight.Normal,
                            color = if (on) Palette.OnAccent else Palette.OnSurface)
                        val tags = listOfNotNull(if (s.positive) tr("反转") else null, if (s.bw) tr("黑白") else null)
                        if (tags.isNotEmpty()) Text(tags.joinToString(" "), style = MaterialTheme.typography.labelSmall,
                            color = if (on) Palette.OnAccent else Palette.OnSurfaceSoft)
                    }
                }
            }
            Spacer(Modifier.navigationBarsPadding().height(16.dp))
        }
    }
}
