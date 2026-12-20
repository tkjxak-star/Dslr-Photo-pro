package app.dslrphoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service: menjaga proses tetap hidup selama kamera terhubung dan menampilkan
 * notifikasi di status bar (status koneksi, progres unduhan, tombol Putuskan).
 */
class CameraService : Service() {

    private lateinit var nm: NotificationManager

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Abaikan pencabutan perangkat USB lain (hub, flashdisk, dll.).
            if (!CameraSession.isOurDevice(intent)) return
            CameraSession.disconnect(getString(R.string.reason_detached))
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW),
        )
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, build(connectedText(), null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: Exception) {
            // Sistem menolak foreground service: aplikasi tetap bisa dipakai, hanya tanpa mode latar belakang.
            stopSelf()
            return
        }
        instance = this
        ContextCompat.registerReceiver(
            this, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            CameraSession.disconnect(getString(R.string.reason_user))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { unregisterReceiver(detachReceiver) }
        super.onDestroy()
    }

    fun showProgress(p: CameraSession.DownloadProgress) {
        nm.notify(NOTIF_ID, build(getString(R.string.notif_downloading, p.index, p.total, p.speedMbS), p))
    }

    fun showDone(ok: Int, fail: Int) {
        nm.notify(NOTIF_ID, build(getString(R.string.notif_done, ok, fail), null))
    }

    private fun connectedText(): String {
        val model = CameraSession.camera?.info?.model?.takeIf { it.isNotBlank() } ?: getString(R.string.notif_camera)
        return getString(R.string.notif_connected, model, CameraSession.photos.size)
    }

    private fun build(text: String, p: CameraSession.DownloadProgress?): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnect = PendingIntent.getService(
            this, 1,
            Intent(this, CameraService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_disconnect), disconnect)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (p != null) setProgress(p.total, p.index, false) }
            .build()
    }

    companion object {
        private const val CHANNEL = "camera"
        private const val NOTIF_ID = 1
        private const val ACTION_DISCONNECT = "app.dslrphoto.DISCONNECT"

        @Volatile var instance: CameraService? = null
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CameraService::class.java))
        }
    }
}
