package app.dslrphoto.ptp

enum class PhotoType { JPG, RAW, OTHER }

data class PhotoItem(
    val handle: Int,
    val name: String,
    val size: Long,
    val date: String,
    val format: Int,
) {
    val extension: String get() = name.substringAfterLast('.', "").lowercase()

    val type: PhotoType
        get() = when (extension) {
            "jpg", "jpeg" -> PhotoType.JPG
            in RAW_EXTENSIONS -> PhotoType.RAW
            else -> PhotoType.OTHER
        }

    companion object {
        val RAW_EXTENSIONS = setOf(
            "nef", "nrw", "cr2", "cr3", "crw", "arw", "srf", "sr2", "raf",
            "dng", "orf", "rw2", "pef", "srw", "3fr", "erf", "kdc", "mrw",
        )
        val MEDIA_EXTENSIONS = RAW_EXTENSIONS + setOf(
            "jpg", "jpeg", "png", "tif", "tiff", "heic", "mp4", "mov", "avi",
        )
    }
}
