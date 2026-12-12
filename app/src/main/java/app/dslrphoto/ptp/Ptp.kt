package app.dslrphoto.ptp

object Ptp {
    const val TYPE_COMMAND = 1
    const val TYPE_DATA = 2
    const val TYPE_RESPONSE = 3

    const val OP_GET_DEVICE_INFO = 0x1001
    const val OP_GET_DEVICE_PROP_VALUE = 0x1015
    const val OP_NIKON_INITIATE_CAPTURE_SDRAM = 0x90C0
    const val PROP_NIKON_LIVE_VIEW_PROHIBIT = 0xD1A4
    const val OP_OPEN_SESSION = 0x1002
    const val OP_CLOSE_SESSION = 0x1003
    const val OP_GET_STORAGE_IDS = 0x1004
    const val OP_GET_OBJECT_HANDLES = 0x1007
    const val OP_GET_OBJECT_INFO = 0x1008
    const val OP_GET_OBJECT = 0x1009
    const val OP_GET_THUMB = 0x100A
    const val OP_DELETE_OBJECT = 0x100B
    const val OP_GET_PARTIAL_OBJECT = 0x101B
    const val OP_INITIATE_CAPTURE = 0x100E

    // Perintah khusus Nikon (live view)
    const val OP_NIKON_START_LIVE_VIEW = 0x9201
    const val OP_NIKON_END_LIVE_VIEW = 0x9202
    const val OP_NIKON_GET_LIVE_VIEW_IMG = 0x9203
    const val OP_NIKON_DEVICE_READY = 0x90C8

    const val RC_OK = 0x2001
    const val RC_OPERATION_NOT_SUPPORTED = 0x2005
    const val RC_DEVICE_BUSY = 0x2019
    const val RC_SESSION_ALREADY_OPEN = 0x201E

    const val FORMAT_ASSOCIATION = 0x3001
}

class PtpException(message: String) : Exception(message)

data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val operations: Set<Int>,
    val properties: Set<Int>,
)

class PtpResponse(val code: Int, val params: IntArray) {
    val ok: Boolean get() = code == Ptp.RC_OK
}
