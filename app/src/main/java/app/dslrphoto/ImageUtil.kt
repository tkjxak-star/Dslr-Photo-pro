package app.dslrphoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream

object ImageUtil {
    /** Nilai orientasi EXIF "tidak ada / tidak diketahui". */
    const val UNKNOWN = 0

    /**
     * Kamera menyimpan foto potret sebagai piksel landscape + tag EXIF Orientation.
     * Android tidak memutar otomatis, jadi tag itu harus dibaca dan diterapkan sendiri.
     */
    fun readOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, UNKNOWN)
    } catch (e: Exception) {
        UNKNOWN
    }

    /**
     * @param onlyIfLandscape untuk thumbnail: putar 90/270 hanya bila thumbnail masih landscape
     * (sebagian kamera sudah memutar thumbnail-nya sendiri, jangan diputar dua kali).
     */
    fun applyOrientation(src: Bitmap, orientation: Int, onlyIfLandscape: Boolean = false): Bitmap {
        val m = Matrix()
        when (orientation) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> { m.setRotate(180f); m.postScale(-1f, 1f) }
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
            else -> return src
        }
        if (onlyIfLandscape && orientation in 5..8 && src.width < src.height) return src
        return try {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } catch (e: OutOfMemoryError) {
            src
        }
    }

    fun decodeSampled(bytes: ByteArray, offset: Int, length: Int, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, offset, length,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }

    /**
     * File RAW (NEF dll.) menyimpan beberapa JPEG pratinjau di dalamnya. Cari yang paling besar.
     */
    fun largestEmbeddedJpeg(bytes: ByteArray, maxSide: Int): Bitmap? {
        var bestOffset = -1
        var bestArea = 0L
        var found = 0
        var i = 0
        val end = bytes.size - 3
        while (i < end && found < 40) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD8.toByte() && bytes[i + 2] == 0xFF.toByte()) {
                found++
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, i, bytes.size - i, o)
                val area = if (o.outWidth > 0 && o.outHeight > 0) o.outWidth.toLong() * o.outHeight else 0L
                if (area > bestArea) {
                    bestArea = area
                    bestOffset = i
                }
                i += 3
            } else {
                i++
            }
        }
        if (bestOffset < 0) return null
        return decodeSampled(bytes, bestOffset, bytes.size - bestOffset, maxSide)
    }
}
