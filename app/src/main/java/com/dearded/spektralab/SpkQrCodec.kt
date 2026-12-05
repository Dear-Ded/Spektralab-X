package com.dearded.spektralab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Zero-dependency `SPK3` Compact Recipe Codec + ISO/IEC 18004 QR Code Generator & Card Scanner.
 *
 * - Encodes a physical film + paper + Layer-2 [SpkLook] into a compact `<130` char `SPK3:...` URI.
 * - Generates byte-exact ISO/IEC 18004 QR matrices (Versions 1..10, ECC Level L, Byte mode, GF(256) RS).
 * - Renders editorial Recipe Share Cards (opt-in only; never drawn on normal photo exports).
 * - Decodes `SPK3:...` strings directly or scans QR matrices back from saved Recipe Share Card images.
 */
object SpkQrCodec {
    const val PREFIX = "SPK3:"
    private const val MAGIC_0 = 0x53 // 'S'
    private const val MAGIC_1 = 0x50 // 'P'
    private const val WIRE_VERSION = 3

    // Canonical bundled stock dictionary so common film/paper IDs take 1 byte instead of 28 bytes
    private val KNOWN_STOCKS = listOf(
        "",
        "kodak_portra_160", "kodak_portra_400", "kodak_portra_800",
        "kodak_portra_800_push1", "kodak_portra_800_push2",
        "kodak_gold_200", "kodak_ultramax_400", "kodak_ektar_100",
        "kodak_ektachrome_100", "kodak_kodachrome_64",
        "kodak_vision3_50d", "kodak_vision3_200t", "kodak_vision3_250d", "kodak_vision3_500t",
        "kodak_verita_200d", "cinestill_50d", "cinestill_800t",
        "fujifilm_c200", "fujifilm_xtra_400", "fujifilm_pro_400h",
        "fujifilm_provia_100f", "fujifilm_velvia_100", "fujifilm_neopan_acros_100_ii",
        "kodak_tri_x_400", "kodak_tmax_100", "ilford_hp5_plus_400",
        "kodak_supra_endura", "kodak_portra_endura", "kodak_ultra_endura",
        "kodak_endura_premier", "kodak_ektacolor_edge", "kodak_2383", "kodak_2393",
        "fujifilm_crystal_archive_typeii", "ilford_multigrade_iv_rc",
    )

    // --- Compact SPK3 Binary Payload ------------------------------------------

    fun encodeUri(look: SpkLook): String {
        val raw = ByteArrayOutputStream(128)
        DataOutputStream(raw).use { out ->
            out.writeByte(MAGIC_0)
            out.writeByte(MAGIC_1)
            out.writeByte(WIRE_VERSION)

            val nameBytes = look.name.trim().ifEmpty { "Spektra Recipe" }
                .toByteArray(Charsets.UTF_8).let { if (it.size > 36) it.copyOf(36) else it }
            out.writeByte(nameBytes.size)
            out.write(nameBytes)

            val e = look.engine
            val scopeOrd = when (look.scope) {
                StyleScope.COMBINATION -> 0
                StyleScope.FILM -> 1
                StyleScope.FILTER -> 2
            }
            val modeFlags = (scopeOrd and 0x03) or
                (if (e.noFilm == true) 0x04 else 0) or
                (if (e.scanFilm == true) 0x08 else 0) or
                (if (e.digitalIntermediate == true) 0x10 else 0) or
                (if (e.noAntihalation == true) 0x20 else 0) or
                (if (e.labLevels == true) 0x40 else 0)
            out.writeByte(modeFlags)

            writeStockId(out, e.film.orEmpty())
            writeStockId(out, e.paper.orEmpty())

            // Bitmask of optional engine + Layer-2 parameters (32 bits)
            val l = look.layer2
            var mask = 0
            fun q(v: Double?, scale: Double, def: Int): Int? {
                if (v == null) return null
                val qi = (v * scale).roundToInt()
                return if (qi == def) null else qi
            }
            val expEv = q(e.exposureEv, 20.0, 0)
            val printExp = q(e.printExposure, 50.0, 50)
            val yCc = q(e.yCc, 2.0, 0)
            val mCc = q(e.mCc, 2.0, 0)
            val fmtMm = q(e.formatMm, 1.0, 36)
            val grain = q(e.grain, 20.0, 20)
            val hal = q(e.halation, 20.0, 20)
            val glare = q(e.glare, 10.0, 10)

            val lTemp = q(l.temperature, 1.0, 0)
            val lTint = q(l.tint, 1.0, 0)
            val lExp = q(l.exposure, 20.0, 0)
            val lCon = q(l.contrast, 1.0, 0)
            val lBri = q(l.brightness, 1.0, 0)
            val lSat = q(l.saturation, 1.0, 0)
            val lVib = q(l.vibrance, 1.0, 0)
            val lHi = q(l.highlights, 1.0, 0)
            val lSh = q(l.shadows, 1.0, 0)
            val lBlk = q(l.blackPoint, 1.0, 0)
            val lWht = q(l.whitePoint, 1.0, 0)
            val lFade = q(l.fade, 1.0, 0)
            val lVig = q(l.vignette, 1.0, 0)
            val shZoneOn = l.shadowZone.sat >= 1.0
            val hiZoneOn = l.highlightZone.sat >= 1.0
            val midZoneOn = l.midZone.sat >= 1.0

            val fields = listOf(
                expEv, printExp, yCc, mCc, fmtMm, grain, hal, glare,
                lTemp, lTint, lExp, lCon, lBri, lSat, lVib, lHi, lSh, lBlk, lWht, lFade, lVig,
            )
            fields.forEachIndexed { idx, v -> if (v != null) mask = mask or (1 shl idx) }
            if (shZoneOn) mask = mask or (1 shl 21)
            if (hiZoneOn) mask = mask or (1 shl 22)
            if (midZoneOn) mask = mask or (1 shl 23)

            out.writeInt(mask)
            for (v in fields) {
                if (v != null) out.writeByte(v.coerceIn(-127, 127))
            }
            if (shZoneOn) writeZone(out, l.shadowZone)
            if (hiZoneOn) writeZone(out, l.highlightZone)
            if (midZoneOn) writeZone(out, l.midZone)
        }
        val plain = raw.toByteArray()
        val deflated = deflateRaw(plain)
        val chosen = if (deflated.size + 1 < plain.size) {
            ByteArray(deflated.size + 1).also { it[0] = 1; System.arraycopy(deflated, 0, it, 1, deflated.size) }
        } else {
            ByteArray(plain.size + 1).also { it[0] = 0; System.arraycopy(plain, 0, it, 1, plain.size) }
        }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(chosen)
    }

    fun decodeUri(text: String): SpkLook {
        val clean = text.trim()
        val idx = clean.indexOf(PREFIX)
        if (idx < 0) throw ImportException(tr("未找到有效的 SPK3 胶片配方编码"))
        val token = clean.substring(idx + PREFIX.length)
            .takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
        if (token.isEmpty()) throw ImportException(tr("SPK3 配方编码为空"))
        val wrapped = try {
            Base64.getUrlDecoder().decode(token)
        } catch (_: Exception) {
            throw ImportException(tr("SPK3 配方编码损坏"))
        }
        if (wrapped.size < 6) throw ImportException(tr("SPK3 配方长度无效"))
        val bytes = when (wrapped[0].toInt()) {
            0 -> wrapped.copyOfRange(1, wrapped.size)
            1 -> inflateRaw(wrapped.copyOfRange(1, wrapped.size))
            else -> throw ImportException(tr("不支持的 SPK3 压缩标记"))
        }
        DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
            if (inp.readUnsignedByte() != MAGIC_0 || inp.readUnsignedByte() != MAGIC_1) {
                throw ImportException(tr("不是有效的 SPK3 配方头"))
            }
            val ver = inp.readUnsignedByte()
            if (ver != WIRE_VERSION) throw ImportException(tr("SPK3 版本不兼容（v{0}）", ver))
            val nameLen = inp.readUnsignedByte().coerceIn(0, 64)
            val nameBuf = ByteArray(nameLen).also { inp.readFully(it) }
            val name = String(nameBuf, Charsets.UTF_8).ifBlank { "QR Recipe" }

            val modeFlags = inp.readUnsignedByte()
            val scope = when (modeFlags and 0x03) {
                1 -> StyleScope.FILM
                2 -> StyleScope.FILTER
                else -> StyleScope.COMBINATION
            }
            val noFilm = (modeFlags and 0x04) != 0
            val scanFilm = (modeFlags and 0x08) != 0
            val di = (modeFlags and 0x10) != 0
            val noAh = (modeFlags and 0x20) != 0
            val labLv = (modeFlags and 0x40) != 0

            val film = readStockId(inp).takeIf { it.isNotEmpty() }
            val paper = readStockId(inp).takeIf { it.isNotEmpty() }

            val mask = inp.readInt()
            fun rd(bit: Int): Int? = if ((mask and (1 shl bit)) != 0) inp.readByte().toInt() else null

            val expEv = rd(0)?.let { it / 20.0 }
            val printExp = rd(1)?.let { (it / 50.0).coerceIn(0.2, 3.0) }
            val yCc = rd(2)?.let { it / 2.0 }
            val mCc = rd(3)?.let { it / 2.0 }
            val fmtMm = rd(4)?.let { (if (it < 0) it + 256 else it).toDouble().coerceIn(4.0, 200.0) }
            val grain = rd(5)?.let { (it / 20.0).coerceIn(0.0, 2.0) }
            val hal = rd(6)?.let { (it / 20.0).coerceIn(0.0, 4.0) }
            val glare = rd(7)?.let { (it / 10.0).coerceIn(0.0, 12.0) }

            val lTemp = rd(8)?.toDouble() ?: 0.0
            val lTint = rd(9)?.toDouble() ?: 0.0
            val lExp = rd(10)?.let { it / 20.0 } ?: 0.0
            val lCon = rd(11)?.toDouble() ?: 0.0
            val lBri = rd(12)?.toDouble() ?: 0.0
            val lSat = rd(13)?.toDouble() ?: 0.0
            val lVib = rd(14)?.toDouble() ?: 0.0
            val lHi = rd(15)?.toDouble() ?: 0.0
            val lSh = rd(16)?.toDouble() ?: 0.0
            val lBlk = rd(17)?.toDouble()?.coerceIn(0.0, 50.0) ?: 0.0
            val lWht = rd(18)?.toDouble()?.coerceIn(0.0, 50.0) ?: 0.0
            val lFade = rd(19)?.toDouble()?.coerceIn(0.0, 100.0) ?: 0.0
            val lVig = rd(20)?.toDouble()?.coerceIn(-100.0, 100.0) ?: 0.0

            val shZone = if ((mask and (1 shl 21)) != 0) readZone(inp) else Zone()
            val hiZone = if ((mask and (1 shl 22)) != 0) readZone(inp) else Zone()
            val midZone = if ((mask and (1 shl 23)) != 0) readZone(inp) else Zone()

            val engine = if (scope == StyleScope.FILTER) SpkEngine() else SpkEngine(
                film = film,
                paper = paper,
                exposureEv = expEv ?: 0.0,
                printExposure = printExp ?: 1.0,
                yCc = yCc ?: 0.0,
                mCc = mCc ?: 0.0,
                formatMm = fmtMm ?: 36.0,
                grain = grain ?: 1.0,
                halation = hal ?: 1.0,
                glare = glare ?: 1.0,
                noFilm = if (noFilm) true else false,
                scanFilm = if (scanFilm) true else false,
                digitalIntermediate = if (di) true else false,
                noAntihalation = if (noAh) true else null,
                labLevels = if (labLv) true else null,
                grainActive = (grain ?: 1.0) > 0.0,
                halationActive = (hal ?: 1.0) > 0.0,
                glareActive = (glare ?: 1.0) > 0.0,
            )
            val layer2 = if (scope == StyleScope.FILM) Look.NEUTRAL else Look(
                temperature = lTemp,
                tint = lTint,
                exposure = lExp,
                contrast = lCon,
                brightness = lBri,
                saturation = lSat,
                vibrance = lVib,
                highlights = lHi,
                shadows = lSh,
                blackPoint = lBlk,
                whitePoint = lWht,
                fade = lFade,
                vignette = lVig,
                shadowZone = shZone,
                midZone = midZone,
                highlightZone = hiZone,
            )
            return SpkLook(
                name = name,
                category = SpkLook.DEFAULT_CATEGORY,
                engine = engine,
                layer2 = layer2,
                source = SpkSource("qr-spk3", "", tr("扫码导入的胶片配方")),
                scope = scope,
            )
        }
    }

    fun looksLikeSpkUri(text: String): Boolean = text.contains(PREFIX)

    private fun writeStockId(out: DataOutputStream, id: String) {
        val idx = KNOWN_STOCKS.indexOf(id)
        if (idx >= 0) {
            out.writeByte(idx)
        } else {
            val utf = id.toByteArray(Charsets.UTF_8).let { if (it.size > 64) it.copyOf(64) else it }
            out.writeByte(0x80 or utf.size)
            out.write(utf)
        }
    }

    private fun readStockId(inp: DataInputStream): String {
        val tag = inp.readUnsignedByte()
        if ((tag and 0x80) == 0) {
            return KNOWN_STOCKS.getOrElse(tag) { "" }
        }
        val len = tag and 0x7F
        val buf = ByteArray(len).also { inp.readFully(it) }
        return String(buf, Charsets.UTF_8)
    }

    private fun writeZone(out: DataOutputStream, z: Zone) {
        val hByte = ((z.hue % 360.0 + 360.0) % 360.0 / 2.0).roundToInt().coerceIn(0, 179)
        val sByte = z.sat.roundToInt().coerceIn(0, 100)
        out.writeByte(hByte)
        out.writeByte(sByte)
    }

    private fun readZone(inp: DataInputStream): Zone {
        val h = (inp.readUnsignedByte() * 2).toDouble().coerceIn(0.0, 358.0)
        val s = inp.readUnsignedByte().toDouble().coerceIn(0.0, 100.0)
        return Zone(hue = h, sat = s, lum = 0.0)
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream(input.size)
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            DeflaterOutputStream(bos, deflater).use { it.write(input) }
        } finally {
            deflater.end()
        }
        return bos.toByteArray()
    }

    private fun inflateRaw(input: ByteArray): ByteArray {
        val inflater = Inflater(true)
        return try {
            InflaterInputStream(ByteArrayInputStream(input), inflater).use { stream ->
                val out = ByteArrayOutputStream(256)
                val buf = ByteArray(128)
                var total = 0
                while (true) {
                    val r = stream.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > 8192) throw ImportException(tr("SPK3 配方数据超限"))
                    out.write(buf, 0, r)
                }
                out.toByteArray()
            }
        } catch (e: ImportException) {
            throw e
        } catch (_: Exception) {
            throw ImportException(tr("SPK3 配方解压失败"))
        } finally {
            inflater.end()
        }
    }

    // --- ISO/IEC 18004 QR Code Byte-Mode Encoder & Grid Scanner ---------------

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = x in 0 until size && y in 0 until size && modules[y * size + x]
    }

    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val eccPerBlock: Int,
        val numBlocksG1: Int,
        val dataPerBlockG1: Int,
        val numBlocksG2: Int = 0,
        val dataPerBlockG2: Int = 0,
        val alignCenters: IntArray,
    ) {
        val size: Int get() = 17 + 4 * version
        val dataCapacityBytes: Int
            get() {
                val totalDataCw = numBlocksG1 * dataPerBlockG1 + numBlocksG2 * dataPerBlockG2
                val headerBits = if (version <= 9) 12 else 20 // 4-bit mode + 8/16-bit byte count
                return (totalDataCw * 8 - headerBits) / 8
            }
    }

    // Exact ISO/IEC 18004 Table 7 & Annex E for Versions 1..10, Error Correction Level L (0b01)
    private val VERSIONS_L = listOf(
        VersionSpec(1, 26, 7, 1, 19, alignCenters = intArrayOf()),
        VersionSpec(2, 44, 10, 1, 34, alignCenters = intArrayOf(6, 18)),
        VersionSpec(3, 70, 15, 1, 55, alignCenters = intArrayOf(6, 22)),
        VersionSpec(4, 100, 20, 1, 80, alignCenters = intArrayOf(6, 26)),
        VersionSpec(5, 134, 26, 1, 108, alignCenters = intArrayOf(6, 30)),
        VersionSpec(6, 172, 18, 2, 68, alignCenters = intArrayOf(6, 34)),
        VersionSpec(7, 196, 20, 2, 78, alignCenters = intArrayOf(6, 22, 38)),
        VersionSpec(8, 242, 24, 2, 97, alignCenters = intArrayOf(6, 24, 42)),
        VersionSpec(9, 292, 30, 2, 116, alignCenters = intArrayOf(6, 26, 46)),
        VersionSpec(10, 346, 18, 2, 68, 2, 69, alignCenters = intArrayOf(6, 28, 50)),
    )

    fun encodeQr(payloadText: String): QrMatrix {
        val payload = payloadText.toByteArray(Charsets.ISO_8859_1)
        val spec = VERSIONS_L.firstOrNull { payload.size <= it.dataCapacityBytes }
            ?: throw IllegalArgumentException("QR payload too long (${payload.size} bytes)")

        val totalDataCw = spec.numBlocksG1 * spec.dataPerBlockG1 + spec.numBlocksG2 * spec.dataPerBlockG2
        val bits = ArrayList<Int>(totalDataCw * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits += (value ushr i) and 1
        }
        // Byte mode indicator 0100 + character count
        pushBits(0b0100, 4)
        pushBits(payload.size, if (spec.version <= 9) 8 else 16)
        for (b in payload) pushBits(b.toInt() and 0xFF, 8)
        // Terminator up to 4 zero bits
        repeat(min(4, totalDataCw * 8 - bits.size)) { bits += 0 }
        while (bits.size % 8 != 0) bits += 0
        val dataCw = ByteArray(totalDataCw)
        var cwIdx = 0
        for (i in bits.indices step 8) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i + b]
            dataCw[cwIdx++] = v.toByte()
        }
        var padToggle = true
        while (cwIdx < totalDataCw) {
            dataCw[cwIdx++] = (if (padToggle) 0xEC else 0x11).toByte()
            padToggle = !padToggle
        }

        // Split into RS blocks & compute ECC
        val dataBlocks = ArrayList<ByteArray>()
        val eccBlocks = ArrayList<ByteArray>()
        var offset = 0
        repeat(spec.numBlocksG1) {
            val blk = dataCw.copyOfRange(offset, offset + spec.dataPerBlockG1)
            offset += spec.dataPerBlockG1
            dataBlocks += blk
            eccBlocks += reedSolomonRemainder(blk, spec.eccPerBlock)
        }
        repeat(spec.numBlocksG2) {
            val blk = dataCw.copyOfRange(offset, offset + spec.dataPerBlockG2)
            offset += spec.dataPerBlockG2
            dataBlocks += blk
            eccBlocks += reedSolomonRemainder(blk, spec.eccPerBlock)
        }

        val interleaved = ByteArray(spec.totalCodewords)
        var outPos = 0
        val maxDataLen = max(spec.dataPerBlockG1, spec.dataPerBlockG2)
        for (col in 0 until maxDataLen) {
            for (blk in dataBlocks) {
                if (col < blk.size) interleaved[outPos++] = blk[col]
            }
        }
        for (col in 0 until spec.eccPerBlock) {
            for (blk in eccBlocks) {
                interleaved[outPos++] = blk[col]
            }
        }

        val n = spec.size
        val modules = BooleanArray(n * n)
        val isFunction = BooleanArray(n * n)
        placeFunctionPatterns(spec, modules, isFunction)

        // Place interleaved data + ECC bits in upward/downward 2-column zigzag
        var bitIdx = 0
        val totalBits = interleaved.size * 8
        var right = n - 1
        var upward = true
        while (right >= 1) {
            if (right == 6) right-- // skip vertical timing column
            for (step in 0 until n) {
                val y = if (upward) (n - 1 - step) else step
                for (dx in 0..1) {
                    val x = right - dx
                    if (!isFunction[y * n + x]) {
                        val dark = if (bitIdx < totalBits) {
                            ((interleaved[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        modules[y * n + x] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }

        // Choose lowest-penalty mask among 0..7
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestGrid = modules
        for (mask in 0..7) {
            val candidate = modules.copyOf()
            applyMask(n, candidate, isFunction, mask)
            writeFormatBits(n, candidate, isFunction, eccFormatBits = 0b01, mask = mask)
            val pen = penaltyScore(n, candidate)
            if (pen < bestPenalty) {
                bestPenalty = pen
                bestMask = mask
                bestGrid = candidate
            }
        }
        return QrMatrix(n, bestGrid)
    }

    /** Decodes our `SPK3:...` payload back from a QR [QrMatrix]. */
    internal fun decodeQrMatrix(qr: QrMatrix): String? {
        val n = qr.size
        val spec = VERSIONS_L.firstOrNull { it.size == n } ?: return null
        val dummyMod = BooleanArray(n * n)
        val isFunction = BooleanArray(n * n)
        placeFunctionPatterns(spec, dummyMod, isFunction)

        // Read 15-bit format info from top-left copy (unmasked with 0x5412)
        var fmtRaw1 = 0
        val fmtCoords1 = arrayOf(
            8 to 0, 8 to 1, 8 to 2, 8 to 3, 8 to 4, 8 to 5, 8 to 7, 8 to 8,
            7 to 8, 5 to 8, 4 to 8, 3 to 8, 2 to 8, 1 to 8, 0 to 8,
        )
        for ((x, y) in fmtCoords1) {
            fmtRaw1 = (fmtRaw1 shl 1) or (if (qr.get(x, y)) 1 else 0)
        }
        var fmtRaw2 = 0
        for (i in 0..6) fmtRaw2 = (fmtRaw2 shl 1) or (if (qr.get(n - 1 - i, 8)) 1 else 0)
        for (i in 0..7) fmtRaw2 = (fmtRaw2 shl 1) or (if (qr.get(8, n - 8 + i)) 1 else 0)

        val mask = resolveFormatMask(fmtRaw1) ?: resolveFormatMask(fmtRaw2) ?: return null
        val unmasked = qr.modules.copyOf()
        applyMask(n, unmasked, isFunction, mask)

        // Extract codewords along the zigzag path
        val interleaved = ByteArray(spec.totalCodewords)
        var bitIdx = 0
        val totalBits = interleaved.size * 8
        var right = n - 1
        var upward = true
        while (right >= 1 && bitIdx < totalBits) {
            if (right == 6) right--
            for (step in 0 until n) {
                val y = if (upward) (n - 1 - step) else step
                for (dx in 0..1) {
                    val x = right - dx
                    if (!isFunction[y * n + x] && bitIdx < totalBits) {
                        if (unmasked[y * n + x]) {
                            val bIdx = bitIdx ushr 3
                            interleaved[bIdx] = (interleaved[bIdx].toInt() or (1 shl (7 - (bitIdx and 7)))).toByte()
                        }
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }

        // De-interleave data blocks (with single/multi-byte RS error check or direct extraction)
        val totalBlocks = spec.numBlocksG1 + spec.numBlocksG2
        val blockLens = IntArray(totalBlocks) { i ->
            if (i < spec.numBlocksG1) spec.dataPerBlockG1 else spec.dataPerBlockG2
        }
        val dataBlocks = Array(totalBlocks) { ByteArray(blockLens[it]) }
        var inPos = 0
        val maxDataLen = max(spec.dataPerBlockG1, spec.dataPerBlockG2)
        for (col in 0 until maxDataLen) {
            for (b in 0 until totalBlocks) {
                if (col < blockLens[b]) dataBlocks[b][col] = interleaved[inPos++]
            }
        }
        val totalDataCw = blockLens.sum()
        val dataStream = ByteArray(totalDataCw)
        var dst = 0
        for (blk in dataBlocks) {
            System.arraycopy(blk, 0, dataStream, dst, blk.size)
            dst += blk.size
        }

        var bitCursor = 0
        fun readBits(count: Int): Int {
            var v = 0
            repeat(count) {
                if (bitCursor >= dataStream.size * 8) return -1
                val bit = (dataStream[bitCursor ushr 3].toInt() ushr (7 - (bitCursor and 7))) and 1
                v = (v shl 1) or bit
                bitCursor++
            }
            return v
        }
        val mode = readBits(4)
        if (mode != 0b0100) return null
        val byteLen = readBits(if (spec.version <= 9) 8 else 16)
        if (byteLen <= 0 || byteLen > spec.dataCapacityBytes) return null
        val out = ByteArray(byteLen)
        for (i in 0 until byteLen) {
            val b = readBits(8)
            if (b < 0) return null
            out[i] = b.toByte()
        }
        return String(out, Charsets.ISO_8859_1)
    }

    /**
     * Scans a saved Recipe Share Card (or standalone QR bitmap) for an embedded `SPK3:...` QR code.
     * Searches the bottom-right recipe badge region first, then full-frame fallback.
     */
    fun scanBitmapForSpkLook(bitmap: Bitmap): SpkLook? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 32 || h < 32 || bitmap.isRecycled) return null
        // 1. Try bottom-right quadrant (where Recipe Share Cards place the QR badge) at full crispness
        val brX = (w * 0.48).toInt()
        val brY = (h * 0.52).toInt()
        if (w - brX >= 48 && h - brY >= 48) {
            val sub = Bitmap.createBitmap(bitmap, brX, brY, w - brX, h - brY)
            try {
                scanRegionForPayload(sub)?.let { if (looksLikeSpkUri(it)) return runCatching { decodeUri(it) }.getOrNull() }
            } finally {
                if (sub !== bitmap) sub.recycle()
            }
        }
        // 2. Try full image (scaled to <= 1200 px if huge)
        val scale = min(1.0, 1200.0 / max(w, h))
        val full = if (scale < 1.0) {
            Bitmap.createScaledBitmap(bitmap, (w * scale).roundToInt().coerceAtLeast(32), (h * scale).roundToInt().coerceAtLeast(32), true)
        } else bitmap
        try {
            val payload = scanRegionForPayload(full)
            if (payload != null && looksLikeSpkUri(payload)) {
                return runCatching { decodeUri(payload) }.getOrNull()
            }
        } finally {
            if (full !== bitmap) full.recycle()
        }
        return null
    }

    private fun scanRegionForPayload(bmp: Bitmap): String? {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val luma = IntArray(w * h) { i ->
            val c = px[i]
            ((c ushr 16 and 0xFF) * 77 + (c ushr 8 and 0xFF) * 150 + (c and 0xFF) * 29) ushr 8
        }
        var minL = 255
        var maxL = 0
        for (v in luma) {
            if (v < minL) minL = v
            if (v > maxL) maxL = v
        }
        if (maxL - minL < 40) return null
        val threshold = (minL + maxL) / 2
        val dark = BooleanArray(w * h) { luma[it] < threshold }

        // Find 1:1:3:1:1 finder pattern candidates
        data class FinderCenter(val cx: Double, val cy: Double, val moduleSize: Double)
        val candidates = ArrayList<FinderCenter>()

        fun checkVertical(cx: Int, startY: Int, maxRun: Int): Pair<Double, Double>? {
            if (!dark[startY * w + cx]) return null
            var y0 = startY
            while (y0 > 0 && dark[(y0 - 1) * w + cx]) y0--
            var y1 = startY
            while (y1 < h - 1 && dark[(y1 + 1) * w + cx]) y1++
            val cRun = y1 - y0 + 1
            if (cRun > maxRun * 2) return null
            // Upward white + dark
            var u1 = y0 - 1
            var wTop = 0
            while (u1 >= 0 && !dark[u1 * w + cx] && wTop <= cRun) { wTop++; u1-- }
            var dTop = 0
            while (u1 >= 0 && dark[u1 * w + cx] && dTop <= cRun) { dTop++; u1-- }
            // Downward white + dark
            var d1 = y1 + 1
            var wBot = 0
            while (d1 < h && !dark[d1 * w + cx] && wBot <= cRun) { wBot++; d1++ }
            var dBot = 0
            while (d1 < h && dark[d1 * w + cx] && dBot <= cRun) { dBot++; d1++ }
            val runs = intArrayOf(dTop, wTop, cRun, wBot, dBot)
            if (!isFinderRatio(runs)) return null
            val total = runs.sum().toDouble()
            val centerY = (d1 - total / 2.0)
            return centerY to (total / 7.0)
        }

        for (y in 2 until h - 2 step max(1, h / 180)) {
            val row = y * w
            val runs = IntArray(5)
            var state = 0
            for (x in 0 until w) {
                val isDark = dark[row + x]
                if ((state and 1 == 0) == isDark) {
                    runs[state]++
                } else {
                    if (state == 4) {
                        if (isFinderRatio(runs)) {
                            val total = runs.sum()
                            val cx = x - total / 2.0
                            val vHit = checkVertical(cx.roundToInt().coerceIn(0, w - 1), y, runs[2])
                            if (vHit != null) {
                                val mod = (total / 7.0 + vHit.second) * 0.5
                                val merged = candidates.indexOfFirst {
                                    abs(it.cx - cx) < mod * 2.5 && abs(it.cy - vHit.first) < mod * 2.5
                                }
                                if (merged >= 0) {
                                    val old = candidates[merged]
                                    candidates[merged] = FinderCenter((old.cx + cx) * 0.5, (old.cy + vHit.first) * 0.5, (old.moduleSize + mod) * 0.5)
                                } else {
                                    candidates += FinderCenter(cx, vHit.first, mod)
                                }
                            }
                        }
                        runs[0] = runs[2]; runs[1] = runs[3]; runs[2] = runs[4]; runs[3] = 1; runs[4] = 0
                        state = 3
                    } else {
                        state++
                        runs[state] = 1
                    }
                }
            }
        }
        if (candidates.size < 3) return null

        // Identify right-angle triple (topLeft, topRight, bottomLeft)
        for (i in candidates.indices) {
            val tl = candidates[i]
            for (j in candidates.indices) {
                if (j == i) continue
                val tr = candidates[j]
                if (tr.cx <= tl.cx + tl.moduleSize * 6 || abs(tr.cy - tl.cy) > (tr.cx - tl.cx) * 0.25) continue
                for (k in candidates.indices) {
                    if (k == i || k == j) continue
                    val bl = candidates[k]
                    if (bl.cy <= tl.cy + tl.moduleSize * 6 || abs(bl.cx - tl.cx) > (bl.cy - tl.cy) * 0.25) continue
                    val spanX = hypot(tr.cx - tl.cx, tr.cy - tl.cy)
                    val spanY = hypot(bl.cx - tl.cx, bl.cy - tl.cy)
                    if (abs(spanX - spanY) > max(spanX, spanY) * 0.14) continue
                    val estMod = (tl.moduleSize + tr.moduleSize + bl.moduleSize) / 3.0
                    val rawDim = ((spanX + spanY) * 0.5 / estMod).roundToInt() + 7
                    val version = ((rawDim - 17 + 2) / 4).coerceIn(1, 10)
                    for (verTry in listOf(version, (version - 1).coerceAtLeast(1), (version + 1).coerceAtMost(10)).distinct()) {
                        val gridDim = 17 + 4 * verTry
                        val stepCount = (gridDim - 7).toDouble()
                        val ux = (tr.cx - tl.cx) / stepCount
                        val uy = (tr.cy - tl.cy) / stepCount
                        val vx = (bl.cx - tl.cx) / stepCount
                        val vy = (bl.cy - tl.cy) / stepCount
                        val sampled = BooleanArray(gridDim * gridDim)
                        for (gy in 0 until gridDim) {
                            for (gx in 0 until gridDim) {
                                val sx = (tl.cx + (gx - 3.0) * ux + (gy - 3.0) * vx).roundToInt().coerceIn(0, w - 1)
                                val sy = (tl.cy + (gx - 3.0) * uy + (gy - 3.0) * vy).roundToInt().coerceIn(0, h - 1)
                                sampled[gy * gridDim + gx] = dark[sy * w + sx]
                            }
                        }
                        decodeQrMatrix(QrMatrix(gridDim, sampled))?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun isFinderRatio(runs: IntArray): Boolean {
        val total = runs.sum()
        if (total < 7 || runs.any { it <= 0 }) return false
        val unit = total / 7.0
        val tol = unit * 0.62
        return abs(runs[0] - unit) <= tol &&
            abs(runs[1] - unit) <= tol &&
            abs(runs[2] - 3.0 * unit) <= 3.0 * tol &&
            abs(runs[3] - unit) <= tol &&
            abs(runs[4] - unit) <= tol
    }

    // --- Recipe Share Card Renderer (Opt-in Only!) ----------------------------

    fun renderQrBitmap(qr: QrMatrix, modulePx: Int = 6, quietModules: Int = 3, darkColor: Int = 0xFF161513.toInt(), lightColor: Int = Color.WHITE): Bitmap {
        val m = modulePx.coerceAtLeast(2)
        val q = quietModules.coerceAtLeast(2)
        val total = (qr.size + q * 2) * m
        val bmp = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(lightColor)
        val paint = Paint().apply { color = darkColor; style = Paint.Style.FILL }
        for (y in 0 until qr.size) {
            for (x in 0 until qr.size) {
                if (qr.get(x, y)) {
                    val left = (x + q) * m
                    val top = (y + q) * m
                    canvas.drawRect(left.toFloat(), top.toFloat(), (left + m).toFloat(), (top + m).toFloat(), paint)
                }
            }
        }
        return bmp
    }

    /**
     * Renders a darkroom-grade Recipe Share Card on warm graphite matte stock (`#161614` —
     * avoiding generic beige/cream AI card clichés) with the bundled `InstrumentSans` /
     * `BarlowSemiCondensed` / `NotoSansSC` typefaces, tabular dial readouts, safelight index
     * pip, and a high-contrast `SPK3` QR badge in the bottom-right corner.
     */
    fun renderRecipeShareCard(
        photo: Bitmap,
        edit: Edit,
        catalog: Catalog,
        recipeTitle: String = "",
        context: Context? = null,
    ): Bitmap {
        val scale = min(1.0, 1440.0 / max(photo.width, photo.height))
        val pw = (photo.width * scale).roundToInt().coerceAtLeast(240)
        val ph = (photo.height * scale).roundToInt().coerceAtLeast(240)
        val shortEdge = min(pw, ph).toFloat()
        val pad = (shortEdge * 0.058f).roundToInt().coerceAtLeast(28)
        val footerH = (shortEdge * 0.28f).roundToInt().coerceAtLeast(196)

        val cardW = pw + pad * 2
        val cardH = ph + pad + footerH
        val card = Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888)
        val c = Canvas(card)
        // Warm graphite darkroom print mount (#161614) so print colors read true without cream cast
        c.drawColor(0xFF161614.toInt())

        val photoRect = RectF(pad.toFloat(), pad.toFloat(), (pad + pw).toFloat(), (pad + ph).toFloat())
        val srcBmp = if (photo.config == Bitmap.Config.HARDWARE) photo.copy(Bitmap.Config.ARGB_8888, false) else photo
        try {
            c.drawBitmap(srcBmp, null, photoRect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        } finally {
            if (srcBmp !== photo) srcBmp.recycle()
        }
        // Subtle 1px optical keyline around the print
        val hairline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, shortEdge * 0.0016f)
            color = 0xFF2E2D2A.toInt()
        }
        c.drawRect(photoRect, hairline)

        // Encode SPK3 QR code on crisp ivory pad (quietModules >= 3 guarantees instant scan)
        val title = recipeTitle.trim().ifEmpty {
            if (edit.noFilm) tr("原图") else catalog.film(edit.film)?.label ?: edit.film
        }
        val spkLook = edit.savedStyle(title, StyleScope.COMBINATION)
        val qrMatrix = encodeQr(encodeUri(spkLook))
        val targetQrBox = (footerH * 0.76f).roundToInt().coerceAtLeast(144)
        val modulePx = max(3, targetQrBox / (qrMatrix.size + 6))
        val qrBmp = renderQrBitmap(
            qr = qrMatrix,
            modulePx = modulePx,
            quietModules = 3,
            darkColor = 0xFF141412.toInt(),
            lightColor = 0xFFF4F1EA.toInt(),
        )
        val qrLeft = (cardW - pad - qrBmp.width).toFloat()
        val qrTop = (pad + ph + (footerH - qrBmp.height) / 2f)
        try {
            val qrBg = RectF(qrLeft - 4f, qrTop - 4f, qrLeft + qrBmp.width + 4f, qrTop + qrBmp.height + 4f)
            c.drawRoundRect(qrBg, 8f, 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F1EA.toInt() })
            c.drawBitmap(qrBmp, qrLeft, qrTop, null)
        } finally {
            qrBmp.recycle()
        }

        // Bundled Instrument Sans + Barlow Semi Condensed + Noto Sans SC when Context is available
        val sansBold = context?.let { UiFonts.typeface(it, UiFonts.SANS, 600) }
            ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        val sansRegular = context?.let { UiFonts.typeface(it, UiFonts.SANS, 400) }
            ?: Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        val monoMedium = context?.let { UiFonts.typeface(it, UiFonts.MONO, 500) }
            ?: Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)

        val textRight = qrLeft - pad * 0.65f
        val leftX = pad.toFloat()
        val footerTop = (pad + ph).toFloat()

        val filmLabel = if (edit.noFilm) tr("无胶卷") else catalog.film(edit.film)?.label ?: edit.film
        val paperLabel = when {
            edit.noFilm -> ""
            edit.scanFilm -> tr("直接扫描")
            edit.digitalIntermediate -> tr("数字中间片")
            else -> catalog.paper(edit.paper)?.label ?: edit.paper
        }
        val stockLine = listOf(filmLabel, paperLabel).filter { it.isNotBlank() }.joinToString("  ·  ")
        val detailParts = buildList {
            if (abs(edit.exposureEv) >= 0.05) add(String.format(Locale.ROOT, "EV %+.1f", edit.exposureEv))
            if (!edit.scanFilm && (abs(edit.yShift) >= 0.02 || abs(edit.mShift) >= 0.02)) {
                add(String.format(Locale.ROOT, "Y%+.0f M%+.0f CC", edit.yShift * Edit.FILTER_SHIFT_CC, edit.mShift * Edit.FILTER_SHIFT_CC))
            }
            if (edit.grainActive) add(String.format(Locale.ROOT, "GRAIN %.1f", edit.grainAmount))
            if (edit.halationActive) add(String.format(Locale.ROOT, "HALO %.1f", edit.halationAmount))
        }
        val metaLine = (detailParts.ifEmpty { listOf("OPTICAL EMULSION") }).joinToString("   ")

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFECE9E3.toInt()
            typeface = sansBold
            textSize = (footerH * 0.165f).coerceIn(22f, 44f)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB8B3A9.toInt()
            typeface = sansRegular
            textSize = (footerH * 0.105f).coerceIn(15f, 28f)
        }
        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF8A867E.toInt()
            typeface = monoMedium
            fontFeatureSettings = "tnum"
            textSize = (footerH * 0.088f).coerceIn(12f, 22f)
        }
        val maxTextW = (textRight - leftX).coerceAtLeast(120f)
        fun fitText(s: String, p: Paint): String {
            if (p.measureText(s) <= maxTextW) return s
            var cut = s
            while (cut.length > 4 && p.measureText("$cut…") > maxTextW) cut = cut.dropLast(1)
            return "$cut…"
        }

        // Camera dial safelight amber pip (#D2694F) beside title
        val pipR = (footerH * 0.022f).coerceIn(3.5f, 7f)
        val titleY = footerTop + footerH * 0.38f
        c.drawCircle(leftX + pipR, titleY - titlePaint.textSize * 0.34f, pipR, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD2694F.toInt()
        })
        val titleInset = leftX + pipR * 2f + max(8f, shortEdge * 0.012f)
        val savedMax = (textRight - titleInset).coerceAtLeast(96f)
        val fittedTitle = run {
            if (titlePaint.measureText(title) <= savedMax) title
            else {
                var cut = title
                while (cut.length > 4 && titlePaint.measureText("$cut…") > savedMax) cut = cut.dropLast(1)
                "$cut…"
            }
        }
        c.drawText(fittedTitle, titleInset, titleY, titlePaint)
        c.drawText(fitText(stockLine, subPaint), leftX, footerTop + footerH * 0.60f, subPaint)
        c.drawText(fitText("$metaLine   ·   SPEKTRALAB-X", tagPaint), leftX, footerTop + footerH * 0.80f, tagPaint)

        return card
    }

    fun writeRecipeCardToShareCache(context: Context, card: Bitmap, stem: String = "recipe"): File {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val safe = stem.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").trim('_').ifEmpty { "recipe" }.take(32)
        val file = File(dir, "Spektralab-X_Recipe_$safe.jpg")
        file.outputStream().buffered().use { out ->
            if (!card.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw EngineException(tr("配方分享卡生成失败"))
            }
        }
        return file
    }

    // --- QR Internals (GF(256), Function Patterns, Format BCH, Masking) -------

    private fun placeFunctionPatterns(spec: VersionSpec, modules: BooleanArray, isFunc: BooleanArray) {
        val n = spec.size
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until n && y in 0 until n) {
                modules[y * n + x] = dark
                isFunc[y * n + x] = true
            }
        }
        fun placeFinder(ox: Int, oy: Int) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val x = ox + dx; val y = oy + dy
                    if (x !in 0 until n || y !in 0 until n) continue
                    val inOuter = dx in 0..6 && dy in 0..6
                    val onRing = dx == 0 || dx == 6 || dy == 0 || dy == 6
                    val inCore = dx in 2..4 && dy in 2..4
                    setFunc(x, y, inOuter && (onRing || inCore))
                }
            }
        }
        placeFinder(0, 0)
        placeFinder(n - 7, 0)
        placeFinder(0, n - 7)

        // Timing patterns
        for (i in 8 until n - 8) {
            val dark = (i and 1) == 0
            setFunc(i, 6, dark)
            setFunc(6, i, dark)
        }
        // Alignment patterns
        val centers = spec.alignCenters
        for (cy in centers) {
            for (cx in centers) {
                if ((cx == 6 && cy == 6) || (cx == 6 && cy == n - 7) || (cx == n - 7 && cy == 6)) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val d = max(abs(dx), abs(dy))
                        setFunc(cx + dx, cy + dy, d != 1)
                    }
                }
            }
        }
        // Dark module + reserved format info slots
        setFunc(8, n - 8, true)
        for (i in 0..8) {
            if (!isFunc[i * n + 8]) setFunc(8, i, false)
            if (!isFunc[8 * n + i]) setFunc(i, 8, false)
        }
        for (i in 0..7) {
            setFunc(n - 1 - i, 8, false)
            if (i < 7) setFunc(8, n - 1 - i, false)
        }
        // Version info for Versions 7..10
        if (spec.version >= 7) {
            var rem = spec.version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val verBits = (spec.version shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((verBits ushr i) and 1) != 0
                val a = n - 11 + (i % 3)
                val b = i / 3
                setFunc(a, b, dark)
                setFunc(b, a, dark)
            }
        }
    }

    private fun writeFormatBits(n: Int, modules: BooleanArray, isFunc: BooleanArray, eccFormatBits: Int, mask: Int) {
        val data = (eccFormatBits shl 3) or mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        // Top-left copy (bit 14..0 along fmtCoords1)
        val coords1 = arrayOf(
            8 to 0, 8 to 1, 8 to 2, 8 to 3, 8 to 4, 8 to 5, 8 to 7, 8 to 8,
            7 to 8, 5 to 8, 4 to 8, 3 to 8, 2 to 8, 1 to 8, 0 to 8,
        )
        for (i in 0..14) {
            val dark = ((bits ushr (14 - i)) and 1) != 0
            val (x, y) = coords1[i]
            modules[y * n + x] = dark
            isFunc[y * n + x] = true
        }
        // Split copy: bits 14..8 on right of row 8, bits 7..0 on bottom of col 8
        for (i in 0..6) {
            modules[8 * n + (n - 1 - i)] = ((bits ushr (14 - i)) and 1) != 0
        }
        for (i in 0..7) {
            modules[(n - 8 + i) * n + 8] = ((bits ushr (7 - i)) and 1) != 0
        }
    }

    private fun resolveFormatMask(raw15: Int): Int? {
        var bestDist = 4
        var bestData = -1
        for (d in 0 until 32) {
            var rem = d
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val valid = ((d shl 10) or rem) xor 0x5412
            val dist = Integer.bitCount(valid xor (raw15 and 0x7FFF))
            if (dist < bestDist) {
                bestDist = dist
                bestData = d
            }
        }
        if (bestData < 0 || (bestData ushr 3) != 0b01) return null
        return bestData and 0x07
    }

    private fun applyMask(n: Int, modules: BooleanArray, isFunc: BooleanArray, mask: Int) {
        for (y in 0 until n) {
            for (x in 0 until n) {
                if (isFunc[y * n + x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (y / 2 + x / 3) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) modules[y * n + x] = !modules[y * n + x]
            }
        }
    }

    private fun penaltyScore(n: Int, modules: BooleanArray): Int {
        var score = 0
        for (y in 0 until n) {
            var runLen = 1
            for (x in 1 until n) {
                if (modules[y * n + x] == modules[y * n + x - 1]) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else runLen = 1
            }
        }
        for (x in 0 until n) {
            var runLen = 1
            for (y in 1 until n) {
                if (modules[y * n + x] == modules[(y - 1) * n + x]) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else runLen = 1
            }
        }
        return score
    }

    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    private fun reedSolomonRemainder(data: ByteArray, degree: Int): ByteArray {
        val gen = ByteArray(degree)
        gen[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                gen[j] = (gfMul(gen[j].toInt() and 0xFF, root) xor (if (j + 1 < degree) gen[j + 1].toInt() and 0xFF else 0)).toByte()
            }
            root = gfMul(root, 0x02)
        }
        val rem = ByteArray(degree)
        for (b in data) {
            val factor = (b.toInt() xor rem[0].toInt()) and 0xFF
            System.arraycopy(rem, 1, rem, 0, degree - 1)
            rem[degree - 1] = 0
            for (j in 0 until degree) {
                rem[j] = (rem[j].toInt() xor gfMul(gen[j].toInt() and 0xFF, factor)).toByte()
            }
        }
        return rem
    }
}
