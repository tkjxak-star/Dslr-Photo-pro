package app.dslrphoto

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PtpCamera
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sesi kamera yang hidup selama proses aplikasi (bukan selama layar terbuka), sehingga koneksi dan
 * unduhan tetap berjalan saat aplikasi di latar belakang. [CameraService] menjaga proses tetap hidup.
 */
object CameraSession {
    /** Satu operasi USB pada satu waktu. */
    val lock = Mutex()

    @Volatile var camera: PtpCamera? = null

    /** Daftar foto terakhir, supaya layar yang dibuat ulang bisa langsung menampilkannya. */
    @Volatile var photos: List<PhotoItem> = emptyList()

    @Volatile var progress: DownloadProgress? = null
        private set

    /** Layar yang sedang terbuka (bila ada). Selalu dipanggil di thread utama. */
    @Volatile var listener: Listener? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var downloadJob: Job? = null

    val isDownloading: Boolean get() = downloadJob?.isActive == true

    data class DownloadProgress(val index: Int, val total: Int, val ok: Int, val fail: Int, val speedMbS: Double)
    data class DownloadResult(val ok: Int, val fail: Int, val speedMbS: Double, val errors: List<String>)

    interface Listener {
        fun onProgress(p: DownloadProgress?)
        fun onDownloadFinished(r: DownloadResult)
        fun onCameraLost(reason: String)
    }

    /** Nama perangkat USB kamera yang sedang dipakai (untuk menyaring broadcast "dicabut"). */
    @Volatile var deviceName: String? = null
        private set

    private var keepAliveJob: Job? = null

    fun deviceFrom(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /** True bila broadcast "dicabut" ini memang untuk kamera yang sedang dipakai. */
    fun isOurDevice(intent: Intent?): Boolean {
        val d = deviceFrom(intent) ?: return true // tidak ada info: anggap kamera kita
        val mine = deviceName ?: return true
        return d.deviceName == mine
    }

    /**
     * Dipanggil setelah kamera tersambung. Memeriksa koneksi tiap beberapa detik; bila kamera
     * tidak menjawab dua kali berturut-turut, sesi diputus dengan alasan yang jelas.
     */
    fun onConnected(device: UsbDevice, noResponseReason: String) {
        deviceName = device.deviceName
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            var failures = 0
            while (isActive) {
                delay(KEEPALIVE_MS)
                val cam = camera ?: break
                if (isDownloading || !lock.tryLock()) continue // sedang dipakai: pasti masih hidup
                val alive = try {
                    withContext(Dispatchers.IO) { runCatching { cam.ping() }.isSuccess }
                } finally {
                    lock.unlock()
                }
                failures = if (alive) 0 else failures + 1
                if (failures >= 2) {
                    disconnect(noResponseReason)
                    break
                }
            }
        }
    }

    /** Unduh [items] di latar belakang. Tidak ikut berhenti bila layar ditutup. */
    fun startDownload(context: Context, items: List<PhotoItem>) {
        val cam = camera ?: return
        if (items.isEmpty() || isDownloading) return
        val app = context.applicationContext

        // Cegah CPU tidur di tengah unduhan saat layar mati.
        val wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dslrphoto:download")
        wake.acquire(WAKE_TIMEOUT_MS)

        downloadJob = scope.launch {
            var ok = 0
            var fail = 0
            var bytes = 0L
            val errors = ArrayList<String>()
            val start = SystemClock.elapsedRealtime()
            try {
                for ((i, item) in items.withIndex()) {
                    val secs = (SystemClock.elapsedRealtime() - start) / 1000.0
                    val speed = if (secs > 1) bytes / 1_048_576.0 / secs else 0.0
                    publish(DownloadProgress(i + 1, items.size, ok, fail, speed))
                    val r = runCatching {
                        withContext(Dispatchers.IO) { lock.withLock { Downloader.save(app, cam, item) } }
                    }
                    r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    r.onSuccess { bytes += it }
                    r.onFailure { errors += "${item.name} — ${it.message ?: it.javaClass.simpleName}" }
                    if (r.isSuccess) ok++ else fail++
                }
            } finally {
                if (wake.isHeld) wake.release()
                publish(null)
            }
            val secs = maxOf((SystemClock.elapsedRealtime() - start) / 1000.0, 0.001)
            CameraService.instance?.showDone(ok, fail)
            listener?.onDownloadFinished(DownloadResult(ok, fail, bytes / 1_048_576.0 / secs, errors))
        }
    }

    private fun publish(p: DownloadProgress?) {
        progress = p
        listener?.onProgress(p)
        if (p != null) CameraService.instance?.showProgress(p)
    }

    /** Putus kamera: hentikan unduhan, tutup sesi PTP, matikan notifikasi. Aman dipanggil berulang. */
    fun disconnect(reason: String) {
        val cam = camera ?: return
        camera = null
        deviceName = null
        photos = emptyList()
        keepAliveJob?.cancel()
        keepAliveJob = null
        downloadJob?.cancel()
        downloadJob = null
        progress = null
        // Tunggu transfer yang sedang berjalan selesai (lock), lalu tutup sesi dengan rapi.
        scope.launch(Dispatchers.IO) { lock.withLock { runCatching { cam.close() } } }
        CameraService.instance?.stopSelf()
        listener?.onCameraLost(reason)
    }

    private const val WAKE_TIMEOUT_MS = 6 * 60 * 60 * 1000L
    private const val KEEPALIVE_MS = 8_000L
}
