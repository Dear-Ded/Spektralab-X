package com.dearded.spektralab

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry, physical film-format scaling, and raised-cosine partition-of-unity
 * blending invariants mirroring `app/src/main/cpp/tiled_render.cpp`.
 */
internal object TiledRenderMath {
    data class TileSpan(
        val start: Int,
        val len: Int,
        val leftOverlap: Int,
        val rightOverlap: Int,
    )

    fun makeTileSpans(total: Int, tileSize: Int = 1920, overlap: Int = 128): List<TileSpan> {
        if (total <= 0) return emptyList()
        if (total <= tileSize || overlap <= 0 || overlap >= tileSize) {
            return listOf(TileSpan(0, total, 0, 0))
        }
        val step = tileSize - overlap
        val out = ArrayList<TileSpan>()
        var pos = 0
        while (pos < total) {
            var len = min(tileSize, total - pos)
            if (pos + len < total && total - pos <= tileSize + overlap) {
                len = total - pos
            }
            val first = out.isEmpty()
            val last = pos + len >= total
            out += TileSpan(
                start = pos,
                len = len,
                leftOverlap = if (first) 0 else overlap,
                rightOverlap = if (last) 0 else overlap,
            )
            if (last) break
            pos += step
        }
        return out
    }

    fun cosineRampIn(index: Int, overlap: Int): Double {
        if (overlap <= 0) return 1.0
        val t = ((index + 0.5) / overlap.toDouble()).coerceIn(0.0, 1.0)
        return 0.5 - 0.5 * cos(Math.PI * t)
    }

    fun tileWeight1D(localIndex: Int, span: TileSpan): Double {
        if (span.leftOverlap > 0 && localIndex < span.leftOverlap) {
            return cosineRampIn(localIndex, span.leftOverlap)
        }
        if (span.rightOverlap > 0 && localIndex >= span.len - span.rightOverlap) {
            val k = localIndex - (span.len - span.rightOverlap)
            return 1.0 - cosineRampIn(k, span.rightOverlap)
        }
        return 1.0
    }

    /**
     * Scales `film_format_mm` proportionally to `tileLongEdge / fullSourceLongEdge`
     * so `pixel_size_um = film_format_mm * 1000 / long_edge` is invariant between
     * full-frame and sub-frame tile / 1:1 Loupe renders.
     */
    fun scaledFilmFormatMm(userFormatMm: Double, fullSourceLongEdge: Int, tileLongEdge: Int): Double {
        val clampedUser = userFormatMm.coerceIn(4.0, 200.0)
        val scale = max(1, tileLongEdge).toDouble() / max(1, fullSourceLongEdge).toDouble()
        return (clampedUser * scale).coerceIn(4.0, 200.0)
    }

    /** Minimum ROI edge (clamped to `[256, 1792]`) keeping `scaledFilmFormatMm >= 4.0`. */
    fun effectiveRoiEdge(requestedEdge: Int, userFormatMm: Double, fullSourceLongEdge: Int): Int {
        val fmt = userFormatMm.coerceIn(4.0, 200.0)
        val minForFormat = ceil(4.0 / fmt * max(1, fullSourceLongEdge).toDouble()).toInt()
        return max(requestedEdge, minForFormat).coerceIn(256, 1792)
    }
}
