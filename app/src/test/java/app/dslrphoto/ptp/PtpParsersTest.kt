package app.dslrphoto.ptp

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpParsersTest {
    private fun ptpString(s: String): ByteArray {
        if (s.isEmpty()) return byteArrayOf(0)
        val bb = ByteBuffer.allocate(1 + (s.length + 1) * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.put((s.length + 1).toByte())
        s.forEach { bb.putShort(it.code.toShort()) }
        bb.putShort(0)
        return bb.array()
    }

    private fun objectInfo(format: Int, size: Int, name: String, date: String): ByteArray {
        val head = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
        head.putInt(0x10001)          // storage
        head.putShort(format.toShort())
        head.putShort(0)              // protection
        head.putInt(size)
        return head.array() + ptpString(name) + ptpString(date) + ptpString("") + ptpString("")
    }

    @Test fun parsesHandleArray() {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(3).putInt(10).putInt(20).putInt(30)
        assertEquals(listOf(10, 20, 30), PtpParsers.parseU32Array(bb.array()).toList())
    }

    @Test fun handleArrayTruncatedIsSafe() {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(99).putInt(7)
        assertEquals(listOf(7), PtpParsers.parseU32Array(bb.array()).toList())
    }

    @Test fun parsesObjectInfo() {
        val item = PtpParsers.parseObjectInfo(5, objectInfo(0x3801, 4_000_000, "DSC_0042.NEF", "20240131T120500"))
        assertEquals("DSC_0042.NEF", item.name)
        assertEquals(4_000_000L, item.size)
        assertEquals("2024-01-31 12:05", item.date)
        assertEquals(PhotoType.RAW, item.type)
    }

    @Test fun largeSizeIsUnsigned() {
        val item = PtpParsers.parseObjectInfo(1, objectInfo(0x3801, -1, "A.JPG", ""))
        assertEquals(0xFFFFFFFFL, item.size)
    }
}
