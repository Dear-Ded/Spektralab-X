package com.dearded.spektralab

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dearded.spektralab.advisor.director.RollCurationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class FrameFilter(private val message: String) {
    ALL("全部"), PICKS("选中"), REJECTS("淘汰"), EDITED("已编辑");

    val label get() = tr(message)

    fun keeps(f: Frame) = when (this) {
        ALL -> true
        PICKS -> f.pick > 0
        REJECTS -> f.pick < 0
        EDITED -> f.edited
    }
}

data class TableState(
    val filter: FrameFilter = FrameFilter.ALL,
    val columns: Int = 3,
    val selection: Set<String> = emptySet(),
    /** Photos still being read in by an import (0 = none running). */
    val importing: Int = 0,
    /** After a pick or a reject in the loupe, move on to the next frame. */
    val autoAdvance: Boolean = true,
    /** Grid thumbnails through each frame's own edit (developed when idle) rather than the photo as shot. */
    val filmThumbs: Boolean = false,
    /** What 复制调整 last took, for 粘贴 (null = nothing copied yet). */
    val copied: CopiedLook? = null,
    /** The groups 粘贴 carries, as last chosen. */
    val pasteGroups: Set<LookGroup> = LookGroup.entries.toSet() - LookGroup.BORDER,
    val curating: Boolean = false,
    val canUndoCurate: Boolean = false,
    val watchFolder: String? = null,
    val message: String? = null,
)

/** The loupe's run of frames (by id, so a re-filtered grid does not move it) and where it opened. */
data class Loupe(val ids: List<String>, val start: Int)

/** Where the table is: the roll list, one roll, and a frame being compared through styles (all optional). */
data class TableNav(val rolls: Boolean = false, val roll: String? = null, val compare: String? = null)

/**
 * The light table's state. Process-lifetime data (frames, sidecars) lives in
 * [FrameStore]; this holds the screen's choices and runs the work that must
 * not happen on the main thread.
 */
class LightTableViewModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("light_table", 0)
    private val host = (app as SpektraLabApp).host
    val store = FrameStore.of(app)
    val frames: StateFlow<List<Frame>> = store.frames

    private val _state = MutableStateFlow(TableState(
        columns = prefs.getInt("columns", 3).takeIf { it in COLUMNS } ?: 3,
        filter = runCatching { FrameFilter.valueOf(prefs.getString("filter", "ALL")!!) }.getOrDefault(FrameFilter.ALL),
        autoAdvance = prefs.getBoolean("auto_advance", true),
        filmThumbs = prefs.getBoolean("film_thumbs", false),
        pasteGroups = prefs.getStringSet("paste_groups", null)
            ?.mapNotNull { n -> LookGroup.entries.firstOrNull { it.name == n } }?.toSet()
            ?: (LookGroup.entries.toSet() - LookGroup.BORDER),
    ))
    val state: StateFlow<TableState> = _state

    private var editRequest: kotlinx.coroutines.Job? = null

    private val _loupe = MutableStateFlow<Loupe?>(null)
    val loupe: StateFlow<Loupe?> = _loupe

    private val _nav = MutableStateFlow(TableNav())
    val nav: StateFlow<TableNav> = _nav

    fun showRolls(on: Boolean) = _nav.update { it.copy(rolls = on, roll = if (on) it.roll else null) }
    fun openRoll(id: String?) = _nav.update { it.copy(rolls = true, roll = id) }
    fun compare(frame: Frame?) = _nav.update { it.copy(compare = frame?.id) }

    /** 手动装卷: the user's own rolls, which win over the automatic ones. */
    val manualRolls = ManualRolls.of(app)
    private val watchManager = WatchFolderManager(app, prefs)

    init {
        _state.update { it.copy(watchFolder = watchManager.boundFolderName()) }
        viewModelScope.launch(Dispatchers.IO) {
            store.load()
            manualRolls.load()
            if (watchManager.boundUri() != null) {
                runCatching { watchManager.scanAndImport(store) }.getOrNull()?.let { res ->
                    if (res.added > 0) {
                        show(tr("已从监听目录「{0}」自动入卷 {1} 张新照片", res.folderName, res.added))
                    }
                }
            }
        }
    }

    // --- manual rolls -------------------------------------------------------------

    /** 装成一卷: [frames] (in grid order) into a new roll called [name]; past 36 the rest start 卷 2. */
    fun packRoll(frames: List<Frame>, name: String) {
        if (frames.isEmpty()) return
        val label = name.trim().take(40).ifEmpty { tr("我的卷") }
        viewModelScope.launch {
            saveOrReport {
                val made = withContext(Dispatchers.IO) { manualRolls.pack(frames.map { it.id }, label) }
                _state.update { it.copy(selection = emptySet()) }
                show(if (made > 1) tr("已装成 {0} 卷「{1}」（每卷最多 {2} 张）", made, label, Roll.LENGTH) else tr("已装成一卷「{0}」", label))
            }
        }
    }

    /** 移到别的卷: [frames] onto the end of manual roll [to], as far as its 36 frames allow. */
    fun moveToRoll(frames: List<Frame>, to: String, toName: String) {
        if (frames.isEmpty()) return
        viewModelScope.launch {
            saveOrReport {
                val moved = withContext(Dispatchers.IO) { manualRolls.move(frames.map { it.id }, to) }
                _state.update { it.copy(selection = emptySet()) }
                val left = frames.size - moved
                show(when {
                    moved == 0 -> tr("「{0}」已满 {1} 张，没有移动", toName, Roll.LENGTH)
                    left > 0 -> tr("已移 {0} 张到「{1}」，{2} 张放不下，留在原卷", moved, toName, left)
                    else -> tr("已移 {0} 张到「{1}」", moved, toName)
                })
            }
        }
    }

    /** 移出手动卷: [frames] go back to their automatic film-and-day rolls. */
    fun releaseFromRolls(frames: List<Frame>) {
        if (frames.isEmpty()) return
        viewModelScope.launch {
            saveOrReport {
                val n = withContext(Dispatchers.IO) { manualRolls.release(frames.map { it.id }) }
                _state.update { it.copy(selection = emptySet()) }
                show(if (n == 0) tr("这些照片不在手动卷里") else tr("已把 {0} 张放回自动分卷", n))
            }
        }
    }

    /** 拆卷: manual roll [id] is gone; its frames return to the automatic rolls. */
    fun dissolveRoll(id: String) {
        viewModelScope.launch {
            saveOrReport {
                withContext(Dispatchers.IO) { manualRolls.dissolve(id) }
                _nav.update { if (it.roll == "m|$id") it.copy(roll = null) else it }
                show(tr("已拆卷，照片回到自动分卷"))
            }
        }
    }

    fun renameRoll(id: String, name: String) {
        viewModelScope.launch {
            saveOrReport { withContext(Dispatchers.IO) { manualRolls.rename(id, name) } }
        }
    }

    fun openLoupe(frames: List<Frame>, index: Int) {
        if (index !in frames.indices) return
        _loupe.value = Loupe(frames.map { it.id }, index)
    }

    /** The loupe moved to [index]; reopening it after the editor comes back there. */
    fun loupeAt(index: Int) = _loupe.update { it?.copy(start = index) }

    fun closeLoupe() { _loupe.value = null }

    fun visible(all: List<Frame>, filter: FrameFilter) = if (filter == FrameFilter.ALL) all else all.filter(filter::keeps)

    // --- import ---------------------------------------------------------------

    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _state.update { it.copy(importing = uris.size) }
        viewModelScope.launch {
            try {
                saveOrReport {
                    val added = withContext(Dispatchers.IO) {
                        store.import(uris) { done -> _state.update { it.copy(importing = uris.size - done) } }
                    }
                    val again = uris.size - added
                    val importedUris = uris.mapTo(HashSet()) { it.toString() }
                    val unpersisted = store.frames.value.count { it.uri in importedUris && !it.persisted }
                    val base = when {
                        added == 0 -> tr("这些照片已经在观片台上")
                        again > 0 -> tr("已加入 {0} 张，{1} 张原本就在", added, again)
                        else -> tr("已加入 {0} 张", added)
                    }
                    val grantNote = if (unpersisted > 0) {
                        tr("（{0} 张未取得长期访问权限，重启后若失效可从文件或文件夹重新导入）", unpersisted)
                    } else ""
                    show(base + grantNote)
                }
            } finally {
                _state.update { it.copy(importing = 0) }
            }
        }
    }

    // --- view -------------------------------------------------------------------

    fun setColumns(n: Int) {
        if (n !in COLUMNS || n == _state.value.columns) return
        prefs.edit().putInt("columns", n).apply()
        _state.update { it.copy(columns = n) }
    }

    fun setFilter(f: FrameFilter) {
        prefs.edit().putString("filter", f.name).apply()
        _state.update { it.copy(filter = f) }
    }

    fun setAutoAdvance(on: Boolean) {
        prefs.edit().putBoolean("auto_advance", on).apply()
        _state.update { it.copy(autoAdvance = on) }
    }

    fun setFilmThumbs(on: Boolean) {
        prefs.edit().putBoolean("film_thumbs", on).apply()
        _state.update { it.copy(filmThumbs = on) }
    }

    // --- marks ------------------------------------------------------------------------

    /** Picks (1), rejects (-1) or clears (0) [ids], and/or sets their stars; null leaves that mark alone. */
    fun rate(ids: Set<String>, pick: Int? = null, stars: Int? = null) {
        if (ids.isEmpty() || (pick == null && stars == null)) return
        viewModelScope.launch(Dispatchers.IO) {
            saveOrReport { store.rate(ids, pick?.coerceIn(-1, 1), stars) }
        }
    }

    // --- selection ----------------------------------------------------------------

    fun toggle(id: String) = _state.update {
        it.copy(selection = if (id in it.selection) it.selection - id else it.selection + id)
    }

    /** A long-press drag: [base] (what was selected when it began) plus [ids]. */
    fun selectRange(base: Set<String>, ids: Collection<String>) = _state.update { it.copy(selection = base + ids) }

    fun selectAll(ids: Collection<String>) = _state.update { it.copy(selection = ids.toSet()) }

    fun clearSelection() = _state.update { it.copy(selection = emptySet()) }

    /** Takes the selection off the table; sidecars stay, so a re-import brings the edits back. */
    fun removeSelected() {
        val ids = _state.value.selection
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            saveOrReport {
                store.remove(ids) {
                    host.queue.jobs.value.filter { it.state != JobState.DONE }.map { it.uri }.toSet()
                }
                _state.update { it.copy(selection = it.selection - ids) }
                show(tr("已从观片台移走 {0} 张（编辑记录保留）", ids.size))
            }
        }
    }

    // --- editing --------------------------------------------------------------------

    /**
     * Opens [frame] in [editor] with its sidecar: the whole edit, geometry and
     * RAW white balance included. A frame without one opens the way any photo
     * does, carrying the editor's current look. False while the engine starts.
     */
    fun edit(frame: Frame, editor: EditorViewModel): Boolean {
        if (!editor.ui.value.ready) { show(tr("引擎还在准备，稍等一下")); return false }
        if (editor.ui.value.exporting) { show(tr("正在导出，完成后再打开新照片")); return false }
        val previous = editRequest
        editRequest = viewModelScope.launch {
            previous?.cancelAndJoin()
            try {
                editor.flushFrameEdits()
                val car = withContext(Dispatchers.IO) { store.sidecar(frame.id) }
                val uri = Uri.parse(frame.uri)
                if (car != null) editor.openSaved(uri, car.edit, car.wbK, car.wbTint, frame.id)
                else editor.open(uri, frame.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                show(tr("读取编辑记录失败：{0}", e.message.orEmpty()))
            }
        }
        return true
    }

    /** Writes [edit] (a style from 比较风格) as [frame]'s look, keeping its RAW white balance. */
    fun saveLook(frame: Frame, edit: Edit, label: String) {
        viewModelScope.launch {
            saveOrReport {
                withContext(Dispatchers.IO) {
                    val car = store.sidecar(frame.id)
                    store.saveEdit(frame.id, edit, car?.wbK ?: 0.0, car?.wbTint ?: 0.0)
                }
                show(tr("已把「{0}」用到「{1}」", label, frame.name))
            }
        }
    }

    /**
     * 导出印样: [roll] as one contact-sheet JPEG in Pictures/Spektralab-X, at
     * most [maxPixels] (the editor's cap), as a job in 正在处理 (ProcessingQueue):
     * progress and time left there and in the notification, and a kill resumes it.
     */
    fun exportContactSheet(roll: Roll, maxPixels: Long) {
        host.queue.enqueue(RollContactSheet.job(roll, host.queue.nextId(), maxPixels))
        show(tr("印样已加入“正在处理”，冲洗完缩略图后存进相册"))
    }

    // --- batch ---------------------------------------------------------------------

    /** 复制调整: takes [frame]'s whole edit. A frame never edited has nothing to give. */
    fun copyLook(frame: Frame) {
        viewModelScope.launch {
            val car = withContext(Dispatchers.IO) { store.sidecar(frame.id) }
            if (car == null) { show(tr("这张还没有编辑过，没有可复制的调整")); return@launch }
            _state.update { it.copy(copied = CopiedLook(car.edit, car.wbK, car.wbTint, frame.name)) }
            show(tr("已复制「{0}」的调整", frame.name))
        }
    }

    fun setPasteGroups(groups: Set<LookGroup>) {
        prefs.edit().putStringSet("paste_groups", groups.map { it.name }.toSet()).apply()
        _state.update { it.copy(pasteGroups = groups) }
    }

    /**
     * 粘贴 onto [targets]: the chosen groups of the copied edit, written to
     * each frame's sidecar. Settings, not results: nothing is developed here,
     * and each photo meters itself when it is opened or exported.
     */
    fun paste(targets: List<Frame>, groups: Set<LookGroup>, catalog: Catalog) {
        val from = _state.value.copied ?: return
        if (targets.isEmpty() || groups.isEmpty()) return
        viewModelScope.launch {
            var completed = 0
            try {
                val skipped = withContext(Dispatchers.IO) {
                    var skipped = 0
                    for (f in targets) {
                        val base = store.sidecar(f.id) ?: Sidecar(Edit.NONE)
                        val p = pasteLook(base, f, from, groups, catalog)
                        store.saveEdit(f.id, p.edit, p.wbK, p.wbTint)
                        completed++
                        if (p.edgeSkipped) skipped++
                    }
                    skipped
                }
                show(if (skipped > 0) tr("已粘贴到 {0} 张；其中 {1} 张尺寸未知，片边先没加，打开一次后再粘贴即可", targets.size, skipped)
                     else tr("已粘贴到 {0} 张", targets.size))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                host.events.add("paste save failed: ${e.message}")
                show(tr("已粘贴 {0}/{1} 张，其余保存失败，请检查存储空间后重试", completed, targets.size))
            }
        }
    }

    /**
     * Queues [targets] for export through the 正在处理 queue, each with its
     * sidecar (a frame never edited goes with a fresh edit), at the editor's
     * working size and output choices. Each job opens its own session, so
     * the editor is not held up.
     */
    fun export(targets: List<Frame>, format: ExportFormat, size: ExportSize, editor: UiState) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            val settingsPrefs = app.getSharedPreferences("settings", 0)
            val defaultEdit = NewPhotoDefaults.startingEdit(editor.catalog, settingsPrefs)
            val cars = withContext(Dispatchers.IO) {
                targets.map { f -> f to withShootingData(f, store.sidecar(f.id) ?: Sidecar(defaultEdit)) }
            }
            // One at a time: nextId() is unique only once the previous job is in the list.
            for ((f, car) in cars) host.queue.enqueue(jobFor(f, car, format, size, editor))
            val fresh = cars.count { (_, car) -> car.updated == 0L }
            show(tr("已把 {0} 张加入“正在处理”", cars.size) + if (fresh > 0) tr("（{0} 张未编辑，按默认胶片冲洗）", fresh) else "")
        }
    }

    /**
     * IO. A frame never opened in the editor has no shooting data resolved:
     * a pasted date back (with its data line, or the data face) would print
     * blank. Its EXIF is read once here and fills only what is empty, so a
     * value the editor resolved, or a JPEG fill the user picked, stays.
     */
    private fun withShootingData(f: Frame, car: Sidecar): Sidecar {
        val e = car.edit
        val wantsData = e.dateWithData || e.dateStyle == "data"
        val missing = (e.dateImprint && e.dateText.isEmpty()) || (e.dateImprint && wantsData && e.dateDataText.isEmpty()) ||
            (e.filmEdge && e.edgeFNumber == 0.0)
        if (!missing) return car
        val exif = runCatching { ExifCopy.read(app, Uri.parse(f.uri)) }.getOrNull() ?: return car
        if (exif.isEmpty) return car
        val shot = Edit.withShooting(e, exif)
        return car.copy(edit = e.copy(
            dateText = e.dateText.ifEmpty { shot.dateText },
            dateDataText = e.dateDataText.ifEmpty { shot.dateDataText },
            edgeFNumber = if (e.edgeFNumber == 0.0) shot.edgeFNumber else e.edgeFNumber,
        ))
    }

    private fun jobFor(f: Frame, car: Sidecar, format: ExportFormat, size: ExportSize, ui: UiState): ProcessingJob {
        val edit = ui.catalog.normalize(car.edit)
        // The size it will be processed at: the working edge and pixel cap, as the editor opens it.
        val (w, h) = if (f.dimsKnown) f.width to f.height else 0 to 0
        val s = SourceLoader.fitScale(w, h, ui.workingEdge, ui.maxPixels)
        val ow = w * s
        val oh = h * s
        val long = maxOf(ow, oh)
        val px = (ow * oh).toLong()
        val outPixels = if (size == ExportSize.SHARE && long > SHARE_EDGE) (px * (SHARE_EDGE / long) * (SHARE_EDGE / long)).toLong() else px
        return ProcessingJob(
            id = host.queue.nextId(), uri = f.uri, name = f.name, raw = f.raw,
            editJson = edit.toJson().toString(), wbK = car.wbK, wbTint = car.wbTint,
            lookJson = if (edit.look.neutral) "" else edit.look.toJson().toString(),
            format = format, size = size, workingEdge = ui.workingEdge, maxPixels = ui.maxPixels,
            outPixels = outPixels, workingPixels = if (f.dimsKnown) px else 0,
            frameJson = if (edit.frame.isNone) "" else edit.frame.toJson().toString(),
            filmLabel = if (edit.noFilm) "" else ui.catalog.film(edit.film)?.label ?: "",
            wideGamut = ui.wideGamut, highlightStops = ui.highlightStops,
        )
    }

    private var lastCurateBackup: List<Triple<String, Int, Int>> = emptyList()

    /**
     * 快速选片: analyzes thumbnails across [targets], clustering burst duplicates (`dHash`),
     * rejecting dark/blown/blurry shots, and marking sharp well-exposed shots as Picks (4-5★).
     * Preserves already manually-rated frames unless all targets are already rated, and records
     * a snapshot so the user can 1-tap undo from the completion snackbar.
     */
    fun aiCurateFrames(targets: List<Frame>) {
        if (targets.isEmpty() || _state.value.curating) return
        _state.update { it.copy(curating = true, canUndoCurate = false) }
        viewModelScope.launch {
            try {
                val unrated = targets.filter { it.pick == 0 && it.stars == 0 }
                val effective = if (unrated.isNotEmpty()) unrated else targets
                val preserved = targets.size - effective.size
                val snapshot = effective.map { Triple(it.id, it.pick, it.stars) }
                val decisions = withContext(Dispatchers.Default) {
                    val metrics = effective.mapNotNull { frame ->
                        val bmp = Thumbnails.load(app, frame, 256) ?: return@mapNotNull null
                        if (bmp.isRecycled) null else RollCurationEngine.measureBitmap(frame.id, bmp)
                    }
                    RollCurationEngine.curateRoll(metrics)
                }
                if (decisions.isEmpty()) {
                    show(tr("未能读取缩略图，请稍后重试"))
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    for (d in decisions) {
                        store.rate(setOf(d.id), d.pick, d.stars)
                    }
                }
                lastCurateBackup = snapshot
                val picks = decisions.count { it.pick > 0 }
                val dupes = decisions.count { it.duplicateOf != null }
                val rejects = decisions.count { it.pick < 0 }
                val msg = if (preserved > 0) {
                    tr("选片完成：推荐 {0} 张 · 连拍归并 {1} 张 · 淘汰 {2} 张（已保留 {3} 张手动评分）", picks, dupes, rejects, preserved)
                } else {
                    tr("选片完成：推荐 {0} 张 · 连拍归并 {1} 张 · 淘汰 {2} 张", picks, dupes, rejects)
                }
                _state.update { it.copy(canUndoCurate = true, message = msg) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                show(tr("选片失败：{0}", e.message.orEmpty()))
            } finally {
                _state.update { it.copy(curating = false) }
            }
        }
    }

    /** Restores ratings and pick/reject flags from the most recent [aiCurateFrames] run. */
    fun undoLastCurate() {
        val backup = lastCurateBackup
        if (backup.isEmpty()) return
        lastCurateBackup = emptyList()
        _state.update { it.copy(canUndoCurate = false) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                for ((id, pick, stars) in backup) {
                    store.rate(setOf(id), pick, stars)
                }
            }
            show(tr("已撤销上次快速选片"))
        }
    }

    /**
     * 整卷曝光与色温统一: harmonizes per-frame exposure and enlarger Y/M filtration across
     * [targets] toward the roll's median luminance & illuminant for cohesive lab printing.
     */
    fun aiNormalizeRollContinuity(targets: List<Frame>, catalog: Catalog) {
        if (targets.size < 2 || _state.value.curating) {
            if (targets.size < 2) show(tr("至少需要 2 张照片才能进行整卷统一"))
            return
        }
        _state.update { it.copy(curating = true) }
        viewModelScope.launch {
            try {
                val deltas = withContext(Dispatchers.Default) {
                    val metrics = targets.mapNotNull { frame ->
                        val bmp = Thumbnails.load(app, frame, 256) ?: return@mapNotNull null
                        if (bmp.isRecycled) null else RollCurationEngine.measureBitmap(frame.id, bmp)
                    }
                    RollCurationEngine.computeRollContinuity(metrics)
                }
                if (deltas.isEmpty()) {
                    show(tr("未能读取缩略图，请稍后重试"))
                    return@launch
                }
                val settingsPrefs = app.getSharedPreferences("settings", 0)
                val defaultEdit = NewPhotoDefaults.startingEdit(catalog, settingsPrefs)
                withContext(Dispatchers.IO) {
                    for (delta in deltas) {
                        val existing = store.sidecar(delta.id)
                        val base = existing?.edit ?: defaultEdit
                        val harmonized = catalog.normalize(RollCurationEngine.applyContinuityToEdit(base, delta))
                        store.saveEdit(delta.id, harmonized, existing?.wbK ?: 0.0, existing?.wbTint ?: 0.0)
                    }
                }
                show(tr("已完成 {0} 张整卷曝光与色温统一", deltas.size))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                show(tr("整卷统一失败：{0}", e.message.orEmpty()))
            } finally {
                _state.update { it.copy(curating = false) }
            }
        }
    }

    // --- watch folder auto-import ---------------------------------------------------

    fun bindWatchFolder(treeUri: Uri?) {
        if (treeUri == null) return
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { watchManager.bind(treeUri) }
            _state.update { it.copy(watchFolder = name) }
            scanWatchFolder(manual = true)
        }
    }

    fun scanWatchFolder(manual: Boolean = true) {
        if (watchManager.boundUri() == null) return
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { watchManager.scanAndImport(store) } ?: return@launch
                if (res.added > 0) {
                    show(tr("已从监听目录「{0}」自动入卷 {1} 张新照片", res.folderName, res.added))
                } else if (manual) {
                    show(tr("监听目录「{0}」暂无新照片", res.folderName))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) show(tr("目录扫描失败：{0}", e.message.orEmpty()))
            }
        }
    }

    fun clearWatchFolder() {
        watchManager.unbind()
        _state.update { it.copy(watchFolder = null) }
        show(tr("已取消目录自动入卷"))
    }

    // --- messages -------------------------------------------------------------------

    private suspend fun saveOrReport(block: suspend () -> Unit) {
        try { block() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            host.events.add("light table save failed: ${e.message}")
            show(tr("保存失败，请检查存储空间后重试"))
        }
    }

    fun show(text: String) = _state.update { it.copy(message = text) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    companion object {
        /** The grid's column counts, pinched through in this order. */
        val COLUMNS = listOf(2, 3, 4, 6)
        /** The engine's preview tier, the share size's long edge (as EditorViewModel). */
        private const val SHARE_EDGE = 3400.0
    }
}
