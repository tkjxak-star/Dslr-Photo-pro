package app.dslrphoto.ptp

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream

/** Operasi tingkat tinggi di atas [PtpConnection]. */
class PtpCamera(private val c: PtpConnection) : Closeable {

    fun openSession() {
        var r = c.transact(Ptp.OP_OPEN_SESSION, intArrayOf(1))
        if (r.code == Ptp.RC_SESSION_ALREADY_OPEN) {
            // Sesi lama masih menggantung (mis. sambungan sebelumnya): tutup lalu buka bersih.
            runCatching { c.transact(Ptp.OP_CLOSE_SESSION) }
            r = c.transact(Ptp.OP_OPEN_SESSION, intArrayOf(1))
        }
        if (!r.ok && r.code != Ptp.RC_SESSION_ALREADY_OPEN) throw error("Gagal membuka sesi", r)
    }

    private fun storageIds(): IntArray {
        val data = ByteArrayOutputStream()
        val r = c.transact(Ptp.OP_GET_STORAGE_IDS) { b, o, n -> data.write(b, o, n) }
        return if (r.ok) PtpParsers.parseU32Array(data.toByteArray()) else IntArray(0)
    }

    /** Daftar handle objek; coba per storage, lalu "semua storage" sebagai cadangan. */
    private fun objectHandles(): IntArray {
        val handles = LinkedHashSet<Int>()
        var lastFailure: PtpResponse? = null
        var anyOk = false
        val targets = storageIds().toList().ifEmpty { listOf(-1) }
        for (storage in targets) {
            val data = ByteArrayOutputStream()
            // format 0 = semua jenis, parent 0 = semua objek
            val r = c.transact(Ptp.OP_GET_OBJECT_HANDLES, intArrayOf(storage, 0, 0)) { b, o, n -> data.write(b, o, n) }
            if (r.ok) {
                anyOk = true
                PtpParsers.parseU32Array(data.toByteArray()).forEach { handles += it }
            } else lastFailure = r
        }
        if (!anyOk && targets != listOf(-1)) {
            val data = ByteArrayOutputStream()
            val r = c.transact(Ptp.OP_GET_OBJECT_HANDLES, intArrayOf(-1, 0, 0)) { b, o, n -> data.write(b, o, n) }
            if (r.ok) {
                anyOk = true
                PtpParsers.parseU32Array(data.toByteArray()).forEach { handles += it }
            } else lastFailure = r
        }
        if (!anyOk) throw error("Gagal membaca daftar foto", lastFailure ?: PtpResponse(-1, IntArray(0)))
        return handles.toIntArray()
    }

    fun listPhotos(): List<PhotoItem> {
        val result = ArrayList<PhotoItem>()
        for (h in objectHandles()) {
            val info = ByteArrayOutputStream()
            val ri = c.transact(Ptp.OP_GET_OBJECT_INFO, intArrayOf(h)) { b, o, n -> info.write(b, o, n) }
            if (!ri.ok) continue
            val item = runCatching { PtpParsers.parseObjectInfo(h, info.toByteArray()) }.getOrNull() ?: continue
            if (item.format == Ptp.FORMAT_ASSOCIATION) continue
            if (item.extension !in PhotoItem.MEDIA_EXTENSIONS) continue
            result += item
        }
        return result.sortedByDescending { it.date }
    }

    fun getThumb(handle: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val r = c.transact(Ptp.OP_GET_THUMB, intArrayOf(handle)) { b, o, n -> out.write(b, o, n) }
        return if (r.ok && out.size() > 0) out.toByteArray() else null
    }

    /** @return jumlah byte yang diterima. */
    fun download(handle: Int, out: OutputStream): Long {
        var total = 0L
        val r = c.transact(Ptp.OP_GET_OBJECT, intArrayOf(handle)) { b, o, n ->
            out.write(b, o, n)
            total += n
        }
        if (!r.ok) throw error("Gagal mengunduh", r)
        return total
    }

    fun downloadBytes(handle: Int): ByteArray =
        ByteArrayOutputStream().also { download(handle, it) }.toByteArray()

    fun delete(handle: Int) {
        val r = c.transact(Ptp.OP_DELETE_OBJECT, intArrayOf(handle, 0))
        if (!r.ok) throw error("Gagal menghapus (foto terkunci?)", r)
    }

    // ------------------------------------------------------------ Live view (Nikon)

    /** Menyalakan live view dan menunggu kamera siap. */
    fun startLiveView() {
        var r = c.transact(Ptp.OP_NIKON_START_LIVE_VIEW)
        if (r.code == Ptp.RC_OPERATION_NOT_SUPPORTED) {
            throw PtpException("Kamera ini tidak mendukung live view lewat USB (hanya Nikon)")
        }
        // Tunggu kamera selesai mengangkat cermin dan menyalakan sensor.
        repeat(40) {
            r = c.transact(Ptp.OP_NIKON_DEVICE_READY)
            if (r.ok) return
            Thread.sleep(100)
        }
        throw error("Live view tidak siap", r)
    }

    fun endLiveView() {
        c.transact(Ptp.OP_NIKON_END_LIVE_VIEW)
    }

    /** Satu frame JPEG live view, atau null bila kamera belum siap (coba lagi). */
    fun liveViewFrame(): ByteArray? {
        val out = ByteArrayOutputStream()
        val r = c.transact(Ptp.OP_NIKON_GET_LIVE_VIEW_IMG) { b, o, n -> out.write(b, o, n) }
        if (r.code == Ptp.RC_DEVICE_BUSY) return null
        if (!r.ok) throw error("Live view gagal", r)
        val b = out.toByteArray()
        // Header sebelum JPEG berbeda tiap model Nikon, jadi cari penanda awal JPEG (FF D8).
        val limit = minOf(b.size - 1, 1024)
        for (i in 0 until limit) {
            if (b[i] == 0xFF.toByte() && b[i + 1] == 0xD8.toByte()) return b.copyOfRange(i, b.size)
        }
        return null
    }

    fun capture() {
        val r = c.transact(Ptp.OP_INITIATE_CAPTURE, intArrayOf(0, 0))
        if (r.code == Ptp.RC_OPERATION_NOT_SUPPORTED) {
            throw PtpException("Kamera ini tidak mendukung jepret lewat PTP standar")
        }
        if (!r.ok) throw error("Gagal memotret", r)
    }

    private fun error(msg: String, r: PtpResponse) =
        PtpException("$msg (kode 0x${r.code.toString(16)})")

    override fun close() {
        runCatching { c.transact(Ptp.OP_CLOSE_SESSION) }
        c.close()
    }
}
