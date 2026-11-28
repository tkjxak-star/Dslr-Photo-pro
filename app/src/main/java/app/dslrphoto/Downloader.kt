package app.dslrphoto

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PtpCamera
import app.dslrphoto.ptp.PtpException

/** Menyimpan file dari kamera ke Pictures/DslrPhoto (JPG/PNG/HEIC) atau Download/DslrPhoto (RAW dll). */
object Downloader {
    /** @return jumlah byte yang disimpan. */
    fun save(context: Context, camera: PtpCamera, item: PhotoItem): Long {
        val isImage = item.extension in setOf("jpg", "jpeg", "png", "heic")
        val collection = if (isImage) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(item.extension))
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (isImage) "Pictures/DslrPhoto" else "Download/DslrPhoto",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: throw PtpException("Tidak bisa membuat file")
        try {
            val bytes = resolver.openOutputStream(uri)?.use { camera.download(item.handle, it) }
                ?: throw PtpException("Tidak bisa menulis file")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return bytes
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun mime(ext: String) = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "heic" -> "image/heic"
        "tif", "tiff" -> "image/tiff"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        else -> "application/octet-stream"
    }
}
