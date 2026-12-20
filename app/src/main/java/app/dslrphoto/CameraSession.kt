package app.dslrphoto

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PtpCamera
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
        fun onCameraLost()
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
    fun disconnect() {
        val cam = camera ?: return
        camera = null
        photos = emptyList()
        downloadJob?.cancel()
        downloadJob = null
        progress = null
        // Tunggu transfer yang sedang berjalan selesai (lock), lalu tutup sesi dengan rapi.
        scope.launch(Dispatchers.IO) { lock.withLock { runCatching { cam.close() } } }
        CameraService.instance?.stopSelf()
        listener?.onCameraLost()
    }

    private const val WAKE_TIMEOUT_MS = 6 * 60 * 60 * 1000L
}
