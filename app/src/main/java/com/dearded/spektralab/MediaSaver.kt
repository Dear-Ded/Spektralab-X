package com.dearded.spektralab

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes files into the gallery so that a kill at any moment leaves either a
 * complete, verified file or nothing visible:
 *
 *  1. the file is encoded and checked first (a `.part` in cache, or written
 *     straight into an entry that stays IS_PENDING=1, which the gallery hides);
 *  2. a pending entry gets the bytes and is checked again;
 *  3. only then is IS_PENDING cleared.
 *
 * A pending entry a killed process left behind is removed at the next start
 * ([sweepPending], ProcessingQueue); MediaStore itself expires them after a week.
 */
object MediaSaver {
    const val FOLDER = "Spektralab-X"
    /** Every name this app has saved under, before and after the rename. */
    private val PREFIXES = listOf("Spektralab-X_", "SpektraLab_")

    /** A new pending entry for [name]. */
    fun create(context: Context, name: String, mime: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        // Some builds refuse TIFF in the images collection; Downloads takes any type.
        return runCatching {
            resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        }.getOrNull() ?: run {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/$FOLDER")
            resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } ?: throw EngineException(tr("无法在相册中创建文件"))
    }

    /** Makes a checked entry visible. */
    fun publish(context: Context, uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (context.contentResolver.update(uri, values, null, null) != 1) throw EngineException(tr("无法发布到相册"))
    }

    /** Null cursors and provider failures are unknown; a successful empty query confirms absence. */
    fun state(context: Context, uri: Uri): GalleryEntry = GalleryTransaction.read {
        val projection = arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.DISPLAY_NAME)
        val cursor: Cursor? = if (Build.VERSION.SDK_INT >= 30) {
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
            context.contentResolver.query(uri, projection, args, null)
        } else {
            @Suppress("DEPRECATION")
            context.contentResolver.query(MediaStore.setIncludePending(uri), projection, null, null, null)
        }
        cursor?.use { c ->
            if (c.moveToFirst()) GalleryEntry(if (c.getInt(0) != 0) GalleryState.PENDING else GalleryState.PUBLISHED, c.getString(1).orEmpty())
            else GalleryEntry(GalleryState.GONE)
        }
    }

    /**
     * Deletes [uri] only while it is still pending: a kill between publishing
     * and recording it must not delete a finished photo. Never throws.
     */
    fun discardIfPending(context: Context, uri: Uri): GalleryEntry = GalleryTransaction.discardPending(
        query = { state(context, uri) },
        delete = { context.contentResolver.delete(uri, "${MediaStore.MediaColumns.IS_PENDING} = 1", null) },
    )

    /**
     * Copies a verified [file] into a new entry, checks the copy's size and
     * publishes it. [onCreated] hears the pending entry before any byte is
     * written, so a kill from then on can be cleaned up.
     */
    fun saveFile(context: Context, file: File, name: String, mime: String, onCreated: (Uri) -> Unit = {}): Uri {
        val resolver = context.contentResolver
        val uri = create(context, name, mime)
        try {
            onCreated(uri)
            resolver.openOutputStream(uri, "wt")?.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
                ?: throw EngineException(tr("无法写入文件"))
            val written = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            if (written != file.length()) throw EngineException(tr("写入相册不完整（{0} / {1} 字节）", written, file.length()))
            publish(context, uri)
            return uri
        } catch (e: Throwable) {
            discardIfPending(context, uri)
            throw e
        }
    }

    /** Writes one file into the gallery through [write], pending until it is complete. */
    fun save(context: Context, name: String, mime: String, write: (java.io.OutputStream) -> Unit) {
        val resolver = context.contentResolver
        val uri = create(context, name, mime)
        try {
            resolver.openOutputStream(uri, "wt")?.use(write) ?: throw EngineException(tr("无法写入文件"))
            val written = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            if (written <= 0L) throw EngineException(tr("写入相册失败：文件为空"))
            publish(context, uri)
        } catch (e: Throwable) {
            discardIfPending(context, uri)
            throw e
        }
    }

    /** Removes untracked pending entries of ours; unresolved queue tickets stay protected. Never throws. */
    fun sweepPending(context: Context, protectedUris: Set<String> = emptySet()): Int {
        var removed = 0
        for (collection in listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        )) runCatching {
            val selection = PREFIXES.joinToString(" OR ") { "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?" }
            val args = PREFIXES.map { "$it%" }.toTypedArray()
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            // MediaStore lists only the calling app's own pending entries, so these are ours.
            val cursor = if (Build.VERSION.SDK_INT >= 30) {
                context.contentResolver.query(collection, projection, Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                }, null)
            } else {
                @Suppress("DEPRECATION")
                context.contentResolver.query(MediaStore.setIncludePending(collection), projection,
                    "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ($selection)", args, null)
            }
            val ids = ArrayList<Long>()
            cursor?.use { c -> while (c.moveToNext()) ids += c.getLong(0) }
            for (id in ids) {
                val uri = ContentUris.withAppendedId(collection, id)
                if (uri.toString() in protectedUris) continue
                if (runCatching { context.contentResolver.delete(uri, "${MediaStore.MediaColumns.IS_PENDING} = 1", null) }
                        .getOrDefault(0) > 0) removed++
            }
        }
        return removed
    }

    /**
     * A JPEG is complete when its header gives the expected size and it ends
     * with the end-of-image marker (a cut-off file decodes to grey rows).
     */
    fun checkJpeg(file: File, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !file.isFile) {
            throw EngineException(tr("JPEG 校验失败：文件不完整"))
        }
        val (sofW, sofH) = readJpegFrameAndVerifyEoi(file)
        if (sofW != width || sofH != height) {
            throw EngineException(tr("JPEG 校验失败：{0}×{1}，应为 {2}×{3}", sofW, sofH, width, height))
        }
        decodePlatformBoundsIfAvailable(file)?.let { (outW, outH) ->
            if (outW != width || outH != height) {
                throw EngineException(tr("JPEG 校验失败：{0}×{1}，应为 {2}×{3}", outW, outH, width, height))
            }
        }
    }

    private fun readJpegFrameAndVerifyEoi(file: File): Pair<Int, Int> {
        RandomAccessFile(file, "r").use { f ->
            val len = f.length()
            if (len < 4L) throw EngineException(tr("JPEG 校验失败：文件不完整"))
            val hdr = ByteArray(8)
            f.readFully(hdr, 0, 2)
            if ((hdr[0].toInt() and 0xFF) != 0xFF || (hdr[1].toInt() and 0xFF) != 0xD8) {
                throw EngineException(tr("JPEG 校验失败：文件不完整"))
            }
            f.seek(len - 2L)
            f.readFully(hdr, 0, 2)
            if ((hdr[0].toInt() and 0xFF) != 0xFF || (hdr[1].toInt() and 0xFF) != 0xD9) {
                throw EngineException(tr("JPEG 校验失败：文件不完整"))
            }
            var pos = 2L
            var sofWidth = -1
            var sofHeight = -1
            var sawSos = false
            while (pos < len) {
                f.seek(pos)
                val first = f.read()
                if (first != 0xFF) throw EngineException(tr("JPEG 校验失败：文件不完整"))
                pos++
                var b = f.read()
                pos++
                while (b == 0xFF && pos < len) {
                    b = f.read()
                    pos++
                }
                if (b < 0 || b == 0x00 || b == 0xD9) break
                if (b in 0xD0..0xD8 || b == 0x01) continue
                if (pos + 2L > len) throw EngineException(tr("JPEG 校验失败：文件不完整"))
                f.readFully(hdr, 0, 2)
                val segLen = ((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)
                if (segLen < 2 || pos + segLen > len) throw EngineException(tr("JPEG 校验失败：文件不完整"))
                if (b in 0xC0..0xCF && b != 0xC4 && b != 0xC8 && b != 0xCC) {
                    if (segLen < 8) throw EngineException(tr("JPEG 校验失败：文件不完整"))
                    f.readFully(hdr, 0, 5)
                    sofHeight = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    sofWidth = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                }
                if (b == 0xDA) {
                    sawSos = true
                    break
                }
                pos += segLen
            }
            if (sofWidth <= 0 || sofHeight <= 0 || !sawSos) {
                throw EngineException(tr("JPEG 校验失败：文件不完整"))
            }
            return sofWidth to sofHeight
        }
    }

    /**
     * A HEIF is complete when it opens with an ftyp box of a still-image brand
     * (heic, heix, mif1) and the platform decoder reports the expected size.
     */
    fun checkHeif(file: File, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !file.isFile) {
            throw EngineException(tr("HEIF 校验失败：文件不完整"))
        }
        val fileLen = file.length()
        val head = RandomAccessFile(file, "r").use { f ->
            if (fileLen < 16) null else ByteArray(16).also { f.readFully(it) }
        } ?: throw EngineException(tr("HEIF 校验失败：文件不完整"))
        val ftypSize = ByteBuffer.wrap(head, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val box = String(head, 4, 4, Charsets.US_ASCII)
        val brand = String(head, 8, 4, Charsets.US_ASCII)
        if (box != "ftyp" || brand !in setOf("heic", "heix", "mif1")) {
            throw EngineException(tr("HEIF 校验失败：不是 HEIF 文件（{0} {1}）", box, brand))
        }
        if (ftypSize < 16L || ftypSize > fileLen) {
            throw EngineException(tr("HEIF 校验失败：文件不完整"))
        }
        verifyIsoBmffBoxes(file, fileLen)
        val decoded = decodePlatformBoundsIfAvailable(file)
        if (decoded != null) {
            if (decoded.first != width || decoded.second != height) {
                throw EngineException(tr("HEIF 校验失败：{0}×{1}，应为 {2}×{3}", decoded.first, decoded.second, width, height))
            }
        } else {
            val ispe = findHeifIspeDimensions(file, fileLen)
                ?: throw EngineException(tr("HEIF 校验失败：文件不完整"))
            if (ispe.first != width || ispe.second != height) {
                throw EngineException(tr("HEIF 校验失败：{0}×{1}，应为 {2}×{3}", ispe.first, ispe.second, width, height))
            }
        }
    }

    private fun verifyIsoBmffBoxes(file: File, fileLen: Long) {
        RandomAccessFile(file, "r").use { f ->
            var pos = 0L
            val hdr = ByteArray(16)
            var boxCount = 0
            while (pos < fileLen) {
                if (pos + 8L > fileLen) throw EngineException(tr("HEIF 校验失败：文件不完整"))
                f.seek(pos)
                f.readFully(hdr, 0, 8)
                val size32 = ByteBuffer.wrap(hdr, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val boxSize = when (size32) {
                    0L -> fileLen - pos
                    1L -> {
                        if (pos + 16L > fileLen) throw EngineException(tr("HEIF 校验失败：文件不完整"))
                        f.readFully(hdr, 8, 8)
                        ByteBuffer.wrap(hdr, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                    }
                    else -> size32
                }
                val minHeader = if (size32 == 1L) 16L else 8L
                if (boxSize < minHeader || pos + boxSize > fileLen) {
                    throw EngineException(tr("HEIF 校验失败：文件不完整"))
                }
                pos += boxSize
                boxCount++
            }
            if (boxCount < 2) throw EngineException(tr("HEIF 校验失败：文件不完整"))
        }
    }

    private fun findHeifIspeDimensions(file: File, fileLen: Long): Pair<Int, Int>? {
        RandomAccessFile(file, "r").use { f ->
            var pos = 0L
            val hdr = ByteArray(16)
            while (pos + 8L <= fileLen) {
                f.seek(pos)
                f.readFully(hdr, 0, 8)
                val size32 = ByteBuffer.wrap(hdr, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val type = String(hdr, 4, 4, Charsets.US_ASCII)
                val headerSize = if (size32 == 1L) 16L else 8L
                val boxSize = when (size32) {
                    0L -> fileLen - pos
                    1L -> {
                        if (pos + 16L > fileLen) return null
                        f.readFully(hdr, 8, 8)
                        ByteBuffer.wrap(hdr, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                    }
                    else -> size32
                }
                if (boxSize < headerSize || pos + boxSize > fileLen) return null
                if (type == "meta" && boxSize - headerSize in 20L..(4L * 1024 * 1024)) {
                    val body = ByteArray((boxSize - headerSize).toInt())
                    f.seek(pos + headerSize)
                    f.readFully(body)
                    for (i in 0..body.size - 20) {
                        if (body[i + 4] == 'i'.code.toByte() && body[i + 5] == 's'.code.toByte() &&
                            body[i + 6] == 'p'.code.toByte() && body[i + 7] == 'e'.code.toByte()) {
                            val ispeSize = ByteBuffer.wrap(body, i, 4).order(ByteOrder.BIG_ENDIAN).int
                            if (ispeSize == 20 && body[i + 8].toInt() == 0) {
                                val w = ByteBuffer.wrap(body, i + 12, 4).order(ByteOrder.BIG_ENDIAN).int
                                val h = ByteBuffer.wrap(body, i + 16, 4).order(ByteOrder.BIG_ENDIAN).int
                                if (w > 0 && h > 0) return w to h
                            }
                        }
                    }
                }
                pos += boxSize
            }
        }
        return null
    }

    private fun decodePlatformBoundsIfAvailable(file: File): Pair<Int, Int>? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth == 0 && opts.outHeight == 0) null else opts.outWidth to opts.outHeight
    } catch (e: RuntimeException) {
        if (e.message?.contains("not mocked") == true) null else throw e
    }

    /**
     * The TIFF tiff16.cpp writes, read back from the entry: the header points
     * to a directory (patched last, so a cut-off file has none), it is RGB16,
     * the strips cover the frame, and every strip inflates to exactly its rows.
     * Uncompressed strips (older builds) are checked for size only.
     */
    fun checkTiff(context: Context, uri: Uri) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw EngineException(tr("TIFF 校验失败：{0}", tr("无法读取")))
        pfd.use {
            // Not closed itself: the descriptor belongs to pfd.
            checkTiff(FileInputStream(pfd.fileDescriptor).channel)
        }
    }

    fun checkTiff(file: File) {
        if (!file.isFile) throw EngineException(tr("TIFF 校验失败：{0}", tr("无法读取")))
        FileInputStream(file).use { checkTiff(it.channel) }
    }

    internal fun checkTiff(channel: java.nio.channels.FileChannel) {
        fun bad(why: String): Nothing = throw EngineException(tr("TIFF 校验失败：{0}", why))
        val size = channel.size()
        fun read(at: Long, n: Int): ByteBuffer {
            if (at < 0 || n < 0 || at + n > size) bad(tr("文件不完整（{0} 字节）", size))
            val buf = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
            while (buf.hasRemaining()) if (channel.read(buf, at + buf.position()) < 0) bad(tr("读取中断"))
            buf.flip()
            return buf
        }
        val head = read(0, 8)
        if (head.get(0) != 'I'.code.toByte() || head.get(1) != 'I'.code.toByte() || head.getShort(2).toInt() != 42) bad(tr("文件头"))
        val ifd = head.getInt(4).toLong() and 0xFFFFFFFFL
        if (ifd < 8) bad(tr("目录缺失，文件未写完"))
        val entries = read(ifd, 2).getShort(0).toInt() and 0xFFFF
        val dir = read(ifd + 2, entries * 12)
        val tags = HashMap<Int, LongArray>()
        for (i in 0 until entries) {
            val at = i * 12
            val tag = dir.getShort(at).toInt() and 0xFFFF
            val type = dir.getShort(at + 2).toInt()
            if (type != 3 && type != 4) continue
            val count = dir.getInt(at + 4).toLong() and 0xFFFFFFFFL
            if (count > 1_000_000) bad(tr("目录项 {0} 过大", tag))
            val unit = if (type == 3) 2 else 4
            val bytes = (count * unit).toInt()
            val data = if (bytes <= 4) {
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).also { b -> for (k in 0 until 4) b.put(k, dir.get(at + 8 + k)) }
            } else {
                read(dir.getInt(at + 8).toLong() and 0xFFFFFFFFL, bytes)
            }
            tags[tag] = LongArray(count.toInt()) { k ->
                if (type == 3) data.getShort(k * 2).toLong() and 0xFFFF else data.getInt(k * 4).toLong() and 0xFFFFFFFFL
            }
        }
        fun one(tag: Int): Long = tags[tag]?.singleOrNull() ?: bad(tr("缺少标签 {0}", tag))
        val width = one(256)
        val height = one(257)
        if (width <= 0 || height <= 0) bad(tr("尺寸 {0}×{1}", width, height))
        if (tags[258]?.toList() != listOf(16L, 16L, 16L) || one(277) != 3L) bad(tr("不是 16 位 RGB"))
        val compression = one(259)
        val rows = tags[278]?.singleOrNull() ?: height
        val offsets = tags[273] ?: bad(tr("缺少数据位置"))
        val counts = tags[279] ?: bad(tr("缺少数据长度"))
        if (rows <= 0 || offsets.size.toLong() != (height + rows - 1) / rows || counts.size != offsets.size) bad(tr("分条信息不一致"))
        val rowBytes = width * 6
        val stripBytes = rowBytes * minOf(rows, height)
        if (stripBytes >= Int.MAX_VALUE) bad(tr("分条过大"))
        // One byte spare, so a strip that inflates to more than its rows is caught.
        val out = ByteArray(stripBytes.toInt() + 1)
        val inflater = java.util.zip.Inflater()
        try {
            for (s in offsets.indices) {
                val expect = rowBytes * minOf(rows, height - s * rows)
                when (compression) {
                    1L -> if (counts[s] != expect || offsets[s] + counts[s] > size) bad(tr("第 {0} 条不完整", s + 1))
                    8L, 32946L -> {
                        val input = read(offsets[s], counts[s].toInt())
                        inflater.reset()
                        inflater.setInput(input.array(), 0, input.limit())
                        var got = 0
                        while (!inflater.finished() && got < out.size) {
                            val k = inflater.inflate(out, got, out.size - got)
                            if (k == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                            got += k
                        }
                        if (!inflater.finished() || got.toLong() != expect) bad(tr("第 {0} 条数据损坏", s + 1))
                    }
                    else -> bad(tr("压缩方式 {0}", compression))
                }
            }
        } catch (e: java.util.zip.DataFormatException) {
            bad(tr("数据损坏"))
        } finally {
            inflater.end()
        }
    }
}
