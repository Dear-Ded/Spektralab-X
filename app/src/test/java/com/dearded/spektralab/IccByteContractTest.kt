package com.dearded.spektralab

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IccByteContractTest {

    private data class TagRecord(val sig: String, val offset: Int, val size: Int)

    private fun parseAndVerifyIccStructure(bytes: ByteArray): Map<String, ByteBuffer> {
        assertTrue("ICC header must be >= 132 bytes", bytes.size >= 132)
        assertEquals("ICC profile size must be 4-byte aligned", 0, bytes.size % 4)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

        assertEquals("profile length field", bytes.size, buf.getInt(0))
        assertEquals("ICC v4.3 version", 0x04300000, buf.getInt(8))
        assertEquals("mntr", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals("RGB ", String(bytes, 16, 4, Charsets.US_ASCII))
        assertEquals("XYZ ", String(bytes, 20, 4, Charsets.US_ASCII))
        assertEquals("acsp", String(bytes, 36, 4, Charsets.US_ASCII))
        assertEquals("relative colorimetric intent", 1, buf.getInt(64))

        // D50 PCS illuminant XYZ in s15Fixed16Number: (0.9642, 1.0, 0.8249)
        assertEquals(0x0000f6d6, buf.getInt(68))
        assertEquals(0x00010000, buf.getInt(72))
        assertEquals(0x0000d32d, buf.getInt(76))

        val tagCount = buf.getInt(128)
        assertTrue(tagCount > 0)
        val tableEnd = 132 + tagCount * 12
        assertTrue(tableEnd <= bytes.size)

        val records = ArrayList<TagRecord>(tagCount)
        val map = LinkedHashMap<String, ByteBuffer>()
        for (i in 0 until tagCount) {
            val pos = 132 + i * 12
            val sig = String(bytes, pos, 4, Charsets.US_ASCII)
            val offset = buf.getInt(pos + 4)
            val size = buf.getInt(pos + 8)
            assertTrue("tag $sig offset $offset before tableEnd $tableEnd", offset >= tableEnd)
            assertEquals("tag $sig offset must be 4-byte aligned", 0, offset % 4)
            assertTrue("tag $sig size must be positive", size > 0)
            assertTrue("tag $sig exceeds profile bounds", offset + size <= bytes.size)
            val paddedEnd = (offset + size + 3) and -4
            for (pad in (offset + size) until paddedEnd) {
                assertEquals("non-zero alignment padding in $sig", 0, bytes[pad].toInt())
            }
            records += TagRecord(sig, offset, size)
            map[sig] = ByteBuffer.wrap(bytes, offset, size).slice().order(ByteOrder.BIG_ENDIAN)
        }
        val sorted = records.sortedBy { it.offset }
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val curr = sorted[i]
            val prevAlignedEnd = (prev.offset + prev.size + 3) and -4
            assertTrue("overlapping tags ${prev.sig} and ${curr.sig}", curr.offset >= prevAlignedEnd)
        }
        val last = sorted.last()
        assertEquals(bytes.size, (last.offset + last.size + 3) and -4)
        return map
    }

    private fun readXyz(tag: ByteBuffer): Triple<Int, Int, Int> {
        assertEquals(20, tag.remaining())
        val sig = ByteArray(4).also { tag.get(it) }
        assertEquals("XYZ ", String(sig, Charsets.US_ASCII))
        assertEquals(0, tag.int)
        return Triple(tag.int, tag.int, tag.int)
    }

    @Test
    fun proPhotoRgbProfileHonorsIccV4HeaderD50MatrixAndParametricToeCurve() {
        val bytes = IccProfile.generateProPhotoRgb()
        val tags = parseAndVerifyIccStructure(bytes)
        assertEquals(setOf("desc", "cprt", "wtpt", "rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC"), tags.keys)

        assertEquals(Triple(0x0000f6d6, 0x00010000, 0x0000d32d), readXyz(tags.getValue("wtpt").duplicate()))
        val r = readXyz(tags.getValue("rXYZ").duplicate())
        val g = readXyz(tags.getValue("gXYZ").duplicate())
        val b = readXyz(tags.getValue("bXYZ").duplicate())
        assertEquals(0.9642, (r.first + g.first + b.first) / 65536.0, 2e-4)
        assertEquals(1.0000, (r.second + g.second + b.second) / 65536.0, 2e-4)
        assertEquals(0.8252, (r.third + g.third + b.third) / 65536.0, 4e-4)

        for (trcName in listOf("rTRC", "gTRC", "bTRC")) {
            val trc = tags.getValue(trcName).duplicate()
            assertEquals(32, trc.remaining())
            val sig = ByteArray(4).also { trc.get(it) }
            assertEquals("para", String(sig, Charsets.US_ASCII))
            assertEquals(0, trc.int)
            assertEquals(3, trc.short.toInt()) // CIE 122-1966 / IEC 61966-2-1 parametric type 3
            assertEquals(0, trc.short.toInt())
            assertEquals(1.8, trc.int / 65536.0, 1e-4)
            assertEquals(1.0, trc.int / 65536.0, 1e-5)
            assertEquals(0.0, trc.int / 65536.0, 0.0)
            assertEquals(1.0 / 16.0, trc.int / 65536.0, 1e-5)
            assertEquals(1.0 / 32.0, trc.int / 65536.0, 1e-5)
        }
    }

    @Test
    fun adobeRgbProfileIncludesBradfordChadAndExact563Over256Gamma() {
        val bytes = IccProfile.generateAdobeRgb()
        val tags = parseAndVerifyIccStructure(bytes)
        assertTrue(tags.containsKey("chad"))
        assertEquals(Triple(0x0000f6d6, 0x00010000, 0x0000d32d), readXyz(tags.getValue("wtpt").duplicate()))

        val chad = tags.getValue("chad").duplicate()
        assertEquals(44, chad.remaining())
        val chadSig = ByteArray(4).also { chad.get(it) }
        assertEquals("sf32", String(chadSig, Charsets.US_ASCII))
        assertEquals(0, chad.int)
        val m = DoubleArray(9) { chad.int / 65536.0 }
        // Bradford D65 (0.95047, 1.0, 1.08883) -> D50 (~0.9642, 1.0, ~0.8249)
        val x50 = m[0] * 0.95047 + m[1] * 1.0 + m[2] * 1.08883
        val y50 = m[3] * 0.95047 + m[4] * 1.0 + m[5] * 1.08883
        val z50 = m[6] * 0.95047 + m[7] * 1.0 + m[8] * 1.08883
        assertEquals(0.9642, x50, 5e-4)
        assertEquals(1.0000, y50, 5e-4)
        assertEquals(0.8249, z50, 5e-4)

        for (trcName in listOf("rTRC", "gTRC", "bTRC")) {
            val trc = tags.getValue(trcName).duplicate()
            assertEquals(16, trc.remaining())
            val sig = ByteArray(4).also { trc.get(it) }
            assertEquals("para", String(sig, Charsets.US_ASCII))
            assertEquals(0, trc.int)
            assertEquals(0, trc.short.toInt())
            assertEquals(0, trc.short.toInt())
            // 563 / 256 * 65536 == 563 * 256 == 0x00023300 exact!
            assertEquals(0x00023300, trc.int)
        }
    }

    private fun buildApp2Jpeg(chunks: List<Triple<Int, Int, ByteArray>>, extraFillBytes: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        val iccTag = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
        for ((seq, count, payload) in chunks) {
            if (extraFillBytes) out.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
            out.write(0xFF)
            out.write(0xE2)
            val segLen = 2 + iccTag.size + 2 + payload.size
            out.write((segLen ushr 8) and 0xFF)
            out.write(segLen and 0xFF)
            out.write(iccTag)
            out.write(seq and 0xFF)
            out.write(count and 0xFF)
            out.write(payload)
        }
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    @Test
    fun iccFromJpegHandlesMultiChunkFillBytesAndRejectsIncompleteOrInvalidSequences() {
        val icc = IccProfile.generateAdobeRgb()
        val p1 = icc.copyOfRange(0, 200)
        val p2 = icc.copyOfRange(200, icc.size)

        // Out-of-order chunks + 0xFF fill bytes before markers reassemble cleanly.
        val validJpeg = buildApp2Jpeg(listOf(Triple(2, 2, p2), Triple(1, 2, p1)), extraFillBytes = true)
        val extracted = ProcessingQueue.Icc.iccFromJpeg(validJpeg)
        assertNotNull(extracted)
        assertArrayEquals(icc, extracted)

        // Missing chunk 2 of 2 -> rejected.
        assertNull(ProcessingQueue.Icc.iccFromJpeg(buildApp2Jpeg(listOf(Triple(1, 2, p1)))))
        // seq = 0 -> rejected.
        assertNull(ProcessingQueue.Icc.iccFromJpeg(buildApp2Jpeg(listOf(Triple(0, 1, icc)))))
        // seq > count -> rejected.
        assertNull(ProcessingQueue.Icc.iccFromJpeg(buildApp2Jpeg(listOf(Triple(3, 2, p1), Triple(1, 2, p2)))))
        // Duplicate seq -> rejected.
        assertNull(ProcessingQueue.Icc.iccFromJpeg(buildApp2Jpeg(listOf(Triple(1, 2, p1), Triple(1, 2, p2)))))
        // Disagreed total count -> rejected.
        assertNull(ProcessingQueue.Icc.iccFromJpeg(buildApp2Jpeg(listOf(Triple(1, 2, p1), Triple(2, 3, p2)))))
    }
}
