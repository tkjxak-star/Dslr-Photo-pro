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

    /** "20240131T120000" -> "2024-01-31 12:00" */
    fun formatDate(raw: String): String =
        if (raw.length >= 13 && raw[8] == 'T') {
            "${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)} " +
                "${raw.substring(9, 11)}:${raw.substring(11, 13)}"
        } else raw
}
