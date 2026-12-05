package com.dearded.spektralab

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import java.net.URLDecoder
import java.util.Locale

data class WatchScanResult(
    val added: Int,
    val totalDiscovered: Int,
    val folderName: String,
)

/**
 * SAF DocumentTree watch-folder auto-importer for the Light Table ("目录自动入卷").
 *
 * Persists a read-only tree grant in `light_table` SharedPreferences and scans
 * top-level + 1-level camera subfolders (`DCIM/Camera`, `100MSDCF`, SD card folders)
 * on an IO thread, importing newly discovered RAW/photo files into [FrameStore].
 */
class WatchFolderManager(
    private val context: Context,
    private val prefs: SharedPreferences = context.getSharedPreferences("light_table", 0),
) {
    fun boundUri(): Uri? = prefs.getString(KEY_WATCH_URI, null)?.takeIf { it.isNotBlank() }?.let(Uri::parse)

    fun boundFolderName(): String? = prefs.getString(KEY_WATCH_NAME, null)?.takeIf { it.isNotBlank() }

    fun bind(treeUri: Uri): String {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val name = resolveTreeDisplayName(context, treeUri)
        prefs.edit()
            .putString(KEY_WATCH_URI, treeUri.toString())
            .putString(KEY_WATCH_NAME, name)
            .apply()
        return name
    }

    fun unbind() {
        val old = boundUri()
        prefs.edit().remove(KEY_WATCH_URI).remove(KEY_WATCH_NAME).apply()
        if (old != null) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    old,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    fun scanAndImport(store: FrameStore, maxImport: Int = MAX_PER_SCAN): WatchScanResult? {
        val treeUri = boundUri() ?: return null
        val folderName = boundFolderName() ?: fallbackFolderLabel(treeUri.toString())
        store.load()
        val existingUris = store.frames.value.mapTo(HashSet()) { it.uri }
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val discovered = ArrayList<Pair<Uri, Long>>()
        collectFolderDocuments(treeUri, rootDocId, depth = 0, maxDepth = 1, out = discovered)
        val candidates = discovered
            .sortedByDescending { it.second }
            .map { it.first }
            .filter { it.toString() !in existingUris }
            .take(maxImport)
        val added = if (candidates.isEmpty()) 0 else store.import(candidates)
        return WatchScanResult(
            added = added,
            totalDiscovered = discovered.size,
            folderName = folderName,
        )
    }

    private fun collectFolderDocuments(
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        maxDepth: Int,
        out: MutableList<Pair<Uri, Long>>,
    ) {
        if (out.size >= MAX_ENUMERATED) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val subDirs = ArrayList<String>()
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idxId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val idxName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val idxMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val idxMod = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext() && out.size < MAX_ENUMERATED) {
                    val docId = if (idxId >= 0 && !c.isNull(idxId)) c.getString(idxId) else continue
                    val name = if (idxName >= 0 && !c.isNull(idxName)) c.getString(idxName) else ""
                    val mime = if (idxMime >= 0 && !c.isNull(idxMime)) c.getString(idxMime) else null
                    val mod = if (idxMod >= 0 && !c.isNull(idxMod)) c.getLong(idxMod) else 0L
                    if (name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < maxDepth) subDirs.add(docId)
                    } else if (isSupportedPhotoDocument(name, mime)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(docUri to mod)
                    }
                }
            }
        }
        if (depth < maxDepth) {
            for (sub in subDirs) {
                if (out.size >= MAX_ENUMERATED) break
                collectFolderDocuments(treeUri, sub, depth + 1, maxDepth, out)
            }
        }
    }

    companion object {
        private const val KEY_WATCH_URI = "watch_tree_uri"
        private const val KEY_WATCH_NAME = "watch_folder_name"
        private const val MAX_PER_SCAN = 300
        private const val MAX_ENUMERATED = 2000

        private val PHOTO_EXTENSIONS = setOf(
            "jpg", "jpeg", "jpe", "heic", "heif", "avif", "png", "webp", "tif", "tiff", "bmp",
        )

        internal fun isSupportedPhotoDocument(name: String, mime: String?): Boolean {
            val trimmed = name.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(".")) return false
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.endsWith(".spklook") || lower.endsWith(".cube") || lower.endsWith(".xmp") || lower.endsWith(".json")) {
                return false
            }
            if (lower.contains("hald") && lower.endsWith(".png")) return false
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) return false
            val ext = lower.substringAfterLast('.', "")
            if (ext in PHOTO_EXTENSIONS || ext in SourceLoader.RAW_EXTENSIONS) return true
            val lowerMime = mime?.lowercase(Locale.ROOT).orEmpty()
            return lowerMime.startsWith("image/") && lowerMime != "image/svg+xml"
        }

        internal fun fallbackFolderLabel(uriString: String): String {
            val decoded = runCatching { URLDecoder.decode(uriString, "UTF-8") }.getOrDefault(uriString)
            val afterColon = decoded.substringAfterLast(':', "")
            val candidate = (if (afterColon.isNotBlank()) afterColon else decoded)
                .trimEnd('/')
                .substringAfterLast('/')
            return candidate.ifBlank { "DCIM" }
        }

        private fun resolveTreeDisplayName(context: Context, treeUri: Uri): String {
            runCatching {
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) {
                        val name = c.getString(0)?.trim().orEmpty()
                        if (name.isNotEmpty()) return name
                    }
                }
            }
            return fallbackFolderLabel(treeUri.toString())
        }
    }
}
