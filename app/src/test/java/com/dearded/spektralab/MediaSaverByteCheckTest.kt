package com.dearded.spektralab

import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater

class MediaSaverByteCheckTest {
    @get:Rule val temp = TemporaryFolder()

    private fun buildRgb16Tiff(
        width: Int,
        height: Int,
        rowsPerStrip: Int = height,
        compression: Int = 8,
        bitsPerChannel: Int = 16,
        corruptStripPayload: ((ByteArray) -> ByteArray)? = null,
    ): ByteArray {
        val stripCount = (height + rowsPerStrip - 1) / rowsPerStrip
        val stripPayloads = ArrayList<ByteArray>(stripCount)
        for (s in 0 until stripCount) {
            val rows = minOf(rowsPerStrip, height - s * rowsPerStrip)
            val raw = ByteArray(rows * width * 3 * (bitsPerChannel / 8)) { ((it * 31 + s) and 0xFF).toByte() }
            val encoded = when (compression) {
                1 -> raw
                8, 32946 -> {
                    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
                    try {
                        deflater.setInput(raw)
                        deflater.finish()
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        while (!deflater.finished()) {
                            val n = deflater.deflate(buf)
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } finally {
                        deflater.end()
                    }
                }
                else -> raw
            }
            stripPayloads += if (s == 0 && corruptStripPayload != null) corruptStripPayload(encoded) else encoded
        }

        val out = ByteArrayOutputStream()
        fun writeLe16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun writeLe32(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
        }

        // Header: "II", 42, placeholder IFD offset patched after strips + extra arrays.
        out.write('I'.code); out.write('I'.code)
        writeLe16(42)
        writeLe32(0) // patched at the end

        val stripOffsets = IntArray(stripCount)
        val stripByteCounts = IntArray(stripCount)
        for (s in 0 until stripCount) {
            stripOffsets[s] = out.size()
            stripByteCounts[s] = stripPayloads[s].size
            out.write(stripPayloads[s])
        }
        if (out.size() % 2 != 0) out.write(0)

        val bpsOffset = out.size()
        repeat(3) { writeLe16(bitsPerChannel) }

        val offsetsOffset = if (stripCount > 1) {
            out.size().also { for (off in stripOffsets) writeLe32(off) }
        } else stripOffsets[0]

        val countsOffset = if (stripCount > 1) {
            out.size().also { for (cnt in stripByteCounts) writeLe32(cnt) }
        } else stripByteCounts[0]

        val ifdOffset = out.size()
        val entries = listOf(
            intArrayOf(256, 4, 1, width),
            intArrayOf(257, 4, 1, height),
            intArrayOf(258, 3, 3, bpsOffset),
            intArrayOf(259, 3, 1, compression),
            intArrayOf(262, 3, 1, 2),
            intArrayOf(273, 4, stripCount, offsetsOffset),
            intArrayOf(277, 3, 1, 3),
            intArrayOf(278, 4, 1, rowsPerStrip),
            intArrayOf(279, 4, stripCount, countsOffset),
        )
        writeLe16(entries.size)
        for (e in entries) {
            writeLe16(e[0])
            writeLe16(e[1])
            writeLe32(e[2])
            if (e[1] == 3 && e[2] == 1) {
                writeLe16(e[3])
                writeLe16(0)
            } else {
                writeLe32(e[3])
            }
        }
        writeLe32(0) // next IFD

        val bytes = out.toByteArray()
        ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(ifdOffset)
        return bytes
    }

    private fun buildMinimalJpeg(width: Int, height: Int, fillBytes: Boolean = false, includeEoi: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) // SOI
        if (fillBytes) out.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        // APP0 JFIF
        out.write(byteArrayOf(
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        ))
        // SOF0 (Baseline DCT, 1 component greyscale minimal valid frame header)
        out.write(byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
            ((height ushr 8) and 0xFF).toByte(), (height and 0xFF).toByte(),
            ((width ushr 8) and 0xFF).toByte(), (width and 0xFF).toByte(),
            0x01, 0x01, 0x11, 0x00,
        ))
        // SOS
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
        // Entropy-coded byte + EOI
        out.write(0x7F)
        if (includeEoi) out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(8 + payload.size)
        buf.put(type.toByteArray(Charsets.US_ASCII))
        buf.put(payload)
        return buf.array()
    }

    private fun buildMinimalHeif(brand: String, width: Int, height: Int): ByteArray {
        val ftypPayload = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            put(brand.toByteArray(Charsets.US_ASCII))
            putInt(0)
            put("mif1".toByteArray(Charsets.US_ASCII))
        }.array()
        val ispe = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version + flags
            putInt(width)
            putInt(height)
        }.array()
        val ipco = box("ipco", box("ispe", ispe))
        val iprp = box("iprp", ipco)
        val metaPayload = ByteBuffer.allocate(4 + iprp.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // FullBox version + flags
            put(iprp)
        }.array()
        val mdat = box("mdat", ByteArray(32) { 0x42 })
        return box("ftyp", ftypPayload) + box("meta", metaPayload) + mdat
    }

    @Test
    fun checkTiffAcceptsValidUncompressedAndDeflateRgb16AndRejectsCorruptVariants() {
        val validDeflate = temp.newFile("valid-deflate.tif").apply {
            writeBytes(buildRgb16Tiff(width = 16, height = 10, rowsPerStrip = 4, compression = 8))
        }
        MediaSaver.checkTiff(validDeflate)

        val validLegacyDeflate = temp.newFile("valid-32946.tif").apply {
            writeBytes(buildRgb16Tiff(width = 8, height = 6, rowsPerStrip = 6, compression = 32946))
        }
        MediaSaver.checkTiff(validLegacyDeflate)

        val validUncompressed = temp.newFile("valid-uncompressed.tif").apply {
            writeBytes(buildRgb16Tiff(width = 7, height = 5, rowsPerStrip = 2, compression = 1))
        }
        MediaSaver.checkTiff(validUncompressed)

        // Unpatched IFD offset = 0 (simulates process kill mid-write before IFD footer).
        val unpatched = temp.newFile("unpatched.tif").apply {
            val bytes = buildRgb16Tiff(8, 8)
            ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(0)
            writeBytes(bytes)
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkTiff(unpatched) }

        // 8-bit RGB instead of 16-bit RGB -> rejected.
        val eightBit = temp.newFile("rgb8.tif").apply {
            writeBytes(buildRgb16Tiff(8, 8, bitsPerChannel = 8))
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkTiff(eightBit) }

        // Corrupt zlib stream -> rejected.
        val corruptZlib = temp.newFile("corrupt-zlib.tif").apply {
            writeBytes(buildRgb16Tiff(8, 8, compression = 8) { encoded ->
                encoded.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
            })
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkTiff(corruptZlib) }

        // Strip inflating to 1 byte more than expected rows -> caught by spare-byte guard.
        val overInflating = temp.newFile("over-inflating.tif").apply {
            writeBytes(buildRgb16Tiff(4, 4, compression = 8) {
                val tooBig = ByteArray(4 * 4 * 6 + 6)
                val deflater = Deflater()
                deflater.setInput(tooBig); deflater.finish()
                val buf = ByteArray(256)
                val n = deflater.deflate(buf)
                deflater.end()
                buf.copyOf(n)
            })
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkTiff(overInflating) }

        // Truncated file -> rejected.
        val truncated = temp.newFile("truncated.tif").apply {
            val bytes = buildRgb16Tiff(8, 8)
            writeBytes(bytes.copyOf(bytes.size - 10))
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkTiff(truncated) }
    }

    @Test
    fun checkJpegVerifiesFrameDimensionsFillBytesAndTrailingEoi() {
        val valid = temp.newFile("valid.jpg").apply {
            writeBytes(buildMinimalJpeg(width = 320, height = 240, fillBytes = true, includeEoi = true))
        }
        MediaSaver.checkJpeg(valid, 320, 240)

        // Wrong dimensions -> rejected.
        assertThrows(EngineException::class.java) { MediaSaver.checkJpeg(valid, 321, 240) }
        assertThrows(EngineException::class.java) { MediaSaver.checkJpeg(valid, 320, 241) }

        // Cut-off file missing FF D9 EOI -> rejected.
        val noEoi = temp.newFile("no-eoi.jpg").apply {
            writeBytes(buildMinimalJpeg(width = 320, height = 240, includeEoi = false))
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkJpeg(noEoi, 320, 240) }

        // Corrupt SOI -> rejected.
        val badSoi = temp.newFile("bad-soi.jpg").apply {
            val bytes = buildMinimalJpeg(64, 64)
            bytes[1] = 0x00
            writeBytes(bytes)
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkJpeg(badSoi, 64, 64) }
    }

    @Test
    fun checkHeifVerifiesFtypBrandsBoxFramingAndDimensions() {
        for (brand in listOf("heic", "heix", "mif1")) {
            val valid = temp.newFile("valid-$brand.heic").apply {
                writeBytes(buildMinimalHeif(brand, width = 1024, height = 768))
            }
            MediaSaver.checkHeif(valid, 1024, 768)
            assertThrows(EngineException::class.java) { MediaSaver.checkHeif(valid, 1024, 769) }
        }

        // Unsupported ftyp major brand -> rejected.
        val mp4 = temp.newFile("not-heif.mp4").apply {
            writeBytes(buildMinimalHeif("mp41", 1024, 768))
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkHeif(mp4, 1024, 768) }

        // Truncated mdat box -> rejected.
        val truncatedBox = temp.newFile("truncated.heic").apply {
            val bytes = buildMinimalHeif("heic", 512, 512)
            writeBytes(bytes.copyOf(bytes.size - 5))
        }
        assertThrows(EngineException::class.java) { MediaSaver.checkHeif(truncatedBox, 512, 512) }

        // Tiny <16B file -> rejected.
        val tiny = temp.newFile("tiny.heic").apply { writeBytes(ByteArray(10)) }
        assertThrows(EngineException::class.java) { MediaSaver.checkHeif(tiny, 512, 512) }
    }
}
