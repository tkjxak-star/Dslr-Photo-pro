package app.dslrphoto.ptp

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Lapisan transport PTP lewat USB bulk transfer. Satu transaksi pada satu waktu. */
class PtpConnection private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) : Closeable {

    private val buf = ByteArray(BUF_SIZE)
    private var readLen = BUF_SIZE
    private var pos = 0
    private var lim = 0
    private var txId = 0

    /**
     * Menjalankan satu operasi PTP. Data masuk (bila ada) dikirim ke [sink] per potongan.
     */
    @Synchronized
    fun transact(
        code: Int,
        params: IntArray = IntArray(0),
        sink: ((ByteArray, Int, Int) -> Unit)? = null,
    ): PtpResponse {
        try {
            val tx = if (code == Ptp.OP_OPEN_SESSION) 0.also { txId = 0 } else ++txId
            sendCommand(code, tx, params)

            var header = readBytes(12)
            var length = PtpParsers.u32(header, 0)
            var type = PtpParsers.u16(header, 4)

            if (type == Ptp.TYPE_DATA) {
                if (length == 0xFFFFFFFFL) throw PtpException("Objek >4GB tidak didukung")
                pump(length - 12, sink)
                header = readBytes(12)
                length = PtpParsers.u32(header, 0)
                type = PtpParsers.u16(header, 4)
            }
            if (type != Ptp.TYPE_RESPONSE) throw PtpException("Respons PTP tidak terduga (tipe $type)")

            val rc = PtpParsers.u16(header, 6)
            val n = ((length - 12) / 4).toInt()
            val extra = if (n > 0) readBytes(n * 4) else ByteArray(0)
            return PtpResponse(rc, IntArray(n) { PtpParsers.u32(extra, it * 4).toInt() })
        } catch (e: Exception) {
            pos = 0
            lim = 0
            throw e
        }
    }

    private fun sendCommand(code: Int, tx: Int, params: IntArray) {
        val size = 12 + 4 * params.size
        val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(size).putShort(Ptp.TYPE_COMMAND.toShort()).putShort(code.toShort()).putInt(tx)
        params.forEach { bb.putInt(it) }
        val data = bb.array()
        val n = conn.bulkTransfer(epOut, data, data.size, TIMEOUT_MS)
        if (n != data.size) throw PtpException("Gagal mengirim perintah USB")
    }

    private fun readBytes(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        pump(n.toLong()) { b, o, c ->
            System.arraycopy(b, o, out, off, c)
            off += c
        }
        return out
    }

    private fun pump(count: Long, sink: ((ByteArray, Int, Int) -> Unit)?) {
        var left = count
        while (left > 0) {
            if (pos == lim) fill()
            val c = minOf(left, (lim - pos).toLong()).toInt()
            sink?.invoke(buf, pos, c)
            pos += c
            left -= c
        }
    }

    private fun fill() {
        var empty = 0
        while (true) {
            val n = conn.bulkTransfer(epIn, buf, readLen, TIMEOUT_MS)
            if (n > 0) {
                pos = 0
                lim = n
                return
            }
            if (n < 0 && readLen > SAFE_READ) {
                // Perangkat menolak blok besar: turun ke 16 KB lalu coba lagi.
                readLen = SAFE_READ
                continue
            }
            if (n < 0 || ++empty > 3) throw PtpException("Gagal membaca data USB")
        }
    }

    override fun close() {
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }

    companion object {
        // Blok baca besar (kelipatan 512) mengurangi jeda antar transfer USB, jadi unduhan lebih cepat.
        private const val BUF_SIZE = 512 * 1024
        private const val SAFE_READ = 16 * 1024
        private const val TIMEOUT_MS = 15_000

        fun findInterface(device: UsbDevice): UsbInterface? {
            val all = (0 until device.interfaceCount).map { device.getInterface(it) }
            return all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
                ?: all.firstOrNull { i ->
                    val eps = (0 until i.endpointCount).map { i.getEndpoint(it) }
                    eps.any { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN } &&
                        eps.any { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
                }
        }

        fun open(manager: UsbManager, device: UsbDevice): PtpConnection {
            val iface = findInterface(device) ?: throw PtpException("Perangkat bukan kamera PTP")
            val eps = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
            val epIn = eps.firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN
            } ?: throw PtpException("Endpoint bulk-in tidak ada")
            val epOut = eps.firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT
            } ?: throw PtpException("Endpoint bulk-out tidak ada")
            val c = manager.openDevice(device) ?: throw PtpException("Tidak bisa membuka perangkat USB")
            if (!c.claimInterface(iface, true)) {
                c.close()
                throw PtpException("Tidak bisa mengklaim antarmuka USB (tutup aplikasi lain yang memakai kamera)")
            }
            return PtpConnection(c, iface, epIn, epOut)
        }
    }
}
