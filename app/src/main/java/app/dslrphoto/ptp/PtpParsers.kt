package app.dslrphoto.ptp

/** Parser dataset PTP (little-endian). Murni Kotlin, bisa diuji di JVM. */
object PtpParsers {
    fun u16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    fun u32(b: ByteArray, o: Int): Long =
        (u16(b, o).toLong()) or (u16(b, o + 2).toLong() shl 16)

    fun parseU32Array(b: ByteArray): IntArray {
        if (b.size < 4) return IntArray(0)
        val declared = u32(b, 0)
        val count = minOf(declared, ((b.size - 4) / 4).toLong()).toInt()
        return IntArray(count) { u32(b, 4 + it * 4).toInt() }
    }

    /** String PTP: 1 byte jumlah karakter (termasuk null), lalu UTF-16LE. */
    fun parseString(b: ByteArray, offset: Int): Pair<String, Int> {
        if (offset >= b.size) return "" to offset
        val n = b[offset].toInt() and 0xFF
        if (n == 0) return "" to offset + 1
        val end = offset + 1 + n * 2
        if (end > b.size) throw PtpException("String PTP terpotong")
        val sb = StringBuilder()
        for (i in 0 until n - 1) sb.append(u16(b, offset + 1 + i * 2).toChar())
        return sb.toString() to end
    }

    fun parseObjectInfo(handle: Int, b: ByteArray): PhotoItem {
        if (b.size < 53) throw PtpException("ObjectInfo terlalu pendek")
        val format = u16(b, 4)
        val size = u32(b, 8)
        val (name, next) = parseString(b, 52)
        val (captured, _) = parseString(b, next)
        return PhotoItem(handle, name, size, formatDate(captured), format)
    }

    /** Array u16 PTP: u32 jumlah, lalu elemen u16. @return (isi, offset berikutnya) */
    fun parseU16Array(b: ByteArray, off: Int): Pair<IntArray, Int> {
        if (off < 0 || off + 4 > b.size) return IntArray(0) to b.size
        val declared = u32(b, off)
        val avail = ((b.size - off - 4) / 2).toLong()
        val count = minOf(declared, avail).toInt()
        val next = minOf(off.toLong() + 4 + declared * 2, b.size.toLong()).toInt()
        return IntArray(count) { u16(b, off + 4 + it * 2) } to next
    }

    /** Dataset DeviceInfo (operasi 0x1001). */
    fun parseDeviceInfo(b: ByteArray): DeviceInfo {
        if (b.size < 12) throw PtpException("DeviceInfo terlalu pendek")
        var o = 8 // StandardVersion(2) + VendorExtensionID(4) + VendorExtensionVersion(2)
        o = parseString(b, o).second + 2 // VendorExtensionDesc + FunctionalMode(2)
        val (ops, o2) = parseU16Array(b, o)
        val (_, o3) = parseU16Array(b, o2) // EventsSupported
        val (props, o4) = parseU16Array(b, o3)
        val (_, o5) = parseU16Array(b, o4) // CaptureFormats
        val (_, o6) = parseU16Array(b, o5) // ImageFormats
        val (manufacturer, o7) = parseString(b, o6)
        val (model, _) = parseString(b, o7)
        return DeviceInfo(manufacturer, model, ops.toSet(), props.toSet())
    }

    /** "20240131T120000" -> "2024-01-31 12:00" */
    fun formatDate(raw: String): String =
        if (raw.length >= 13 && raw[8] == 'T') {
            "${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)} " +
                "${raw.substring(9, 11)}:${raw.substring(11, 13)}"
        } else raw
}
