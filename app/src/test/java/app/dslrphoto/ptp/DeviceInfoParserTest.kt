package app.dslrphoto.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DeviceInfoParserTest {
    private fun str(s: String): ByteArray {
        if (s.isEmpty()) return byteArrayOf(0)
        val bb = ByteBuffer.allocate(1 + (s.length + 1) * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.put((s.length + 1).toByte())
        s.forEach { bb.putShort(it.code.toShort()) }
        bb.putShort(0)
        return bb.array()
    }

    private fun arr16(vararg v: Int): ByteArray {
        val bb = ByteBuffer.allocate(4 + v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(v.size)
        v.forEach { bb.putShort(it.toShort()) }
        return bb.array()
    }

    @Test fun parsesModelAndOperations() {
        val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        head.putShort(100).putInt(0xA).putShort(100)
        val mode = byteArrayOf(0, 0)
        val data = head.array() + str("Nikon") + mode +
            arr16(0x1001, 0x9201, 0x9203) + arr16() + arr16(0xD1A4) + arr16() + arr16() +
            str("Nikon Corporation") + str("D3100")

        val info = PtpParsers.parseDeviceInfo(data)
        assertEquals("Nikon Corporation", info.manufacturer)
        assertEquals("D3100", info.model)
        assertTrue(0x9201 in info.operations)
        assertTrue(0x9203 in info.operations)
        assertFalse(0x90C8 in info.operations)
        assertTrue(0xD1A4 in info.properties)
    }

    @Test fun truncatedArrayIsSafe() {
        val bb = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(50).putShort(0x1001)
        val (items, _) = PtpParsers.parseU16Array(bb.array(), 0)
        assertEquals(listOf(0x1001), items.toList())
    }
}
