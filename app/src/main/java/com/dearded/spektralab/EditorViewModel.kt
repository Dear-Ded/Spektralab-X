package com.dearded.spektralab

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.dearded.spektralab.advisor.domain.*
import com.dearded.spektralab.advisor.editor.*
import com.dearded.spektralab.advisor.preferences.AestheticTwin
import com.dearded.spektralab.advisor.session.AdviceSessionController
import com.dearded.spektralab.advisor.session.AdvisorRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class ExportFormat { JPEG, TIFF, HEIF }

/** "full" is the working size; "preview" is the engine's 3400 px tier, for sharing. */
enum class ExportSize(val tier: String) { FULL("full"), SHARE("preview") }

/** TIFF 导出的色彩空间选项，决定输出转换和嵌入的 ICC 配置文件 */
enum class TiffColorSpace(val displayName: String, val targetName: String) {
    SRGB("sRGB", "sRGB"),
    DISPLAY_P3("Display P3", "Display P3"),
    PROPHOTO("ProPhoto RGB", "ProPhoto RGB"),
    ADOBE_RGB("Adobe RGB (1998)", "Adobe RGB (1998)")
}

data class UiState(
    val ready: Boolean = false,
    val busy: String? = tr("正在准备引擎…"),
    val error: String? = null,
    val message: String? = null,
    val catalog: Catalog = Catalog.EMPTY,
    val edit: Edit = Edit(),
    val image: Bitmap? = null,
    val imageTier: String = "",
    val imageVersion: Long = 0L,
    /** The frame before any film, shown while the preview is held down. */
    val before: Bitmap? = null,
    /** Changes even when the same URI is reopened with a different decode or white balance. */
    val previewSource: Long = 0,
    val source: SourceInfo? = null,
    val workingEdge: Int = 4096,
    /** JPEG exports in Display P3 (on by default: Xiaomi flagships have P3 screens). */
    val wideGamut: Boolean = true,
    /** Highlight recovery for phone photos without a gain map, in stops (0 = off). */
    val highlightStops: Float = 0f,
    /** Preview uses the same CAM16 chroma mapping as file exports (WYSIWYG). */
    val wysiwygGamut: Boolean = true,
    /** Automatically expands 0.5 stops of highlight shoulder on smartphone SDR photos. */
    val autoIdt: Boolean = true,
    val maxPixels: Long = 0,
    val deviceSummary: String = "",
    val engineSummary: String = "",
    val rendering: Boolean = false,
    val exporting: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val presets: List<Preset> = emptyList(),
    /** The 正在处理 sheet is open. */
    val showQueue: Boolean = false,
    /** The open photo's shooting data, for the paper frame's caption. */
    val exif: ExifCopy = ExifCopy.NONE,
    /** The full working-size render for 1:1 viewing; dropped on any edit. */
    val detail: Bitmap? = null,
    /** Non-null for a preview-size JPEG color inspection, in this file target. */
    val detailTarget: String? = null,
    /** Normalized `(cx, cy)` when 1:1 Loupe ROI mode is active (>16 MP or explicit Loupe). */
    val detailRegion: Pair<Float, Float>? = null,
    val loadingDetail: Boolean = false,
    /** The film and paper a new photo starts on; "" = the last photo's (remembered). */
    val defaultFilm: String = "",
    val defaultPaper: String = "",
    /** What a newly opened photo starts on: NEW_NONE (every stage 无), NEW_REMEMBER or NEW_FIXED. */
    val newPhotoMode: String = EditorViewModel.NEW_NONE,
    /** Ultra HDR Gainmap attachment policy for JPEG exports (default: slide films only). */
    val ultraHdrMode: UltraHdrMode = UltraHdrMode.AUTO_SLIDE,
    /** True when the open session was composed from two half-frame photos (supports 1-tap swap/flip). */
    val hasDiptychSources: Boolean = false,
) {
    val hasImage get() = source != null
}

class EngineException(message: String, val errorCode: String = ErrorCodes.ENGINE_EXCEPTION) : Exception(ErrorCodes.format(errorCode, message))

class EditorViewModel internal constructor(private val app: Application, startEngineWork: Boolean) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, startEngineWork = true)
    private val prefs = app.getSharedPreferences("settings", 0)
    private val presetStore = PresetStore(prefs)
    private val _ui = MutableStateFlow(UiState(workingEdge = prefs.getInt("working_edge", 4096),
        wideGamut = prefs.getBoolean("wide_gamut", true),
        highlightStops = prefs.getFloat("highlight_stops_v2", 0f),
        wysiwygGamut = prefs.getBoolean("wysiwyg_gamut", true),
        autoIdt = prefs.getBoolean("auto_idt", true),
        defaultFilm = prefs.getString("default_film", "").orEmpty(),
        defaultPaper = prefs.getString("default_paper", "").orEmpty(),
        newPhotoMode = newPhotoMode(prefs),
        ultraHdrMode = UltraHdrMode.fromWire(prefs.getString(UltraHdrWriter.PREF_KEY, null))))
    val ui: StateFlow<UiState> = _ui

    // Touched only on EngineThread, except where marked volatile.
    private var engine = 0L
    // Written on EngineThread; read from the main thread only to cancel, under
    // cancelLock, which release also takes, so a cancel never meets a freed session.
    @Volatile private var session = 0L
    private val cancelLock = Any()
    /** The tier the engine thread is rendering right now, or null. */
    @Volatile private var inFlightTier: String? = null
    private var applied = Edit()
    private var iccPath = ""
    @Volatile private var wanted = Edit.NONE
    private val previewPublication = PreviewPublication(Edit.NONE)
    private var appliedIntent = previewPublication.intent()
    private var sessionOutput = "sRGB"

    private val renders = Channel<Unit>(Channel.CONFLATED)
    // A Layer 2 change: the last render re-packed through the new look, no engine pass.
    private val repacks = Channel<Unit>(Channel.CONFLATED)
    // The open photo and its edit for a new process.
    private val stateFile = File(app.filesDir, "editor-state.json")
    /** The look the native session holds (engine thread). */
    private var appliedLook = Look.NEUTRAL
    // Diagnostics: the raw probe replies and the last events, for the copyable report.
    private var deviceJson = ""
    private var capabilitiesJson = ""
    // Process-lifetime engine, event log and thermal monitor (EngineHost).
    private val host = (app as SpektraLabApp).host
    private val frameEdits = FrameEditAutosave(host.scope, onFailure = { saveFailed("sidecar", it) }) {
        FrameStore.of(app).saveEdit(it.id, it.edit, it.wbK, it.wbTint)
    }
    private val editorState = EditorStateAutosave(host.scope, onFailure = { saveFailed("editor state", it) }) {
        writeAtomicText(stateFile, it.toJson())
    }
    private val loader = SourceLoader(app)
    private val history = EditHistory(kSettleMs, kMaxUndo)
    @Volatile private var formalRevision = 0L
    @Volatile private var advisorOwnsPreview = false
    private var offeredDraft: AdviceCandidate? = null
    private data class AdvisorSave(val receipt: AppliedReceipt, val snapshot: EditorStateSave)
    private var advisorSave: AdvisorSave? = null
    private val advisorController = lazy { AdviceSessionController(viewModelScope, advisorEditor()) }
    internal val assistantSession: AdviceSessionController get() = advisorController.value
    internal val assistantRuntime by lazy { AdvisorRuntime(app, viewModelScope, assistantSession) }
    internal val assistantPreferences get() = (app as SpektraLabApp).assistantPreferences

    private fun log(event: String) = host.events.add(event)
    private fun saveFailed(kind: String, error: Exception) {
        log("$kind save failed: ${error.message}")
        _ui.update { it.copy(message = tr("编辑保存失败，请检查存储空间；稍后会自动重试")) }
    }
    private var lastUri: Uri? = null
    private var diptychSources: Pair<Uri, Uri>? = null
    private var diptychOrientation: DiptychOrientation = DiptychOrientation.AUTO
    // The edit this photo opened with, for 重置全部.
    private var openedEdit: Edit? = null
    private var sourceExif: ExifCopy = ExifCopy.NONE
    private var pendingOpen: Uri? = null
    private val cardScheduler = SelectionPreviewScheduler()
    private val cardCache = object : android.util.LruCache<SelectionPreviewKey, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: SelectionPreviewKey, value: Bitmap) = maxOf(value.allocationByteCount, 256 * 1024)
    }
    @Volatile private var detailRevision = 0L
    // 基准测试结果，用于诊断信息
    private var benchmarkResult by androidx.compose.runtime.mutableStateOf<BenchmarkResult?>(null)

    fun benchmarkLines(): List<String> = benchmarkResult?.let(BenchmarkPolicy::lines).orEmpty()
    private var benchmarkJob: kotlinx.coroutines.Job? = null

    init {
        if (startEngineWork) {
            viewModelScope.launch { startEngine() }
            viewModelScope.launch { renderLoop() }
            viewModelScope.launch { repackLoop() }
            // A lost GPU device reopens the same photo on the new engine, keeping the formal edit.
            viewModelScope.launch { host.generation.drop(1).collect { onEngineReplaced() } }
        }
    }

    private suspend fun onEngineReplaced() {
        val ready = try { host.start(wanted.film, wanted.paper) } catch (e: Throwable) { return }
        if (ready.engine == engine) return
        invalidateAdvisor()
        openJob?.cancelAndJoin()
        withContext(EngineThread.dispatcher) { releaseSession() }
        engine = ready.engine
        log("engine replaced after a lost GPU device; reopening")
        clearPool()
        val uri = lastUri ?: return
        val src = _ui.value.source
        _ui.update { it.copy(message = tr("GPU 重置了一下，已自动重新打开照片，编辑都还在")) }
        launchOpen(uri, wb = (src?.wbK ?: 0.0) to (src?.wbTint ?: 0.0))
    }

    private suspend fun startEngine() {
        try {
            val ready = host.start(wanted.film, wanted.paper)
            engine = ready.engine
            // Imported films live outside engine/ (its reinstall deletes the tree): copy
            // them back in and list them. Nothing to copy leaves the host's catalog as is.
            val catalog = withContext(Dispatchers.IO) {
                val synced = runCatching { UserLibrary.get(app).profiles.syncInto(ready.dir) }.getOrDefault(0)
                if (synced > 0) runCatching { Catalog.load(ready.dir) }.getOrDefault(ready.catalog) else ready.catalog
            }
            iccPath = File(ready.dir, "io/sRGB.icc").absolutePath
            deviceJson = ready.deviceJson
            capabilitiesJson = ready.capabilitiesJson
            val gpu = DeviceProfile.gpu(ready.deviceJson)
            val maxPixels = DeviceProfile.maxPixels(gpu, DeviceProfile.availableMemory(app))
            // First run: pick the working edge from the GPU's buffer cap (3072 on
            // Adreno 7xx, Xiaomi 12-14) instead of a fixed 4096. A user's choice wins.
            val edge = if (prefs.contains("working_edge")) prefs.getInt("working_edge", 4096)
                       else DeviceProfile.recommendedEdge(maxPixels)
            log(if (ready.reused) "engine reused" else "engine ready")
            _ui.update {
                it.copy(
                    ready = true, busy = null, catalog = catalog, workingEdge = edge,
                    deviceSummary = DeviceProfile.summary(gpu),
                    engineSummary = DeviceProfile.summarizeCapabilities(ready.capabilitiesJson),
                    maxPixels = maxPixels,
                )
            }
            val pending = pendingOpen
            // Nothing asked for: back to the photo and edit the last process left (killed, or closed).
            if (pending != null) { pendingOpen = null; open(pending) } else if (lastUri == null) restoreLast()
            // Jobs left by a process the system killed pick up where they were.
            if (host.queue.jobs.value.any { it.active }) host.queue.start()
        } catch (e: Throwable) {
            _ui.update { it.copy(busy = null, error = e.message ?: e.toString()) }
        }
    }

    // --- opening -------------------------------------------------------------

    fun open(uri: Uri) = open(uri, null)

    internal fun open(uri: Uri, frameId: String?) {
        if (!_ui.value.ready) { pendingOpen = uri; return }
        if (_ui.value.exporting) {
            _ui.update { it.copy(message = tr("正在导出，完成后再打开新照片")) }
            return
        }
        diptychSources = null
        if (frameId == null) externalOpens.tryEmit(Unit)
        launchOpen(uri, wb = null, frameId = frameId)
    }

    /** Generates or reuses the zero-bloat sample street scene and opens it immediately. */
    fun openSamplePhoto() {
        if (!_ui.value.ready || _ui.value.exporting) return
        viewModelScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) { SamplePhotoGenerator.ensureSampleUri(app) }
                open(uri)
            } catch (e: Throwable) {
                showMessage(tr("生成试冲样片失败：{0}", e.message ?: "error"))
            }
        }
    }

    /**
     * Composes [uriA] and [uriB] onto a physical `37×24 mm` (`2590×1680`) 135 half-frame canvas
     * and opens it with native C++ `overscan_pair = true` (`1 mm` septum halation bleed + dual dates).
     */
    fun openHalfFramePair(
        uriA: Uri,
        uriB: Uri,
        orientation: DiptychOrientation = DiptychOrientation.AUTO,
    ) {
        if (!_ui.value.ready || _ui.value.exporting) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = tr("正在冲印半格双联底片…"), error = null) }
            try {
                val cur = _ui.value.edit
                val prepared = withContext(Dispatchers.IO) {
                    HalfFrameDiptych.composePair(app, uriA, uriB, orientation, cur.dateOrder)
                }
                diptychSources = uriA to uriB
                diptychOrientation = orientation
                val catalog = _ui.value.catalog
                val baseWithFilm = if (cur.noFilm) {
                    val defFilm = if (catalog.film("kodak_gold_200") != null) "kodak_gold_200" else cur.film
                    withFilm(cur, catalog, defFilm)?.copy(
                        digitalIntermediate = false,
                        unsharpAmount = if (cur.effectsNone) Edit.SCAN_UNSHARP else cur.unsharpAmount,
                    ) ?: cur.copy(noFilm = false, digitalIntermediate = false)
                } else cur
                val preset = Borders.byId("edge_half_pair")
                val framed = if (preset != null) {
                    Edit.withBorder(baseWithFilm, preset, prepared.width, prepared.height)
                } else {
                    Edit.withFilmEdge(baseWithFilm, prepared.width, prepared.height, on = true, format = "135_half", pair = true)
                }
                val diptychEdit = catalog.normalize(
                    Edit.withShooting(framed, prepared.exifA).copy(
                        filmEdge = true,
                        edgeFormat = "135_half",
                        edgePair = true,
                        dateImprint = prepared.dateA.isNotBlank() || prepared.dateB.isNotBlank(),
                        dateText = prepared.dateA,
                        dateTextB = prepared.dateB,
                    )
                )
                externalOpens.tryEmit(Unit)
                openSaved(prepared.compositeUri, diptychEdit, 0.0, 0.0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _ui.update { it.copy(busy = null) }
                showMessage(tr("半格双拼失败：{0}", e.message ?: "error"))
            }
        }
    }

    /** Combines the currently open photo with a newly picked second photo [uriB] into a half-frame diptych. */
    fun appendHalfFrameSecondPhoto(uriB: Uri) {
        val current = diptychSources?.first ?: lastUri ?: return
        openHalfFramePair(current, uriB, DiptychOrientation.AUTO)
    }

    /** Swaps Left/Right (or Top/Bottom) frames of the active half-frame diptych. */
    fun swapHalfFrameOrder() {
        val (a, b) = diptychSources ?: return
        openHalfFramePair(b, a, diptychOrientation)
    }

    /** Toggles between horizontal side-by-side (`37:24`) and vertical stacked (`24:37`) half-frame diptych. */
    fun cycleHalfFrameOrientation() {
        val (a, b) = diptychSources ?: return
        val src = _ui.value.source
        val currentlyVertical = src != null && src.height > src.width
        val next = if (currentlyVertical) DiptychOrientation.HORIZONTAL else DiptychOrientation.VERTICAL
        openHalfFramePair(a, b, next)
    }

    /** Exits half-frame diptych mode and restores the first source photo as a standalone frame. */
    fun exitHalfFrameDiptych() {
        val first = diptychSources?.first ?: return
        diptychSources = null
        open(first)
        showMessage(tr("已退出半格双拼，恢复为第一张照片"))
    }

    /**
     * Light table hook: opens [uri] with a saved [edit] kept whole, geometry
     * and RAW white balance included, the way a white-balance re-decode keeps
     * it. Undo starts over and the EXIF is read for the new photo.
     */
    fun openSaved(uri: Uri, edit: Edit, wbK: Double, wbTint: Double, frameId: String? = null) {
        if (!_ui.value.ready || _ui.value.exporting) { open(uri); return }
        launchOpen(uri, wbK to wbTint, savedEdit = edit, frameId = frameId)
    }

    internal suspend fun flushFrameEdits() = frameEdits.flush()
    fun flushPendingEdits() {
        saveEditorState()
        frameEdits.requestFlush()
        editorState.requestFlush()
    }

    private var openJob: kotlinx.coroutines.Job? = null
    private enum class HistoryMove { UNDO, REDO }

    private data class ReopenEdit(val edit: Edit, val record: Boolean, val historyMove: HistoryMove?)

    /**
     * Opens run one at a time: a newer one first cancels and waits for the
     * older. Two in flight used to leak a whole native session (each released
     * the old one, then both stored theirs) and could delete each other's
     * cached RAW.
     */
    private fun launchOpen(uri: Uri, wb: Pair<Double, Double>?, savedEdit: Edit? = null, change: ReopenEdit? = null,
        frameId: String? = if (wb != null && savedEdit == null) frameEdits.frameId else null) {
        formalRevision++
        invalidateAdvisor()
        invalidateDetail()
        clearOverride(render = false)
        val previous = openJob
        openJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            doOpen(uri, wb, savedEdit, change, frameId)
        }
    }

    /**
     * RAW white balance is chosen at decode (LibRaw multipliers), so a change
     * re-opens the same file keeping the whole edit. [temperatureK] 0 = as shot.
     */
    fun setWhiteBalance(temperatureK: Double, tint: Double) {
        val uri = lastUri ?: return
        if (_ui.value.source?.kind != "raw" || _ui.value.exporting) return
        launchOpen(uri, wb = temperatureK to tint)
    }

    /**
     * Fills the open photo's missing shooting data from [jpeg], a same-shot
     * JPEG the user picked with the system picker (no media permission). Only
     * gaps are filled; the date back and data line follow. Remembered for the
     * source, so a reopen and the export queue carry it.
     */
    fun fillExifFrom(jpeg: Uri) {
        val source = lastUri ?: return
        viewModelScope.launch {
            val (filled, note) = withContext(Dispatchers.IO) { ExifCopy.fillFromJpeg(app, source, sourceExif, jpeg) }
            if (lastUri != source) return@launch
            if (filled !== sourceExif) {
                sourceExif = filled
                val e = wanted
                applyEdit(Edit.withShooting(e, filled).let { if (it.dateText.isEmpty()) it.copy(dateImprint = false) else it }, record = false)
                _ui.update { it.copy(exif = filled) }
            }
            _ui.update { it.copy(message = note) }
        }
    }

    private suspend fun doOpen(uri: Uri, wb: Pair<Double, Double>? = null, savedEdit: Edit? = null,
        change: ReopenEdit? = null, frameId: String? = null) {
        _ui.update { it.copy(busy = tr("正在读取…"), error = null, detail = null) }
        cancelStalePreview()
        // Drop idle bitmap references, but keep the old image and native session
        // usable until the replacement is fully prepared (also on OOM or cancel).
        clearPool()
        var committed = false
        try {
          host.transientSessions.withLease(onWaiting = {
              _ui.update { it.copy(busy = tr("等待当前处理…")) }
          }) {
            _ui.update { it.copy(busy = tr("正在读取…")) }
          withSessionCandidate(EngineThread.dispatcher, NativeEngine::release) { candidate ->
            val resolver = app.contentResolver
            // A query plus a 4-byte header read: a cloud provider can block for seconds.
            val (name, raw) = withContext(Dispatchers.IO) {
                val n = loader.displayName(uri)
                n to loader.isRaw(n, resolver.getType(uri), uri)
            }
            val requested = change?.edit ?: savedEdit?.let(_ui.value.catalog::normalize) ?: wanted
            val resetHistory = wb == null || savedEdit != null
            val edge = _ui.value.workingEdge
            // The film edge lays the frame on a canvas up to 1.6x its area, and the
            // canvas is one GPU buffer: on Adreno 7xx (Xiaomi 12-14) that buffer is
            // capped at 128 MiB. A re-decode with the edge on keeps the canvas inside.
            val maxPixels = _ui.value.maxPixels.let {
                if (wb != null && requested.filmEdge && it > 0) it * 10 / 16 else it
            }
            // Rotation and crop belong to one photo; the look (film, paper, effects) carries over.
            // A white-balance re-decode is the same photo: everything is kept.
            // The film edge is turned off with the crop (the engine refuses a frame
            // that is not the gate's shape); the date back follows the new photo's EXIF.
            val nextExif = if (resetHistory) withContext(Dispatchers.IO) { ExifCopy.read(app, uri) } else sourceExif
            // Every new frame is metered, a phone photo too: upstream meters JPEG
            // and RAW alike ("balanced", a log average that a bright sky barely moves).
            val carried = _ui.value.catalog.normalize(if (wb != null) requested else requested.copy(
                autoExposure = true,
                rawDevelopment = RawDevelopmentMode.NEUTRAL, rawAutoExposure = true, rawExposureEv = 0.0,
                quarterTurns = 0, flipH = false,
                cropX = 0.0, cropY = 0.0, cropW = 1.0, cropH = 1.0, cropAspect = 0.0,
                filmEdge = false, edgePair = false, dateTextB = "",
            ).let { Edit.withShooting(it, nextExif) }.let { if (it.dateText.isEmpty()) it.copy(dateImprint = false) else it }
                // A border that crops or sets a film edge belongs to the last photo's
                // geometry; a pure paper frame (data bar, mat) carries over as a look.
                .let {
                    val p = Borders.byId(it.borderId)
                    if (wb == null && p != null && (p.edge != null || p.crop > 0)) it.copy(frame = FrameSpec(), borderId = "none") else it
                })
            // Upstream PR #53: the chosen pair only for a photo with no saved edit.
            // Smart Source Routing (v0.5): non-RAW phone JPEGs/HEICs start on gentle everyday
            // colour negative ("lab_daily" at 70% finish) when the user hasn't explicitly pinned
            // new_photo_mode; RAW/DNG files always keep neutral decode for pro workflows.
            val baseLook = if (wb == null) withNewPhotoStocks(carried) else carried
                    val smartStyled = wb == null && savedEdit == null && change == null && !raw &&
                        !prefs.contains("new_photo_mode") && !prefs.contains("default_film") &&
                        prefs.getBoolean("smart_phone_film", true)
                    val look = if (smartStyled) {
                Style.ALL.firstOrNull { it.id == "lab_daily" }
                    ?.atStrength(0.7f.toDouble())
                    ?.applyTo(baseLook, _ui.value.catalog)
                    ?: baseLook
            } else baseLook
            val (wbK, wbTint) = wb ?: (0.0 to 0.0)
            val handle: Long
            if (raw) {
                // Assigned inside the IO hop: a cancel that lands as it returns
                // still leaves the descriptor (or copy) where finally closes it.
                var input: RawInput? = null
                handle = try {
                    withContext(Dispatchers.IO) { input = loader.rawInput(uri, name) }
                    val path = input!!.path
                    _ui.update { it.copy(busy = tr("正在解码 RAW…")) }
                    withRawOpenCancellation { cancellation ->
                        withContext(EngineThread.dispatcher) {
                            val params = Edit.openingParams(look, inputSpace = INPUT_SPACE, linear = true).toString()
                            val h = NativeEngine.openRawCancellableV1(engine, path, edge, maxPixels, params, wbK, wbTint, cancellation)
                            if (h == 0L) {
                                if (NativeEngine.lastWasCancelled()) throw kotlinx.coroutines.CancellationException("RAW open cancelled")
                                throw EngineException(tr("打开失败：{0}", NativeEngine.lastError()))
                            }
                            candidate.own(h)
                            h
                        }
                    }
                } finally {
                    input?.close()
                }
            } else {
                var photo: Photo? = null
                handle = try {
                    withContext(Dispatchers.IO) { photo = loader.decodePhoto(uri, edge, maxPixels) }
                    _ui.update { it.copy(busy = if (photo!!.hdr) tr("正在恢复 HDR 高光…") else tr("正在打开…")) }
                    withContext(EngineThread.dispatcher) {
                        val input = photo!!
                        photo = null // openPhotoSession owns and recycles it, including on failure.
                        val effectiveStops = SourceLoader.suggestAutoHighlightStops(
                            exifMake = nextExif.make,
                            exifModel = nextExif.model,
                            isRaw = false,
                            hasGainmap = input.hdr,
                            userHighlightStops = _ui.value.highlightStops,
                            autoIdtEnabled = _ui.value.autoIdt,
                        )
                        val opened = openPhotoSession(engine, input, effectiveStops) { space, linear ->
                            Edit.openingParams(look, inputSpace = space, linear = linear).toString()
                        }
                        val h = opened.handle
                        if (h == 0L) throw EngineException(tr("打开失败：{0}", NativeEngine.lastError()))
                        candidate.own(h)
                        if (opened.linear) log("ultra hdr gain map applied")
                        h
                    }
                } finally {
                    photo?.recycle()
                }
            }
            val displaySpace = DisplayColor.space
            val wysiwyg = _ui.value.wysiwygGamut
            val (edit, info, before) = withContext(EngineThread.dispatcher) {
                // The screen's space: Display P3 when the window is wide-gamut.
                if (!NativeEngine.setOutput(handle, displaySpace, wysiwyg))
                    throw EngineException("display transform: ${NativeEngine.lastError()}")
                val params = NativeEngine.getParams(handle)?.let(::JSONObject) ?: JSONObject()
                val edit = Edit.fromParams(params, look)
                Triple(edit, JSONObject(NativeEngine.sourceInfo(handle)), NativeEngine.beforeBitmap(handle))
            }
            // Allocate the replacement UI before transferring native ownership.
            val nextUi = _ui.value.copy(
                    busy = null, edit = edit, image = null, imageTier = "",
                    imageVersion = _ui.value.imageVersion + 1,
                    before = before, exif = nextExif,
                    previewSource = _ui.value.previewSource + 1, detail = null, loadingDetail = false,
                    canUndo = if (resetHistory) false else history.canUndo,
                    canRedo = if (resetHistory) false else history.canRedo,
                    source = SourceInfo(
                        name = name,
                        width = info.optInt("width"), height = info.optInt("height"),
                        sourceWidth = info.optInt("sourceWidth"), sourceHeight = info.optInt("sourceHeight"),
                        kind = info.optString("kind"),
                        camera = listOf(info.optString("make"), info.optString("model"))
                            .filter { s -> s.isNotBlank() }.joinToString(" "),
                        asShotK = info.optDouble("asShotK", 0.0), asShotTint = info.optDouble("asShotTint", 0.0),
                        wbK = info.optDouble("wbK", 0.0), wbTint = info.optDouble("wbTint", 0.0),
                        rawStatsBinned = info.optBoolean("rawStatsBinned", false),
                        rawStatsReady = info.optBoolean("rawStatsReady", false),
                        inputPrecision = info.optString("inputPrecision"),
                        inputPrecisionNote = info.optString("inputPrecisionNote"),
                    ),
                )
            var retired = 0L
            try {
                candidate.commit { replacement ->
                    withContext(EngineThread.dispatcher) {
                        retired = synchronized(cancelLock) {
                            session.also { session = replacement }
                        }
                        applied = edit
                        appliedLook = Look.NEUTRAL
                        wanted = edit
                        previewPublication.replaceSource(replacement)
                        appliedIntent = previewPublication.request(edit)
                        sessionOutput = displaySpace
                    }
                    // No suspension between these fields and the UI publication:
                    // saving/exporting can never pair an old source with a new URI.
                    lastUri = uri
                    sourceExif = nextExif
                    lastOpenedAny = true
                    if (resetHistory) {
                        val initialEdit = NewPhotoDefaults.startingEdit(_ui.value.catalog, prefs, nextExif, edit)
                        openedEdit = initialEdit
                        history.clear()
                        if (smartStyled && initialEdit != edit) {
                            history.recordSeparate(initialEdit, edit)
                        }
                    }
                    val historyMove = change?.historyMove
                    val adoption = historyMove?.let { moveHistory(it, _ui.value.edit) }
                    if (change != null) {
                        if (change.record) history.record(_ui.value.edit, edit, android.os.SystemClock.uptimeMillis())
                        rememberPair(_ui.value.edit, edit)
                    }
                    frameEdits.opened(frameId, edit, nextUi.source!!.wbK, nextUi.source.wbTint, reopening = !resetHistory)
                    _ui.value = nextUi.copy(
                        canUndo = history.canUndo,
                        canRedo = history.canRedo,
                        hasDiptychSources = diptychSources != null,
                    )
                    saveEditorState()
                    updateHistoryAdoption(historyMove, adoption)
                    cardCache.evictAll()
                    committed = true
                }
            } finally {
                // The candidate has been adopted before any native release can fail.
                if (retired != 0L) withContext(NonCancellable) {
                    withContext(EngineThread.dispatcher) { NativeEngine.release(retired) }
                }
            }
            log("open ${if (raw) "raw" else "photo"} ${info.optInt("sourceWidth")}x${info.optInt("sourceHeight")} -> ${info.optInt("width")}x${info.optInt("height")}")
            // Say so when the frame was scaled down, so a smaller export is not a surprise.
            val sw = info.optInt("sourceWidth"); val sh = info.optInt("sourceHeight")
            val ww = info.optInt("width"); val wh = info.optInt("height")
            if (wb == null && sw > 0 && (ww < sw || wh < sh)) {
                _ui.update {
                    it.copy(message = tr("原图 {0}×{1}，实际工作尺寸 {2}×{3}；受设置、GPU 和内存上限共同限制。", sw, sh, ww, wh))
                }
            }
            renders.trySend(Unit)
            if (frameId != null) host.scope.launch(Dispatchers.IO) {
                try { FrameStore.of(app).setSize(frameId, ww, wh) }
                catch (e: Exception) {
                    log("frame dimensions save failed: ${e.message}")
                    showMessage(tr("照片尺寸记录保存失败，请检查存储空间"))
                }
            }
            // The previous photo's read grant is retained until the new one lands.
            if (wb == null) withContext(NonCancellable + Dispatchers.IO) { holdGrant(uri) }
          }
          }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e   // superseded by a newer open, or the editor closed: not an error
        } catch (e: OutOfMemoryError) {
            log("open failed: out of memory")
            _ui.update { it.copy(busy = null, error = tr("内存不足，请在“设置”里把工作尺寸调小后重试")) }
        } catch (e: Throwable) {
            log("open failed: ${e.message ?: e}")
            _ui.update { it.copy(busy = null, error = e.message ?: e.toString()) }
        } finally {
            if (!committed) {
                _ui.update { it.copy(busy = null) }
                // Requests skipped while opening still belong to the intact old session.
                if (session != 0L) {
                    renders.trySend(Unit)
                    saveEditorState()
                }
            }
        }
    }

    private fun thermalHeadroom(): Float = host.thermal.headroom()

    private fun releaseSession() = synchronized(cancelLock) {
        if (session != 0L) NativeEngine.release(session)
        session = 0L
        previewPublication.replaceSource(0L)
    }

    /**
     * A new edit makes the slow preview render in flight stale: stop it at its
     * next node so the live render for the new edit starts at once, instead of
     * after a whole full-resolution pass. Live renders are left to finish, or
     * a slider drag would never show anything.
     */
    private fun cancelStalePreview() = synchronized(cancelLock) {
        if ((inFlightTier == "preview" || inFlightTier == "detail") && session != 0L) NativeEngine.cancel(session)
    }

    // --- editing and rendering -------------------------------------------------

    fun update(edit: Edit) {
        // The film edge lays the frame on a canvas up to 1.6x its area (the 6x17
        // strip and the 135 rebate). Past the GPU buffer cap that canvas cannot be
        // rendered at all (and reset the driver in another port), so the photo is
        // re-decoded smaller first, with the whole edit kept.
        val src = _ui.value.source
        val uri = lastUri
        if (edit.filmEdge && !_ui.value.edit.filmEdge && src != null && uri != null &&
            _ui.value.maxPixels > 0 && src.width.toLong() * src.height * 16 / 10 > _ui.value.maxPixels) {
            applyEdit(edit, record = true, render = false)
            _ui.update { it.copy(message = tr("加边框后画布超出 GPU 单缓冲上限，已按更小尺寸重新打开")) }
            launchOpen(uri, wb = src.wbK to src.wbTint)
            return
        }
        applyEdit(edit, record = true)
    }

    internal suspend fun whiteBalanceReference(edit: Edit, source: Long): WhiteBalanceReference? {
        val reference = try { withContext(EngineThread.dispatcher) {
            if (session == 0L || _ui.value.busy != null || _ui.value.previewSource != source ||
                wanted != edit || applied != edit || override != null) return@withContext null
            applyLook(edit.look)
            NativeEngine.whiteBalanceReferenceV1(session)?.let(WhiteBalanceReference::fromNative)
        } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        return reference.takeIf { _ui.value.previewSource == source && _ui.value.edit == edit && _ui.value.busy == null }
    }

    internal fun applyWhiteBalancePick(edit: Edit, source: Long, pick: WhiteBalancePick) {
        if (_ui.value.previewSource != source || _ui.value.edit != edit || _ui.value.busy != null) {
            showMessage(tr("照片或调整已改变，请重新取样")); return
        }
        history.endGroup()
        update(edit.copy(look = edit.look.copy(temperature = pick.temperature, tint = pick.tint)))
        history.endGroup()
        showMessage(tr("已校正色温和色调，可撤销"))
    }

    private fun rememberPair(current: Edit, edit: Edit) {
        if (edit.film != current.film || edit.paper != current.paper || edit.noFilm != current.noFilm ||
            edit.digitalIntermediate != current.digitalIntermediate || edit.scanFilm != current.scanFilm)
            prefs.edit().putString("last_film", edit.film).putString("last_paper", edit.paper)
                .putBoolean("last_no_film", edit.noFilm).putBoolean("last_di", edit.digitalIntermediate)
                .putBoolean("last_scan_film", edit.scanFilm).apply()
    }

    private fun applyEdit(raw: Edit, record: Boolean, render: Boolean = true, historyMove: HistoryMove? = null,
        advisorCommit: Boolean = false) {
        val edit = _ui.value.catalog.normalize(raw)
        val src = _ui.value.source
        val uri = lastUri
        // Keep the accepted edit/save/history intact until a full-source candidate
        // has decoded and validated the requested development metadata.
        if (src != null && uri != null && (edit.requiresRawDevelopmentSource(src) || !edit.sameNegativeScanAs(_ui.value.edit))) {
            cancelStalePreview()
            launchOpen(uri, wb = src.wbK to src.wbTint, change = ReopenEdit(edit, record, historyMove))
            return
        }
        // The real edit renders below; after an override the engine holds the override's
        // params, so even a look-only change must develop again, not re-pack.
        val current = _ui.value.edit
        val wasAdvisorPreview = advisorOwnsPreview
        if (edit != current) {
            formalRevision++
            if (!advisorCommit) invalidateAdvisor()
        }
        val wasOverridden = clearOverride(render = false)
        if (edit != current || wasOverridden) invalidateDetail()
        // "记住上次用的" across a restart: a new process would start on 无 otherwise.
        rememberPair(current, edit)
        if (advisorCommit) history.recordSeparate(current, edit)
        else if (record) history.record(current, edit, android.os.SystemClock.uptimeMillis())
        val adoption = historyMove?.let { moveHistory(it, current) }
        wanted = edit
        previewPublication.request(edit)
        host.lastInteraction = android.os.SystemClock.uptimeMillis()
        _ui.update {
            it.copy(edit = edit, canUndo = history.canUndo, canRedo = history.canRedo,
                detail = if (edit == it.edit) it.detail else null)
        }
        frameEdits.changed(edit)
        saveEditorState()
        updateHistoryAdoption(historyMove, adoption)
        if (advisorCommit) endAdvisorPreview()
        // A sharp preview of the previous edit is now wasted work: stop it so the
        // live render of this one starts at once.
        // Only the look moved: the print is the same, so re-pack it (a few ms)
        // instead of developing again. Anything else renders, look included.
        val outputOnly = !wasOverridden && !wasAdvisorPreview && edit != current && edit.sameRenderInputAs(current)
        if (outputOnly && _ui.value.image != null) { if (render) repacks.trySend(Unit); return }
        cancelStalePreview()
        if (render) renders.trySend(Unit)
    }

    internal fun canOpenAssistant(): Boolean = _ui.value.let {
        it.hasImage && it.busy == null && !it.exporting && session != 0L
    }

    internal fun canAnalyzeAssistantPreview(): Boolean = _ui.value.let { state ->
        canOpenAssistant() && !state.rendering && state.image != null &&
            previewPublication.shownFrame()?.let(previewPublication::current) == true
    }

    private fun currentAdvisorEntry(entry: EditSnapshot): Boolean {
        val state = _ui.value
        val ticket = entry.ticket
        return state.busy == null && session != 0L && state.previewSource == ticket.photoSessionId &&
            formalRevision == ticket.formalRevision && host.generation.value.toLong() == ticket.engineGeneration &&
            state.edit == entry.edit
    }

    private fun invalidateAdvisor() {
        advisorSave = null
        if (advisorController.isInitialized()) assistantSession.invalidate()
    }

    private fun endAdvisorPreview() {
        offeredDraft = null
        if (!advisorOwnsPreview) return
        val shown = previewPublication.shownFrame()
        if (shown?.intent?.edit != wanted || !previewPublication.current(shown)) {
            previewPublication.changeOwner(wanted)
            cancelStalePreview()
            renders.trySend(Unit)
        }
        advisorOwnsPreview = false
        _ui.update { it.copy(rendering = false) }
    }

    private fun advisorEditor(): AdvisorEditorPort = object : AdvisorEditorPort {
        override fun capture(): EditSnapshot {
            check(canOpenAssistant())
            val state = _ui.value
            return EditSnapshot(state.edit, RequestTicket(state.previewSource, formalRevision, 0,
                host.generation.value.toLong(), 0, 0))
        }

        override fun catalog(): Catalog = _ui.value.catalog
        override fun current(snapshot: EditSnapshot) = currentAdvisorEntry(snapshot)
        override fun endPreview() = endAdvisorPreview()

        override suspend fun render(edit: Edit, entry: EditSnapshot): Boolean =
            renderAdvisor(edit, entry) == AdvisorRenderResult.SHOWN

        override suspend fun restore(entry: EditSnapshot) = render(entry.edit, entry)

        override fun offered(candidate: AdviceCandidate, entry: EditSnapshot) {
            val shown = previewPublication.shownFrame()
            if (current(entry) && shown?.intent?.edit == candidate.edit && previewPublication.current(shown))
                offeredDraft = candidate
        }

        override suspend fun renderCinematicCandidate(candidate: AdviceCandidate, entry: EditSnapshot, base: EditSnapshot) =
            renderAdvisor(candidate.edit, entry, base.edit, candidate.directionalLight?.let { CinematicRetryGoal.Direction(it.brightSide) })

        override suspend fun renderReducedCinematicCandidate(candidate: AdviceCandidate, entry: EditSnapshot, base: EditSnapshot) =
            renderAdvisor(candidate.edit, entry, base.edit,
                candidate.directionalLight?.let { CinematicRetryGoal.Direction(it.brightSide) } ?: CinematicRetryGoal.Contrast)

        override suspend fun statistics(snapshot: EditSnapshot, entry: EditSnapshot): AdviceStatistics? =
            withContext(EngineThread.dispatcher) {
                val bitmap = _ui.value.image ?: return@withContext null
                val frame = previewPublication.shownFrame() ?: return@withContext null
                fun matches() = current(entry) && !ui.value.rendering && ui.value.image === bitmap &&
                    previewPublication.shownFrame() == frame && previewPublication.current(frame) &&
                    frame.intent.edit == snapshot.edit && frame.output == sessionOutput
                if (!matches()) return@withContext null
                AdvisorStatisticsSampler.sample(bitmap, frame.output, entry.ticket.formalRevision, frame.sequence)
                    ?.takeIf { matches() }
            }

        override suspend fun commit(candidate: AdviceCandidate, entry: EditSnapshot, learnAdoption: Boolean): CommittedDraft {
            if (!current(entry) || offeredDraft !== candidate) throw AdviceFailure(AdviceError.STALE_RESULT)
            val verified = AdviceProjection.commitEdit(entry, candidate, catalog())
            applyEdit(verified, record = true, render = false, advisorCommit = true)
            val receipt = AppliedReceipt(candidate.id, entry.ticket.photoSessionId, formalRevision)
            val save = AdvisorSave(receipt, checkNotNull(editorStateSnapshot()))
            advisorSave = save
            val target = if (save.snapshot.frameId == null) SaveTarget.EDITOR_STATE else SaveTarget.SIDECAR
            val record: ((SaveReceipt) -> Unit)? = if (learnAdoption) {
                val preferences = assistantPreferences
                preferences.capture(entry, candidate, verified, receipt, target)
                    ?.also(history::attachAdoption)?.let { pending -> { saved -> preferences.record(pending, saved) } }
            } else null
            return CommittedDraft(receipt, target, writeAdvisorSave(save.snapshot), record)
        }

        override fun retrySave(applied: AppliedReceipt): Deferred<Unit> {
            val save = advisorSave
            if (save?.receipt != applied || applied.revision != formalRevision ||
                applied.photoSessionId != ui.value.previewSource || ui.value.busy != null)
                throw AdviceFailure(AdviceError.STALE_RESULT)
            return writeAdvisorSave(save.snapshot)
        }
    }

    private fun writeAdvisorSave(snapshot: EditorStateSave): Deferred<Unit> = snapshot.frameId?.let {
        frameEdits.saveNow(FrameEditSave(it, snapshot.edit, snapshot.wbK, snapshot.wbTint))
    } ?: editorState.saveNow(snapshot)

    private suspend fun renderAdvisor(edit: Edit, entry: EditSnapshot, base: Edit? = null,
        goal: CinematicRetryGoal? = null): AdvisorRenderResult {
        val failed = AdvisorRenderResult.FAILED
        if (!currentAdvisorEntry(entry)) return failed
        val previous = previewPublication.shownFrame()
        if (base == null && previous?.intent?.edit == edit && previewPublication.current(previous))
            return AdvisorRenderResult.SHOWN
        val intent = if (!advisorOwnsPreview) {
            invalidateDetail()
            override = null
            advisorOwnsPreview = true
            previewPublication.changeOwner(edit)
        } else previewPublication.request(edit)
        cancelStalePreview()
        _ui.update { it.copy(rendering = true) }
        fun current() = advisorOwnsPreview && currentAdvisorEntry(entry) && previewPublication.intent() == intent

        try {
            host.yieldToExport()
            var result = failed
            val preview = withContext(EngineThread.dispatcher) {
                if (!current()) return@withContext null
                inFlightTier = "preview"
                try {
                    val whites = if (base == null) null else
                        advisorReferenceWhites(base, previous, goal) ?: return@withContext null
                    if (!current() || applyIntent(intent) != null) return@withContext null
                    val frame = previewPublication.frame(session, intent, "preview", sessionOutput)
                    val bitmap = renderPooled("preview") ?: run {
                        if (NativeEngine.lastWasDeviceLost()) {
                            val lost = engine
                            viewModelScope.launch { runCatching { host.recover(lost) } }
                        }
                        return@withContext null
                    }
                    if (whites != null) {
                        val after = CinematicWhites.measure(bitmap, frame.output, goal)
                        if (after == null || !whites.permits(after) || goal != null && !whites.improves(after, goal)) {
                            result = when {
                                after == null -> failed
                                !whites.permits(after) -> AdvisorRenderResult.HIGHLIGHTS_CLIPPED
                                else -> AdvisorRenderResult.NO_IMPROVEMENT
                            }
                            returnSpare(frame.tier, bitmap)
                            return@withContext null
                        }
                    }
                    previewPublication.keep(frame)
                    frame to bitmap
                } finally { inFlightTier = null }
            } ?: return result
            val (frame, bitmap) = preview
            if (!current() || !previewPublication.publish(frame)) {
                returnSpare(frame.tier, bitmap)
                return failed
            }
            retire(frame.tier, bitmap)
            _ui.update { it.copy(image = bitmap, imageTier = frame.tier, imageVersion = it.imageVersion + 1) }
            return AdvisorRenderResult.SHOWN
        } catch (_: OutOfMemoryError) {
            return failed
        } finally {
            if (current()) _ui.update { it.copy(rendering = false) }
        }
    }

    /** Engine thread; only a sharp reference in the same output space can be reused. */
    private suspend fun advisorReferenceWhites(base: Edit, previous: PreviewFrame<Edit>?,
        goal: CinematicRetryGoal?): CinematicWhites? {
        val shown = _ui.value.image
        if (shown != null && previous?.intent?.edit == base && previous.tier == "preview" &&
            previous.output == sessionOutput && previewPublication.shownFrame() == previous)
            return CinematicWhites.measure(shown, previous.output, goal)
        if (applyIntent(PreviewIntent(previewPublication.intent().revision, base)) != null) return null
        val scratch = NativeEngine.renderBitmap(session, "preview") ?: return null
        return try {
            DisplayColor.tagOutput(scratch, sessionOutput)
            CinematicWhites.measure(scratch, sessionOutput, goal)
        } finally { scratch.recycle() }
    }

    /**
     * Renders 1:1 viewing: full working size below [kMaxDetailPixels], or a fast
     * physical-micron-equivalent 1:1 Loupe ROI above [kMaxDetailPixels] so 24-50 MP
     * frames inspect 1:1 grain and halation in ~30 ms without 160 MB Bitmaps.
     */
    fun loadDetail(centerX: Float = 0.5f, centerY: Float = 0.5f) = loadInspection(null, centerX, centerY)

    fun loadExportProof(target: String) {
        require(target == "sRGB" || target == "Display P3")
        loadInspection(target, 0.5f, 0.5f)
    }

    private fun loadInspection(target: String?, centerX: Float = 0.5f, centerY: Float = 0.5f) {
        val state = _ui.value
        val src = state.source ?: return
        val useRegion = target == null && src.width.toLong() * src.height > kMaxDetailPixels
        if (advisorOwnsPreview || state.loadingDetail || state.exporting || state.busy != null) return
        if (!useRegion && state.detail != null) return
        clearOverride(render = true)
        val edit = state.edit
        val intent = previewPublication.intent()
        val revision = ++detailRevision
        var identity: PreviewFrame<Edit>? = null
        fun current() = detailRevision == revision && _ui.value.edit == edit &&
            _ui.value.source === src && _ui.value.busy == null && previewPublication.intent() == intent &&
            (identity?.let { previewPublication.current(it) } ?: true)
        _ui.update { it.copy(loadingDetail = true) }
        viewModelScope.launch {
            try {
                val bitmap = withContext(EngineThread.dispatcher) {
                    if (!current() || session == 0L) return@withContext null
                    applyWanted(intent)?.let { throw EngineException(tr("参数无效：{0}", it)) }
                    identity = previewPublication.frame(session, appliedIntent,
                        if (target == null) "full" else "preview", target ?: sessionOutput)
                    inFlightTier = "detail"
                    try {
                        val rendered = when {
                            useRegion -> NativeEngine.renderRegionBitmapV1(session, centerX, centerY, 1280)
                            target == null -> NativeEngine.renderBitmap(session, "full")
                            else -> NativeEngine.renderProofBitmap(session, "preview", target)
                        }
                        if (rendered == null) {
                            if (NativeEngine.lastWasCancelled()) return@withContext null
                            throw EngineException(tr("渲染失败：{0}", NativeEngine.lastError()))
                        }
                        try {
                            DisplayColor.tagOutput(rendered, target ?: sessionOutput)
                        } catch (e: Throwable) {
                            rendered.recycle()
                            throw e
                        }
                        rendered
                    } finally {
                        inFlightTier = null
                    }
                }
                if (bitmap != null) {
                    if (current()) {
                        val prev = _ui.value.detail
                        _ui.update {
                            it.copy(
                                detail = bitmap,
                                detailTarget = target,
                                detailRegion = if (useRegion) (centerX.coerceIn(0f, 1f) to centerY.coerceIn(0f, 1f)) else null,
                            )
                        }
                        if (prev != null && prev !== bitmap) prev.recycle()
                        log("${if (useRegion) "detail-loupe" else if (target == null) "detail" else "color preview $target"} ${bitmap.width}x${bitmap.height}")
                    } else bitmap.recycle()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                if (current()) _ui.update { it.copy(message = tr("内存不足，无法打开图像预览")) }
            } catch (e: Throwable) {
                if (current()) _ui.update { it.copy(message = e.message ?: e.toString()) }
            } finally {
                if (detailRevision == revision) _ui.update { it.copy(loadingDetail = false) }
            }
        }
    }

    private fun invalidateDetail() {
        ++detailRevision
        synchronized(cancelLock) {
            if (inFlightTier == "detail" && session != 0L) NativeEngine.cancel(session)
        }
        _ui.update { it.copy(detail = null, detailTarget = null, detailRegion = null, loadingDetail = false) }
    }

    fun closeDetail() = invalidateDetail()

    fun undo() {
        if (_ui.value.busy != null) return
        applyEdit(history.undoTarget ?: return, record = false, historyMove = HistoryMove.UNDO)
    }

    fun redo() {
        if (_ui.value.busy != null) return
        applyEdit(history.redoTarget ?: return, record = false, historyMove = HistoryMove.REDO)
    }

    private fun moveHistory(move: HistoryMove, current: Edit) = when (move) {
        HistoryMove.UNDO -> history.undoAdoption.also { history.undo(current) }
        HistoryMove.REDO -> history.redoAdoption.also { history.redo(current) }
    }

    private fun updateHistoryAdoption(move: HistoryMove?, adoption: PendingAssistantAdoption?) {
        if (adoption == null) return
        when (checkNotNull(move)) {
            HistoryMove.UNDO -> assistantPreferences.undo(adoption)
            HistoryMove.REDO -> assistantPreferences.redo(adoption) {
                writeAdvisorSave(checkNotNull(editorStateSnapshot()))
            }
        }
    }

    /**
     * 重置全部: back to how the photo opened (style, stocks, every parameter,
     * border, crop), RAW white balance back to as shot. One undo step, so 撤销
     * brings the edit back.
     */
    fun resetAll() {
        if (!_ui.value.hasImage || _ui.value.exporting) return
        val clean = NewPhotoDefaults.startingEdit(_ui.value.catalog, prefs, sourceExif, _ui.value.edit)
        openedEdit = clean
        applyEdit(clean, record = true)
        val src = _ui.value.source
        val uri = lastUri
        if (src != null && uri != null && src.kind == "raw" && (src.wbK != 0.0 || src.wbTint != 0.0))
            launchOpen(uri, wb = 0.0 to 0.0)
        // The screen says so, with 撤销 on the message.
    }

    // --- presets: film, paper and print/effects only, never per-photo settings ---

    fun loadPresets() = _ui.update { it.copy(presets = presetStore.load()) }

    fun savePreset(name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) return
        val list = presetStore.save(Preset.of(clean, _ui.value.edit))
        _ui.update { it.copy(presets = list, message = tr("已保存预设“{0}”", clean)) }
    }

    fun applyPreset(preset: Preset) {
        val catalog = _ui.value.catalog
        // A preset saved on another build may name a stock this one does not ship.
        if (catalog.films.isNotEmpty() && catalog.film(preset.film) == null) {
            _ui.update { it.copy(message = tr("预设里的胶片不存在：{0}", preset.film)) }
            return
        }
        update(preset.applyTo(_ui.value.edit))
    }

    /** A one-tap style (Styles.kt): film, paper, print, effects and its finish (plus optional scene border). */
    fun applyStyle(style: Style) {
        val state = _ui.value
        val src = state.source
        val next = style.applyTo(
            edit = state.edit,
            catalog = state.catalog,
            srcW = src?.width ?: 0,
            srcH = src?.height ?: 0,
            includeBorder = style.borderId != null,
        ) ?: run {
            _ui.update { it.copy(message = tr("这个风格用的胶片不在当前版本里")) }
            return
        }
        update(next)
    }

    /** Automatically mounts a film stock when the user turns on a film border or date stamp from 胶片「无」. */
    fun ensureFilmReady(e: Edit): Edit {
        if (!e.noFilm) return e
        val catalog = _ui.value.catalog
        val mounted = withFilm(e, catalog, e.film)?.copy(
            digitalIntermediate = false,
            unsharpAmount = if (e.effectsNone) Edit.SCAN_UNSHARP else e.unsharpAmount,
        ) ?: e.copy(noFilm = false, digitalIntermediate = false)
        return catalog.normalize(mounted)
    }

    /** Renders an opt-in editorial Recipe Share Card (`SPK3` QR) to `cacheDir/share/` for sharing. */
    suspend fun createRecipeShareCardFile(title: String = ""): File? {
        val state = _ui.value
        val bmp = state.image ?: return null
        if (bmp.isRecycled) return null
        return try {
            val copy = withContext(EngineThread.dispatcher) {
                if (bmp.isRecycled) null else bmp.copy(Bitmap.Config.ARGB_8888, false)
            } ?: return null
            withContext(Dispatchers.Default) {
                val card = try {
                    SpkQrCodec.renderRecipeShareCard(copy, state.edit, state.catalog, title, context = app)
                } finally {
                    copy.recycle()
                }
                try {
                    SpkQrCodec.writeRecipeCardToShareCache(app, card, state.edit.film)
                } finally {
                    card.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            showMessage(tr("生成配方分享卡失败：{0}", e.message ?: "error"))
            null
        }
    }

    fun deletePreset(name: String) = _ui.update { it.copy(presets = presetStore.delete(name)) }

    fun pickFilm(id: String) {
        val state = _ui.value
        update(withFilm(state.edit, state.catalog, id) ?: return)
    }

    /** 胶片「无」: the photo itself. Film and paper stay chosen, so picking a film brings them back. */
    fun pickNoFilm() = update(_ui.value.edit.copy(noFilm = true))

    /** 风格「无」: no film, no film effects, no Layer 2; geometry and border stay. */
    fun clearStyle() = update(_ui.value.edit.withoutStyle())

    /** Only composed cards request work. Cache exact recipes, including the finish and display space. */
    suspend fun selectionPreview(edit: Edit): Bitmap? {
        val state = _ui.value
        if (state.source == null || state.busy != null) return null
        val key = SelectionPreviewKey(state.previewSource, state.catalog.normalize(edit).forSelectionPreview(), DisplayColor.space)
        fun current() = _ui.value.previewSource == key.source && _ui.value.busy == null
        fun shouldWait() = interacting || _ui.value.rendering || _ui.value.exporting ||
            host.exportRenderPixels > 0 || thermalHeadroom() > kHotHeadroom ||
            android.os.SystemClock.uptimeMillis() - host.lastInteraction < 300
        var output: Bitmap? = null
        try {
            return cardScheduler.load(::current, { cardCache.get(key) }, ::shouldWait) {
                withContext(EngineThread.dispatcher) {
                    if (!current() || session == 0L) return@withContext
                    val params = Edit.openingParams(key.edit, INPUT_SPACE, linear = true).toString()
                    val card = NativeEngine.openPreviewV1(session, params)
                    if (card == 0L) return@withContext
                    try {
                        if (!NativeEngine.setOutput(card, key.output, _ui.value.wysiwygGamut)) return@withContext
                        UserLibrary.get(app).applyLut(card, key.edit.look, null)
                        if (!NativeEngine.setLook(card, if (key.edit.look.neutral) null else key.edit.look.values())) return@withContext
                        output = NativeEngine.renderBitmap(card, "full")
                        output?.let { DisplayColor.tagOutput(it, key.output); it.prepareToDraw() }
                    } finally {
                        NativeEngine.release(card)
                    }
                }
                if (!current()) return@load null
                output?.also { cardCache.put(key, it) }.also { output = null }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return null
        } finally {
            // A cancelled dispatcher return must not lose its newly allocated Bitmap.
            output?.recycle()
        }
    }

    /** Sends whatever the user changed since the last call. Engine thread only. */
    /** The last edit the engine refused (engine thread). */
    @Volatile private var rejected: Edit? = null

    /**
     * 修改记录's 隐藏 (ui2_snapseed.md 4): an edit shown instead of [wanted] for a
     * moment, so one group can be looked at without it. Display only: it goes
     * through the same render and re-pack path, is never recorded for undo, never
     * saved (sidecars and editor state capture the accepted edit), and exports read the
     * current edit. Any real edit, a new open and an export start clear it.
     */
    @Volatile private var override: Edit? = null

    /** Shows [edit] instead of the current edit until cleared (null) or until anything real happens. */
    fun previewOverride(edit: Edit?) {
        val next = edit?.let { _ui.value.catalog.normalize(it) }?.takeIf { it != wanted }
        if (next == override) return
        if (advisorOwnsPreview) invalidateAdvisor()
        override = next
        previewPublication.request(next ?: wanted)
        cancelStalePreview()
        renders.trySend(Unit)
    }

    /** Commits an active preview override (e.g. when saving directly while previewing a strip in 暗房助手). */
    fun commitPreviewOverrideIfPresent(): Boolean {
        val pending = override ?: return false
        override = null
        update(pending)
        return true
    }

    /** Drops the override (a real edit, an open, an export): the screen goes back to the current edit. */
    private fun clearOverride(render: Boolean): Boolean {
        if (override == null) return false
        override = null
        previewPublication.request(wanted)
        if (render) renders.trySend(Unit)
        return true
    }

    private fun applyIntent(intent: PreviewIntent<Edit>): String? {
        val target = intent.edit
        applyLook(target.look)
        if (target == applied) { appliedIntent = intent; return null }
        val delta = target.delta(applied)
        if (delta.length() == 0) { applied = target; appliedIntent = intent; return null }
        if (NativeEngine.setParams(session, delta.toString()) == null) return NativeEngine.lastError()
        applied = target
        appliedIntent = intent
        return null
    }

    private fun applyWanted(intent: PreviewIntent<Edit>): String? {
        val error = applyIntent(intent) ?: return null
        val target = intent.edit
        if (!advisorOwnsPreview && previewPublication.intent() == intent) {
            if (target === override) {
                override = null
                previewPublication.request(wanted)
            } else rejected = target
        }
        return error
    }

    // True while a finger is on a slider. Set from the UI thread.
    @Volatile private var interacting = false
    private val settle = Channel<Unit>(Channel.CONFLATED)

    /**
     * A slider drag starts or ends. While it lasts only the small live tier
     * renders and the film cards wait; on release the sharp preview starts at
     * once instead of after a timeout.
     */
    fun setInteracting(on: Boolean) {
        host.lastInteraction = android.os.SystemClock.uptimeMillis()
        if (on == interacting) return
        interacting = on
        if (on) settle.tryReceive() else settle.trySend(Unit)
    }

    /** Engine thread. */
    private fun applyLook(look: Look) {
        if (look == appliedLook || session == 0L) return
        UserLibrary.get(app).applyLut(session, look, appliedLook)
        if (!NativeEngine.setLook(session, if (look.neutral) null else look.values()))
            throw EngineException(tr("应用调整失败：{0}", NativeEngine.lastError()))
        appliedLook = look
    }

    private suspend fun repackLoop() {
        for (request in repacks) {
            if (advisorOwnsPreview || _ui.value.imageTier.isEmpty() || _ui.value.busy != null) continue
            var identity: PreviewFrame<Edit>? = null
            val out = try {
                withContext(EngineThread.dispatcher) {
                    val intent = previewPublication.intent()
                    if (advisorOwnsPreview || session == 0L || _ui.value.busy != null) return@withContext null
                    val tier = previewPublication.cachedTier(session) ?: return@withContext null
                    val target = intent.edit
                    // A preceding film/geometry edit may still be waiting for a
                    // render. Its old cache cannot be repacked as the new input.
                    if (!target.sameRenderInputAs(applied)) return@withContext null
                    applyWanted(intent)?.let { throw EngineException(tr("参数无效：{0}", it)) }
                    identity = previewPublication.frame(session, appliedIntent, tier, sessionOutput)
                    val reuse = takeSpare(tier)
                    val bitmap = NativeEngine.repack(session, reuse)?.also { DisplayColor.tagOutput(it, sessionOutput) }
                    if (bitmap == null && reuse != null) returnSpare(tier, reuse)
                    bitmap?.prepareToDraw()
                    bitmap
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            // Nothing kept to re-pack (a fresh session): develop instead.
            if (out == null) { renders.trySend(Unit); continue }
            val frame = identity
            if (frame == null) { returnSpare("preview", out); continue }
            if (advisorOwnsPreview || _ui.value.busy != null || !previewPublication.publish(frame)) {
                returnSpare(frame.tier, out)
                continue
            }
            val tier = frame.tier
            retire(tier, out)
            _ui.update { it.copy(image = out, imageTier = tier, imageVersion = it.imageVersion + 1) }
        }
    }

    private suspend fun renderLoop() {
        for (request in renders) {
            if (!renderOnce("live")) continue
            // Dragging: wait for the next value, the release, or a finger held
            // still. Otherwise (a toggle, a film, a preset) the sharp preview
            // follows straight away, unless a newer edit is already queued.
            val newer = if (interacting) {
                withTimeoutOrNull(1200) {
                    kotlinx.coroutines.selects.select<Boolean> {
                        renders.onReceive { true }
                        settle.onReceive { false }
                    }
                }
            } else {
                renders.tryReceive().getOrNull()?.let { true }
            }
            if (newer == true) { renders.trySend(Unit); continue }
            // A large export rendering now: the 3400 px preview waits for it
            // (at most 20 s) rather than doubling the GPU's peak; the live tier above does not.
            host.yieldToExport()
            renderOnce("preview")
        }
    }

    // Preview bitmaps are reused: per tier, the frame on screen and one spare
    // the next render writes into. A 3400 px ARGB frame is 30-46 MB, and a new
    // one per render meant native-heap spikes and finalizer churn mid-drag.
    // The spare is never the bitmap on screen: a tier's previous frame becomes
    // the spare only once its successor has replaced it in the UI.
    private val pool = Any()
    private val spare = HashMap<String, Bitmap>()
    private val shownByTier = HashMap<String, Bitmap>()
    // The frame replaced most recently. It may still be in the display list
    // RenderThread is drawing, so it waits one more render before it can be
    // written into again (three buffers per tier: shown, cooling, spare).
    private val coolingByTier = HashMap<String, Bitmap>()

    private fun takeSpare(tier: String): Bitmap? = synchronized(pool) {
        val b = spare.remove(tier) ?: return@synchronized null
        if (b.isRecycled || b === _ui.value.image || b === shownByTier[tier] || b === coolingByTier[tier]) null else b
    }

    private fun returnSpare(tier: String, b: Bitmap) = synchronized(pool) {
        if (!b.isRecycled && b !== _ui.value.image && b !== shownByTier[tier] && b !== coolingByTier[tier]) {
            spare[tier] = b
        }
    }

    /** Engine thread. */
    private fun renderPooled(tier: String): Bitmap? {
        val reuse = takeSpare(tier)
        // The same render fills the spare, or a new bitmap when the tier changed
        // size (crop, rotation, film edge); either way the frame renders once.
        val out = NativeEngine.renderReuse(session, tier, reuse)?.also { DisplayColor.tagOutput(it, sessionOutput) }
        if (out == null && reuse != null) returnSpare(tier, reuse)
        // Upload to the GPU here, on the engine thread, instead of on the
        // RenderThread during the frame that first shows it (a 30-46 MB upload
        // there is a dropped frame exactly when the sharp preview lands).
        out?.prepareToDraw()
        return out
    }

    private fun retire(tier: String, shown: Bitmap) = synchronized(pool) {
        val previous = shownByTier.put(tier, shown)
        if (previous == null || previous === shown) return@synchronized
        val cooled = coolingByTier.put(tier, previous)
        if (cooled != null && cooled !== shown && cooled !== previous &&
            cooled !== _ui.value.image && !cooled.isRecycled) {
            spare[tier] = cooled
        }
    }

    private fun clearPool() = synchronized(pool) {
        spare.clear()
        shownByTier.clear()
        coolingByTier.clear()
    }

    // An exception escaping here would end renderLoop for good (and leave the
    // progress bar up), so everything but cancellation is turned into a message,
    // and the busy flag is cleared in finally.
    private suspend fun renderOnce(tier: String): Boolean {
        if (advisorOwnsPreview || _ui.value.busy != null) return false
        _ui.update { it.copy(rendering = true) }
        var failure: String? = null
        var reverted: Edit? = null
        var bitmap: Bitmap? = null
        var identity: PreviewFrame<Edit>? = null
        try {
            val started = android.os.SystemClock.elapsedRealtime()
            bitmap = withContext(EngineThread.dispatcher) {
                val intent = previewPublication.intent()
                if (advisorOwnsPreview || session == 0L || _ui.value.busy != null) return@withContext null
                identity = previewPublication.frame(session, intent, tier, sessionOutput)
                applyWanted(intent)?.let { error ->
                    failure = tr("参数无效：{0}", error)
                    if (wanted == rejected) reverted = applied
                    return@withContext null
                }
                identity = previewPublication.frame(session, appliedIntent, tier, sessionOutput)
                inFlightTier = tier
                try {
                    renderPooled(tier)?.also { previewPublication.keep(identity!!) } ?: run {
                        // Cancelled for a newer edit: not a failure, and the loop
                        // already has the newer request queued.
                        if (NativeEngine.lastWasDeviceLost()) {
                            failure = tr("GPU 重置了，正在恢复…")
                            val lost = engine
                            viewModelScope.launch { runCatching { host.recover(lost) } }
                        } else if (!NativeEngine.lastWasCancelled()) failure = tr("渲染失败：{0}", NativeEngine.lastError())
                        null
                    }
                } finally {
                    inFlightTier = null
                }
            }
            val ms = android.os.SystemClock.elapsedRealtime() - started
            bitmap?.let { log("render $tier ${it.width}x${it.height} ${ms} ms") }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            failure = tr("内存不足，渲染失败；请在“设置”里调小工作尺寸")
        } catch (e: Throwable) {
            failure = tr("渲染失败：{0}", e.message ?: e)
        } finally {
            failure?.let { log("render $tier failed: $it") }
            val frame = identity
            val current = !advisorOwnsPreview && frame != null && previewPublication.current(frame)
            val shown = bitmap?.takeIf {
                !advisorOwnsPreview && frame != null && _ui.value.busy == null &&
                    previewPublication.publish(frame, allowStaleLive = true)
            }
            // Outside update: its lambda may run more than once.
            if (shown != null) retire(tier, shown)
            else if (bitmap != null) returnSpare(tier, bitmap)
            if (!advisorOwnsPreview) {
                val restored = reverted?.takeIf { current && _ui.value.busy == null }
                if (restored != null) {
                    formalRevision++
                    invalidateAdvisor()
                    wanted = restored
                    previewPublication.request(restored)
                }
                _ui.update {
                    var next = it.copy(rendering = false)
                    if (shown != null) next = next.copy(image = shown, imageTier = tier, imageVersion = it.imageVersion + 1)
                    if (restored != null) next = next.copy(edit = restored)
                    if (current && it.busy == null) failure?.let { f -> next = next.copy(message = f) }
                    next
                }
                if (restored != null) {
                    frameEdits.changed(restored)
                    saveEditorState()
                }
            }
        }
        return bitmap != null
    }

    // --- export --------------------------------------------------------------

    /** Every export, past and present, newest last. */
    val jobs: StateFlow<List<ProcessingJob>> get() = host.queue.jobs

    fun showQueue(on: Boolean) = _ui.update { it.copy(showQueue = on) }
    /** A photo opened from another app (share / open with); AppScreens brings the editor forward. */
    val externalOpens = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    fun cancelJob(id: Long) = host.queue.cancel(id)
    fun retryJob(id: Long) = host.queue.retry(id)
    fun clearFinishedJobs() = host.queue.clearFinished()

    /**
     * Queues an export of the open photo with its whole edit. The job opens its
     * own session from the source, so the editor is free at once: keep editing,
     * open the next photo, or leave the app. Progress and the remaining time are
     * in 正在处理 and in the notification (on HyperOS, the island).
     */
    fun export(format: ExportFormat, size: ExportSize = ExportSize.FULL, tiffColorSpace: TiffColorSpace = TiffColorSpace.SRGB) =
        preparePhotoExport { enqueueExport(format, size, tiffColorSpace) }

    private fun preparePhotoExport(enqueue: () -> Unit) {
        if (!advisorController.isInitialized()) { enqueue(); return }
        val photo = ui.value.previewSource
        val revision = formalRevision
        assistantSession.prepareExport {
            if (ui.value.busy == null && ui.value.previewSource == photo && formalRevision == revision) enqueue()
        }
    }

    private fun enqueueExport(format: ExportFormat, size: ExportSize, tiffColorSpace: TiffColorSpace) {
        clearOverride(render = true)
        val state = _ui.value
        val src = state.source ?: return
        val uri = lastUri ?: return
        val px = src.width.toLong() * src.height
        val outPixels = if (size == ExportSize.SHARE) {
            val long = max(src.width, src.height).toDouble()
            if (long <= SHARE_EDGE) px else (px * (SHARE_EDGE / long) * (SHARE_EDGE / long)).toLong()
        } else px
        // The queue reopens the original; a prior film-edge edit may have
        // left the editor's current source smaller than this job will open.
        val workingPixels = if (src.sourceWidth > 0 && src.sourceHeight > 0) {
            val scale = SourceLoader.fitScale(src.sourceWidth, src.sourceHeight, state.workingEdge, state.maxPixels)
            (src.sourceWidth * scale * src.sourceHeight * scale).toLong()
        } else 0
        AestheticTwin.of(app).observe(state.edit, state.catalog)
        val isSlide = state.catalog.film(state.edit.film)?.positive == true
        val wantUltraHdr = UltraHdrWriter.shouldAttach(state.ultraHdrMode, isSlideFilm = isSlide, noFilm = state.edit.noFilm)
        val job = ProcessingJob(
            id = host.queue.nextId(), uri = uri.toString(), name = src.name, raw = src.kind == "raw",
            editJson = state.edit.toJson().toString(), wbK = src.wbK, wbTint = src.wbTint,
            lookJson = if (state.edit.look.neutral) "" else state.edit.look.toJson().toString(),
            format = format, size = size, tiffColorSpace = tiffColorSpace,
            workingEdge = state.workingEdge, maxPixels = state.maxPixels,
            outPixels = outPixels, workingPixels = workingPixels,
            frameJson = if (state.edit.frame.isNone) "" else state.edit.frame.toJson().toString(),
            filmLabel = if (state.edit.noFilm) "" else state.catalog.film(state.edit.film)?.label ?: "",
            wideGamut = state.wideGamut,
            highlightStops = state.highlightStops,
            ultraHdr = wantUltraHdr,
        )
        host.queue.enqueue(job)
        log("queued ${job.label} ${src.width}x${src.height}")
        _ui.update { it.copy(message = tr("已加入“正在处理”，可以继续编辑或切到后台")) }
    }

    /**
     * 极致渲染: a JPEG at the source's own resolution (working edge 0; only the
     * device's pixel cap applies), the whole-frame full tier, in the background
     * queue. The queue steps it down on a lost GPU or a blank frame.
     */
    fun exportExtreme() = preparePhotoExport(::enqueueExtremeExport)

    private fun enqueueExtremeExport() {
        clearOverride(render = true)
        val state = _ui.value
        val src = state.source ?: return
        val uri = lastUri ?: return
        val sw = src.sourceWidth.takeIf { it > 0 } ?: src.width
        val sh = src.sourceHeight.takeIf { it > 0 } ?: src.height
        val px = sw.toLong() * sh
        val canTile = !state.edit.filmEdge && !state.edit.dateImprint && state.edit.frame.isNone
        val effectiveCap = if (canTile) {
            maxOf(state.maxPixels, DeviceProfile.maxTiledExportPixels(DeviceProfile.availableMemory(app)))
        } else state.maxPixels
        AestheticTwin.of(app).observe(state.edit, state.catalog)
        val isSlide = state.catalog.film(state.edit.film)?.positive == true
        val wantUltraHdr = UltraHdrWriter.shouldAttach(state.ultraHdrMode, isSlideFilm = isSlide, noFilm = state.edit.noFilm)
        val job = ProcessingJob(
            id = host.queue.nextId(), uri = uri.toString(), name = src.name, raw = src.kind == "raw",
            editJson = state.edit.toJson().toString(), wbK = src.wbK, wbTint = src.wbTint,
            lookJson = if (state.edit.look.neutral) "" else state.edit.look.toJson().toString(),
            format = ExportFormat.JPEG, size = ExportSize.FULL, workingEdge = 0, maxPixels = effectiveCap,
            outPixels = if (effectiveCap > 0) minOf(px, effectiveCap) else px,
            workingPixels = if (src.sourceWidth > 0 && src.sourceHeight > 0) px else 0,
            frameJson = if (state.edit.frame.isNone) "" else state.edit.frame.toJson().toString(),
            filmLabel = if (state.edit.noFilm) "" else state.catalog.film(state.edit.film)?.label ?: "",
            wideGamut = state.wideGamut,
            highlightStops = state.highlightStops,
            extreme = true,
            ultraHdr = wantUltraHdr,
        )
        host.queue.enqueue(job)
        log("queued ${job.label} ${sw}x$sh")
        _ui.update { it.copy(message = tr("已加入“正在处理”：优先原始尺寸，受设备与内存上限限制；可继续编辑或切到后台")) }
    }

    // --- settings ------------------------------------------------------------

    /** Everything a bug report needs, as plain text. No file names or locations. */
    fun diagnostics(): String {
        val ui = _ui.value
        val am = app.getSystemService(android.app.ActivityManager::class.java)
        val mem = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val rt = Runtime.getRuntime()
        val src = ui.source
        return buildString {
            appendLine("Spektralab-X ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE}) · " +
                "Android ${android.os.Build.VERSION.RELEASE} / API ${android.os.Build.VERSION.SDK_INT}")
            appendLine("SoC: ${if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else "?"}")
            appendLine("Thermal headroom (10s forecast): ${"%.2f".format(Locale.ROOT, thermalHeadroom())} (1.0 = severe threshold; NaN = unavailable)")
            appendLine("RAM: total ${mem.totalMem shr 20} MB, available ${mem.availMem shr 20} MB, low=${mem.lowMemory}")
            appendLine("Java heap: max ${rt.maxMemory() shr 20} MB, used ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
            appendLine("Native heap: ${android.os.Debug.getNativeHeapAllocatedSize() shr 20} MB")
            appendLine("Working edge: ${ui.workingEdge} · pixel cap: ${ui.maxPixels}")
            appendLine("GPU: ${deviceJson.ifEmpty { "-" }}")
            appendLine("Engine: ${ui.engineSummary.ifEmpty { "-" }}")
            if (src != null) appendLine("Image: ${src.kind} ${src.sourceWidth}x${src.sourceHeight} -> ${src.width}x${src.height}" +
                (if (src.camera.isNotBlank()) " · ${src.camera}" else ""))
            if (src != null && src.inputPrecision.isNotBlank()) appendLine("Input precision: ${src.inputPrecision}" +
                (if (src.inputPrecisionNote.isNotBlank()) " · ${src.inputPrecisionNote}" else ""))
            benchmarkResult?.let { append(BenchmarkPolicy.diagnostics(it)) }
            appendLine("Edit: ${ui.edit.toJson()}")
            appendLine("Events:")
            host.events.snapshot().forEach { appendLine("  $it") }
        }
    }

    fun setWideGamut(on: Boolean) {
        prefs.edit().putBoolean("wide_gamut", on).apply()
        _ui.update { it.copy(wideGamut = on) }
    }

    fun setUltraHdrMode(mode: UltraHdrMode) {
        prefs.edit().putString(UltraHdrWriter.PREF_KEY, mode.wire).apply()
        _ui.update { it.copy(ultraHdrMode = mode) }
    }

    fun setWysiwygGamut(on: Boolean) {
        if (on == _ui.value.wysiwygGamut) return
        prefs.edit().putBoolean("wysiwyg_gamut", on).apply()
        _ui.update { it.copy(wysiwygGamut = on) }
        cardCache.evictAll()
        invalidateDetail()
        viewModelScope.launch {
            withContext(EngineThread.dispatcher) {
                if (session != 0L) NativeEngine.setOutput(session, sessionOutput, on)
            }
            if (_ui.value.image != null) repacks.trySend(Unit) else renders.trySend(Unit)
        }
    }

    fun setAutoIdt(on: Boolean) {
        if (on == _ui.value.autoIdt || _ui.value.exporting) return
        prefs.edit().putBoolean("auto_idt", on).apply()
        _ui.update { it.copy(autoIdt = on) }
        val uri = lastUri ?: return
        val src = _ui.value.source ?: return
        if (src.kind == "raw" || _ui.value.highlightStops > 0f) return
        launchOpen(uri, wb = src.wbK to src.wbTint)
    }

    /** A phone photo is re-opened with the new recovery; the edit is kept. */
    fun setHighlightStops(stops: Float) {
        if (stops == _ui.value.highlightStops || _ui.value.exporting) return
        prefs.edit().putFloat("highlight_stops_v2", stops).apply()
        _ui.update { it.copy(highlightStops = stops) }
        val uri = lastUri ?: return
        val src = _ui.value.source ?: return
        if (src.kind == "raw") return
        launchOpen(uri, wb = src.wbK to src.wbTint)
    }

    // --- surviving process death (Spektrafilm-android #219) ----------------------

    // The open photo and its whole edit, as a sidecar plus its URI. Rewritten
    // shortly after every edit; read once when a new process starts with
    // nothing to open, so a photo the system killed us under comes back as it was.

    // Main only, in the same transaction as accepted source/edit/WB publication.
    private fun saveEditorState() { editorStateSnapshot()?.let(editorState::changed) }

    private fun editorStateSnapshot(): EditorStateSave? {
        val state = _ui.value
        if (state.busy != null) return null
        val uri = lastUri ?: return null
        val src = state.source ?: return null
        return EditorStateSave(uri.toString(), frameEdits.frameId, src.name,
            src.kind == "raw", state.edit, src.wbK, src.wbTint)
    }

    /**
     * Reopens the photo the last process had open, edit and RAW white balance
     * kept. The file is removed first and written again once the open lands, so
     * a photo that fails (or crashes) to open is not retried at every launch.
     */
    private suspend fun restoreLast() {
        val state = withContext(Dispatchers.IO) {
            runCatching { JSONObject(stateFile.readText()) }.getOrNull().also { stateFile.delete() }
        } ?: return
        val uri = state.optString("uri").takeIf { it.isNotEmpty() }?.let(Uri::parse) ?: return
        val car = Sidecar.fromJson(state) ?: return
        val readable = withContext(Dispatchers.IO) {
            runCatching { app.contentResolver.openFileDescriptor(uri, "r")?.close() != null }.getOrDefault(false)
        }
        if (!readable) { log("last photo no longer readable; not restored"); return }
        val frameId = withContext(Dispatchers.IO) {
            val store = FrameStore.of(app)
            store.load()
            state.optString("frameId").takeIf { store.byId(it)?.uri == uri.toString() }
        }
        log("restoring the last photo")
        openSaved(uri, car.edit, car.wbK, car.wbTint, frameId)
        _ui.update { it.copy(message = tr("已回到上次的照片和编辑")) }
    }

    /**
     * IO. Keeps a read grant on a photo the user picked, so a new process can
     * open it again; the previous photo's grant is let go unless the light table
     * or the export queue still reads it.
     */
    private fun holdGrant(uri: Uri) {
        if (uri.scheme != "content") return
        synchronized(SourceGrantLock.monitor) {
            val resolver = app.contentResolver
            val took = runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
            val previous = prefs.getString("editor_grant", null)
            if (previous != null && previous != uri.toString()) {
                val queued = app.getSharedPreferences("processing", 0).getStringSet("grants", emptySet()).orEmpty()
                if (previous !in queued && !FrameStore.of(app).holds(previous))
                    runCatching { resolver.releasePersistableUriPermission(Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            prefs.edit().putString("editor_grant", if (took) uri.toString() else null).apply()
        }
    }

    /** A photo has been opened in this process, so [wanted] already holds the last pair. */
    private var lastOpenedAny = false

    /**
     * The film and paper a new photo starts on (upstream PR #53); empty film =
     * the last photo's, which is what the editor has always carried over.
     */
    fun setNewPhotoStocks(film: String, paper: String) {
        val mode = if (film.isEmpty()) NEW_REMEMBER else NEW_FIXED
        prefs.edit().putString("default_film", film).putString("default_paper", paper)
            .putString("new_photo_mode", mode).apply()
        _ui.update { it.copy(defaultFilm = film, defaultPaper = paper, newPhotoMode = mode) }
    }

    /** 新照片的胶片和相纸 → 无: every new photo opens as it is, nothing applied. */
    fun setNewPhotoNone() {
        prefs.edit().putString("new_photo_mode", NEW_NONE).apply()
        _ui.update { it.copy(newPhotoMode = NEW_NONE) }
    }

    /**
     * [e] on the chosen pair. A film no longer in the catalog leaves [e] as it
     * is; a paper that cannot print the film (colour vs B&W) gives way to the
     * film's own target print, as picking the film by hand does.
     */
    private fun withNewPhotoStocks(e: Edit): Edit {
        val catalog = _ui.value.catalog
        val mode = _ui.value.newPhotoMode
        // 无: the photo as it is. Only display preferences and this photo's own
        // shooting data come along, nothing of the last photo's look.
        if (mode == NEW_NONE) return catalog.normalize(Edit.NONE.copy(
            dateOrder = e.dateOrder, dateWithData = e.dateWithData, edgeRealName = e.edgeRealName,
            dateText = e.dateText, dateDataText = e.dateDataText, edgeFNumber = e.edgeFNumber,
        ))
        // Remembering: in this process the last photo's pair is already carried; the
        // first photo after a restart takes the pair recorded by applyEdit.
        val remember = mode == NEW_REMEMBER
        if (remember && lastOpenedAny) return e
        if (!remember) return withFixedStocks(e, catalog, _ui.value.defaultFilm, _ui.value.defaultPaper) ?: e
        val wantFilm = prefs.getString("last_film", "").orEmpty()
        val wantPaper = prefs.getString("last_paper", "").orEmpty()
        return withRememberedStocks(e, catalog, wantFilm, wantPaper,
            prefs.getBoolean("last_no_film", false), prefs.getBoolean("last_di", false),
            if (prefs.contains("last_scan_film")) prefs.getBoolean("last_scan_film", false) else null) ?: e
    }

    fun setWorkingEdge(edge: Int) {
        if (edge == _ui.value.workingEdge || _ui.value.exporting) return
        prefs.edit().putInt("working_edge", edge).apply()
        _ui.update { it.copy(workingEdge = edge) }
        // Same photo at a new size: crop, white balance and history stay.
        val uri = lastUri ?: return
        val src = _ui.value.source ?: return
        launchOpen(uri, wb = src.wbK to src.wbTint)
    }

    /** 启动性能测试（在设置页面调用）*/
    fun startBenchmark() {
        val previous = benchmarkJob
        benchmarkJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            _ui.update { it.copy(busy = tr("正在准备性能测试…")) }
            try {
                val ui = _ui.value
                val ready = host.start(wanted.film, wanted.paper)
                val backend = RealBenchmarkBackend(ready.engine, ready.catalog, ready.dir)
                val runner = BenchmarkRunner(
                    backend = backend,
                    clockMs = { android.os.SystemClock.elapsedRealtime() },
                    headroom = { host.thermal.headroom() },
                    resetPeak = { ProcMemory.resetPeak() },
                    rssKb = { ProcMemory.statusKb("VmRSS") },
                    peakKb = { ProcMemory.statusKb("VmHWM") },
                    maxPixels = ui.maxPixels,
                    // memoryClass is a Java-heap MB limit, not native/GPU RSS.
                    // No measured per-process native budget is available here.
                    peakBudgetMb = 0L,
                    pssKb = { android.os.Debug.getPss() },
                )
                val outcome = host.transientSessions.withLease(
                    onWaiting = { _ui.update { it.copy(busy = tr("等待当前处理")) } },
                ) { runner.run { phase, _ -> _ui.update { it.copy(busy = phase) } } }
                when (outcome) {
                    is BenchmarkOutcome.Done -> {
                        benchmarkResult = outcome.result
                        log("benchmark completed: ${outcome.result.firstPreviewMs}ms preview, ${outcome.result.exportMs}ms export")
                        _ui.update { it.copy(busy = null, message = tr("性能测试完成。结果已显示在设置页。")) }
                    }
                    is BenchmarkOutcome.TooHot -> {
                        val msg = tr("机身温度偏高（热余量 {0}），测试已停止在「{1}」。降温后重试。", "%.2f".format(Locale.ROOT, outcome.headroom), outcome.phase)
                        log("benchmark aborted: too hot at ${outcome.phase}")
                        _ui.update { it.copy(busy = null, message = msg) }
                    }
                    is BenchmarkOutcome.Failed -> {
                        val msg = "[${outcome.code}] ${outcome.message}"
                        log("benchmark failed: $msg")
                        _ui.update { it.copy(busy = null, error = msg) }
                    }
                }
            } catch (e: CancellationException) {
                _ui.update { it.copy(busy = null) }
            } catch (e: Throwable) {
                val code = ErrorCodes.extract(e.message) ?: ErrorCodes.ENGINE_EXCEPTION
                val msg = ErrorCodes.format(code, tr("性能测试失败：{0}", e.message))
                log("benchmark exception: $msg")
                _ui.update { it.copy(busy = null, error = msg) }
            }
        }
    }

    /**
     * The system is short of memory (onTrimMemory): give back the GPU buffer
     * pool's idle planes and the detail view. The session and its cached
     * negative stay, so the photo does not have to be re-opened.
     */
    fun trimMemory(level: Int) {
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
            level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        invalidateDetail()
        synchronized(pool) { spare.clear() }
        val e = engine
        if (e == 0L) return
        viewModelScope.launch {
            val freed = withContext(EngineThread.dispatcher) { NativeEngine.trimMemory(e) }
            log("trim memory level $level: ${freed shr 20} MB freed")
        }
    }

    // --- imported styles and films (StyleImport.kt) ------------------------------

    /** After a film import: the engine directory's profiles read again, so the new stock is listed. */
    fun reloadCatalog() {
        viewModelScope.launch {
            val dir = UserLibrary.get(app).engineDir
            val catalog = withContext(Dispatchers.IO) { runCatching { Catalog.load(dir) }.getOrNull() } ?: return@launch
            _ui.update { it.copy(catalog = catalog) }
        }
    }

    /**
     * A just-imported film or paper opened once in the engine (warmUp builds its
     * tables): null when it works, the engine's error otherwise, so the import
     * can be deleted again.
     */
    suspend fun trialStock(film: String, paper: String): String? = withContext(EngineThread.dispatcher) {
        if (engine == 0L) return@withContext tr("引擎还没准备好")
        if (NativeEngine.warmUp(engine, film, paper)) null else NativeEngine.lastError().ifEmpty { tr("未知错误") }
    }

    /** The open edit as a .spklook in the cache, for the share sheet; null when there is no photo. */
    suspend fun exportLook(name: String, scope: StyleScope = StyleScope.COMBINATION): File? {
        val state = _ui.value
        if (!state.hasImage) return null
        return try {
            val thumbnail = withContext(EngineThread.dispatcher) {
                val shown = previewPublication.shownFrame()
                if (shown?.intent?.edit == state.edit && previewPublication.current(shown) &&
                    ui.value.previewSource == state.previewSource && ui.value.image === state.image)
                    StyleImports.thumbnail(state.image) else null
            }
            withContext(Dispatchers.IO) { UserLibrary.get(app).exportLook(state.edit, name, thumbnail, scope) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            showMessage(tr("分享风格失败：{0}", e.message.orEmpty()))
            null
        }
    }

    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun showMessage(text: String) = _ui.update { it.copy(message = text) }
    fun dismissError() = _ui.update { it.copy(error = null) }

    override fun onCleared() {
        invalidateAdvisor()
        flushPendingEdits()
        // The engine stays warm in EngineHost for the next editor. The session
        // is released after a pending open has either committed or cleaned up.
        // A commit's NonCancellable section may still install its new session.
        cardCache.evictAll()
        val opening = openJob
        opening?.cancel()
        host.scope.launch {
            opening?.join()
            try { frameEdits.close() }
            catch (e: Exception) { log("sidecar close failed: ${e.message}") }
            try { editorState.close() }
            catch (e: Exception) { log("editor state close failed: ${e.message}") }
            finally { withContext(EngineThread.dispatcher) { releaseSession() } }
        }
    }

    companion object {
        /** Edits closer together than this are one undo step (a slider drag). */
        private const val kSettleMs = 700L
        private const val kMaxUndo = 50
        private const val kHotHeadroom = 0.85f
        private const val kMaxDetailPixels = 16_000_000L
        /** The engine's preview tier, which the share size exports. */
        private const val SHARE_EDGE = 3400.0

        /**
         * [edit] with film [id] and 胶片「无」off; the paper changes only when it
         * cannot print it (colour vs B&W). A negative's 相纸「无」(the Digital
         * Intermediate) carries to the next negative; a slide is scanned directly.
         */
        fun withFilm(edit: Edit, catalog: Catalog, id: String): Edit? {
            val film = catalog.film(id) ?: return null
            var paper = edit.paper
            val paperBw = catalog.paper(paper)?.bw ?: false
            if (film.targetPrint != null && paperBw != film.bw) paper = film.targetPrint
            // From a slide's direct scan (相纸「无」) to a negative: its 无 is the DI.
            val di = !film.positive && !film.bw && (edit.digitalIntermediate || edit.scanFilm)
            return catalog.normalize(edit.copy(film = id, scanFilm = film.positive, paper = paper,
                noFilm = false, digitalIntermediate = di))
        }

        /** A fixed film/paper pair prints on that paper, just like picking it by hand. */
        internal fun withFixedStocks(edit: Edit, catalog: Catalog, filmId: String, paperId: String): Edit? {
            val film = catalog.film(filmId) ?: return null
            val next = withFilm(edit, catalog, filmId) ?: return null
            val paper = catalog.paper(paperId)
                ?.takeIf { it.bw == film.bw }
                ?: catalog.paper(next.paper)?.takeIf { it.bw == film.bw }
                ?: return next
            return catalog.normalize(next.copy(paper = paper.id, scanFilm = false, digitalIntermediate = false))
        }

        /** Restart restores the selected print/scan intent, not only the stock names. */
        internal fun withRememberedStocks(edit: Edit, catalog: Catalog, filmId: String, paperId: String,
                                          noFilm: Boolean, di: Boolean, scan: Boolean?): Edit? {
            val film = catalog.film(filmId) ?: return null
            val next = withFilm(edit, catalog, filmId) ?: return null
            val paper = catalog.paper(paperId)
            val paired = if (paper != null && paper.bw == film.bw) next.copy(paper = paper.id) else next
            return catalog.normalize(paired.copy(noFilm = noFilm, digitalIntermediate = di,
                scanFilm = scan ?: paired.scanFilm))
        }

        const val NEW_NONE = "none"
        const val NEW_REMEMBER = "remember"
        const val NEW_FIXED = "fixed"

        /**
         * The stored 新照片 mode. Before 无 a fixed pair was a non-empty
         * default_film and "remember" the empty one, which cannot be told from
         * never having chosen: both read as 无, the new default.
         */
        fun newPhotoMode(prefs: android.content.SharedPreferences): String =
            prefs.getString("new_photo_mode", null)
                ?: if (prefs.getString("default_film", "").orEmpty().isNotEmpty()) NEW_FIXED else NEW_NONE

    }
}

internal object NewPhotoDefaults {
    fun startingEdit(
        catalog: Catalog,
        prefs: android.content.SharedPreferences,
        exif: ExifCopy = ExifCopy.NONE,
        base: Edit = Edit.NONE,
    ): Edit {
        val seeded = Edit.withShooting(
            Edit.NONE.copy(
                dateOrder = base.dateOrder,
                dateWithData = base.dateWithData,
                edgeRealName = base.edgeRealName,
            ),
            exif,
        ).let { if (it.dateText.isEmpty()) it.copy(dateImprint = false) else it }
        return when (EditorViewModel.newPhotoMode(prefs)) {
            EditorViewModel.NEW_FIXED -> {
                val film = prefs.getString("default_film", "").orEmpty()
                val paper = prefs.getString("default_paper", "").orEmpty()
                EditorViewModel.withFixedStocks(seeded, catalog, film, paper) ?: catalog.normalize(seeded)
            }
            EditorViewModel.NEW_REMEMBER -> {
                val film = prefs.getString("last_film", "").orEmpty()
                val paper = prefs.getString("last_paper", "").orEmpty()
                EditorViewModel.withRememberedStocks(
                    seeded, catalog, film, paper,
                    prefs.getBoolean("last_no_film", false),
                    prefs.getBoolean("last_di", false),
                    if (prefs.contains("last_scan_film")) prefs.getBoolean("last_scan_film", false) else null,
                ) ?: catalog.normalize(seeded)
            }
            else -> catalog.normalize(seeded)
        }
    }
}
