package com.dearded.spektralab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class DiptychOrientation { AUTO, HORIZONTAL, VERTICAL }

data class DiptychPrepared(
    val compositeUri: Uri,
    val uriA: Uri,
    val uriB: Uri,
    val width: Int,
    val height: Int,
    val exifA: ExifCopy,
    val exifB: ExifCopy,
    val dateA: String,
    val dateB: String,
)

/**
 * Physical Half-Frame Diptych Composer ("半格双拼叙事机"):
 *
 * Matches upstream `overscan.cpp` (`135_half`: `24.0 mm` across × `18.0 mm` along,
 * `kPairAdvanceMM = 19.0 mm`, total gate = `37.0 × 24.0 mm`):
 * - In horizontal strip orientation (`2590 × 1680 px`, exact `37 : 24` ratio):
 *   - Frame A occupies `[0, 1260)` (`18 / 37` of width, `3 : 4` portrait half-frame);
 *   - `1 mm` camera septum occupies `[1260, 1330)` (`1 / 37` of width), where C++ `overscan.cpp`
 *     casts physical `P_WALL_GLOW` halation bleed from both adjacent frames across the septum;
 *   - Frame B occupies `[1330, 2590)` (`18 / 37` of width, `3 : 4` portrait half-frame).
 * - In vertical strip orientation (`1680 × 2590 px`, exact `24 : 37` ratio):
 *   - Two `4 : 3` landscape half-frames stacked top (`[0, 1260)`) and bottom (`[1330, 2590)`).
 * - Total composite size is `4.35 MP` (`6.96 MP` with `1.6×` overscan rebate), safely within
 *   Adreno 7xx's `128 MiB` single-SSBO budget with zero multi-session overhead.
 */
object HalfFrameDiptych {
    const val LONG_PX = 2590  // 37 * 70
    const val SHORT_PX = 1680 // 24 * 70
    const val FRAME_ALONG_PX = 1260 // 18 * 70
    const val SEPTUM_PX = 70        // 1 * 70 (1260 + 70 + 1260 = 2590)
    private const val MAX_KEPT_FILES = 6

    fun composePair(
        context: Context,
        uriA: Uri,
        uriB: Uri,
        orientation: DiptychOrientation = DiptychOrientation.AUTO,
        dateOrder: String = "japan",
    ): DiptychPrepared {
        val exifA = ExifCopy.read(context, uriA)
        val exifB = ExifCopy.read(context, uriB)
        val bmpA = decodeOriented(context, uriA, LONG_PX)
            ?: throw EngineException(tr("无法读取第一张照片"))
        val bmpB = try {
            decodeOriented(context, uriB, LONG_PX)
                ?: throw EngineException(tr("无法读取第二张照片"))
        } catch (t: Throwable) {
            bmpA.recycle()
            throw t
        }
        val composed = try {
            composeBitmaps(bmpA, bmpB, orientation)
        } finally {
            bmpA.recycle()
            bmpB.recycle()
        }
        val outW = composed.width
        val outH = composed.height
        val dir = File(context.filesDir, "diptych").apply { mkdirs() }
        pruneOldFiles(dir)
        val outFile = File(dir, "diptych_${System.currentTimeMillis()}.jpg")
        try {
            outFile.outputStream().buffered().use { out ->
                if (!composed.compress(Bitmap.CompressFormat.JPEG, 96, out)) {
                    throw EngineException(tr("半格双拼合成失败"))
                }
            }
        } finally {
            composed.recycle()
        }
        exifA.applyTo(outFile, outW, outH, wide = false)
        val dateA = Edit.dateBackText(exifA.dateTimeOriginal, dateOrder)
        val dateB = Edit.dateBackText(exifB.dateTimeOriginal, dateOrder)
        return DiptychPrepared(
            compositeUri = Uri.fromFile(outFile),
            uriA = uriA,
            uriB = uriB,
            width = outW,
            height = outH,
            exifA = exifA,
            exifB = exifB,
            dateA = dateA,
            dateB = dateB,
        )
    }

    internal fun composeBitmaps(
        bmpA: Bitmap,
        bmpB: Bitmap,
        orientation: DiptychOrientation = DiptychOrientation.AUTO,
    ): Bitmap {
        val verticalStrip = when (orientation) {
            DiptychOrientation.HORIZONTAL -> false
            DiptychOrientation.VERTICAL -> true
            DiptychOrientation.AUTO -> bmpA.width > bmpA.height && bmpB.width > bmpB.height
        }
        val canvasW = if (verticalStrip) SHORT_PX else LONG_PX
        val canvasH = if (verticalStrip) LONG_PX else SHORT_PX
        val out = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        // Unexposed film base under the 1mm septum wall
        canvas.drawColor(Color.rgb(12, 11, 10))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (!verticalStrip) {
            val slotA = RectF(0f, 0f, FRAME_ALONG_PX.toFloat(), SHORT_PX.toFloat())
            val slotB = RectF((FRAME_ALONG_PX + SEPTUM_PX).toFloat(), 0f, LONG_PX.toFloat(), SHORT_PX.toFloat())
            drawCenterCrop(canvas, bmpA, slotA, paint)
            drawCenterCrop(canvas, bmpB, slotB, paint)
        } else {
            val slotA = RectF(0f, 0f, SHORT_PX.toFloat(), FRAME_ALONG_PX.toFloat())
            val slotB = RectF(0f, (FRAME_ALONG_PX + SEPTUM_PX).toFloat(), SHORT_PX.toFloat(), LONG_PX.toFloat())
            drawCenterCrop(canvas, bmpA, slotA, paint)
            drawCenterCrop(canvas, bmpB, slotB, paint)
        }
        return out
    }

    private fun drawCenterCrop(canvas: Canvas, src: Bitmap, dst: RectF, paint: Paint) {
        val sw = src.width.toFloat().coerceAtLeast(1f)
        val sh = src.height.toFloat().coerceAtLeast(1f)
        val targetAspect = dst.width() / dst.height()
        val srcAspect = sw / sh
        val srcRect = if (srcAspect > targetAspect) {
            val cw = (sh * targetAspect).roundToInt().coerceIn(1, src.width)
            val x0 = ((src.width - cw) / 2).coerceAtLeast(0)
            Rect(x0, 0, x0 + cw, src.height)
        } else {
            val ch = (sw / targetAspect).roundToInt().coerceIn(1, src.height)
            val y0 = ((src.height - ch) / 2).coerceAtLeast(0)
            Rect(0, y0, src.width, y0 + ch)
        }
        canvas.drawBitmap(src, srcRect, dst, paint)
    }

    private fun decodeOriented(context: Context, uri: Uri, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = max(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val orientation = runCatching {
            openStream(context, uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = exifMatrix(orientation) ?: return raw
        return runCatching {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                if (it !== raw) raw.recycle()
            }
        }.getOrDefault(raw)
    }

    private fun openStream(context: Context, uri: Uri) =
        if (uri.scheme == "file") uri.path?.let(::File)?.takeIf { it.isFile }?.inputStream()
        else context.contentResolver.openInputStream(uri)

    private fun exifMatrix(orientation: Int): Matrix? = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { postRotate(90f) }
        ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { postRotate(180f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { postRotate(270f) }
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { preScale(-1f, 1f) }
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { preScale(1f, -1f) }
        ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { preScale(-1f, 1f); postRotate(270f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { preScale(-1f, 1f); postRotate(90f) }
        else -> null
    }

    private fun pruneOldFiles(dir: File) {
        val existing = dir.listFiles { f -> f.isFile && f.name.startsWith("diptych_") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (existing.size >= MAX_KEPT_FILES) {
            existing.drop(MAX_KEPT_FILES - 1).forEach { runCatching { it.delete() } }
        }
    }
}
