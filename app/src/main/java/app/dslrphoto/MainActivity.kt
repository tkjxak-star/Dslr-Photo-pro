package app.dslrphoto

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import android.view.ActionMode
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import app.dslrphoto.databinding.ActivityMainBinding
import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PhotoType
import app.dslrphoto.ptp.PtpCamera
import app.dslrphoto.ptp.PtpConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var usb: UsbManager
    private lateinit var adapter: PhotoAdapter

    private val selection = SelectionState<Int>()
    // Kamera, kunci USB, dan unduhan hidup di CameraSession supaya tetap jalan di latar belakang.
    private val lock: Mutex get() = CameraSession.lock
    private val thumbCache = LruCache<Int, Bitmap>(120)

    private var camera: PtpCamera?
        get() = CameraSession.camera
        set(value) { CameraSession.camera = value }
    private var connecting = false

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val sessionListener = object : CameraSession.Listener {
        override fun onProgress(p: CameraSession.DownloadProgress?) {
            if (p == null) {
                setBusy(false)
            } else {
                setBusy(true, getString(R.string.downloading_progress, p.index, p.total, p.speedMbS, p.ok, p.fail))
            }
        }

        override fun onDownloadFinished(r: CameraSession.DownloadResult) {
            setBusy(false)
            toast(getString(R.string.download_done, r.ok, r.fail, r.speedMbS))
            if (r.errors.isNotEmpty()) {
                val shown = r.errors.take(10).joinToString("\n")
                val more = if (r.errors.size > 10) "\n… +${r.errors.size - 10}" else ""
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.download_failed_title, r.errors.size))
                    .setMessage(shown + more)
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
            actionMode?.finish()
        }

        override fun onCameraLost(reason: String) = resetUi(reason)
    }
    private var liveJob: Job? = null
    private var previewJob: Job? = null
    private var previewIndex = -1
    private var zoom = 1f
    private val previewCache = object : LruCache<Int, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val previewBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closePreview()
    }
    private val liveBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = stopLiveView()
    }
    private var photos: List<PhotoItem> = emptyList()
    private var actionMode: ActionMode? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = usbDevice(intent)
                    if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        connect(device)
                    } else toast(getString(R.string.permission_denied))
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (CameraSession.isOurDevice(intent)) disconnect()
            }
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager

        adapter = PhotoAdapter(
            scope = lifecycleScope,
            selection = selection,
            loadThumb = ::loadThumb,
            onClick = ::onPhotoClick,
            onLongClick = ::onPhotoLongClick,
        )
        binding.recycler.layoutManager = GridLayoutManager(this, 3)
        binding.recycler.adapter = adapter
        binding.connectButton.setOnClickListener {
            val device = findCamera()
            if (device != null) requestAccess(device) else showNoCameraHelp()
        }

        binding.liveClose.setOnClickListener { stopLiveView() }
        binding.liveShoot.setOnClickListener { capture() }
        onBackPressedDispatcher.addCallback(this, liveBack)
        setupPreview()

        CameraSession.listener = sessionListener
        CameraSession.progress?.let { sessionListener.onProgress(it) }
        requestNotificationPermission()

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        // Layar dibuat ulang saat kamera masih terhubung di latar belakang: tampilkan lagi daftarnya.
        if (camera != null) showPhotos(CameraSession.photos)
        updateEmpty()
        (usbDevice(intent) ?: findCamera())?.let(::requestAccess)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        usbDevice(intent)?.let(::requestAccess)
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        // Kamera sengaja TIDAK ditutup di sini: koneksi dan unduhan lanjut di latar belakang (CameraService).
        if (CameraSession.listener === sessionListener) CameraSession.listener = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- USB

    private fun usbDevice(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /** Kamera PTP (kelas 6) lebih dulu; bila tidak ada, perangkat lain yang punya endpoint bulk in/out. */
    private fun findCamera(): UsbDevice? {
        val devices = usb.deviceList.values
        return devices.firstOrNull { d ->
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
        } ?: devices.firstOrNull { PtpConnection.findInterface(it) != null }
    }

    /** Menampilkan perangkat USB yang terlihat HP, supaya jelas masalahnya di kabel/OTG atau di aplikasi. */
    private fun showNoCameraHelp() {
        val devices = usb.deviceList.values
        val list = if (devices.isEmpty()) {
            getString(R.string.usb_none)
        } else {
            devices.joinToString("\n") { d ->
                val classes = (0 until d.interfaceCount).joinToString(",") { d.getInterface(it).interfaceClass.toString() }
                val id = String.format("%04x:%04x", d.vendorId, d.productId)
                "• ${d.productName ?: d.deviceName} ($id) kelas $classes"
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.no_camera)
            .setMessage(getString(R.string.no_camera_help, list))
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun requestAccess(device: UsbDevice) {
        if (usb.hasPermission(device)) {
            connect(device)
        } else {
            val pi = PendingIntent.getBroadcast(
                this, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE,
            )
            usb.requestPermission(device, pi)
        }
    }

    private fun connect(device: UsbDevice) {
        if (camera != null || connecting) return
        connecting = true
        lifecycleScope.launch {
            setBusy(true, getString(R.string.connecting))
            runCatching {
                withContext(Dispatchers.IO) {
                    val cam = PtpCamera(PtpConnection.open(usb, device))
                    try {
                        cam.openSession()
                        cam to cam.listPhotos()
                    } catch (e: Exception) {
                        cam.close()
                        throw e
                    }
                }
            }.onSuccess { (cam, list) ->
                camera = cam
                showPhotos(list)
                CameraSession.onConnected(device, getString(R.string.reason_no_response))
                CameraService.start(this@MainActivity) // notifikasi status bar + jalan di latar belakang
            }.onFailure { toast(it.message ?: getString(R.string.error_generic)) }
            connecting = false
            setBusy(false)
            updateEmpty()
        }
    }

    /** Putus kamera; layar dibereskan lewat [CameraSession.Listener.onCameraLost]. */
    private fun disconnect() = CameraSession.disconnect(getString(R.string.reason_detached))

    private fun resetUi(reason: String) {
        closePreview()
        previewCache.evictAll()
        closeLiveOverlay(endOnCamera = false)
        actionMode?.finish()
        thumbCache.evictAll()
        showPhotos(emptyList())
        toast(getString(R.string.disconnected_reason, reason))
    }

    private fun refresh() {
        val cam = camera ?: return
        lifecycleScope.launch {
            setBusy(true, getString(R.string.loading))
            runCatching { withContext(Dispatchers.IO) { lock.withLock { cam.listPhotos() } } }
                .onSuccess { showPhotos(it) }
                .onFailure { toast(it.message ?: getString(R.string.error_generic)) }
            setBusy(false)
        }
    }

    private fun showPhotos(list: List<PhotoItem>) {
        photos = list
        CameraSession.photos = list
        selection.retainOnly(list.map { it.handle })
        adapter.submitList(list)
        updateEmpty()
        updateActionMode()
    }

    // ---------------------------------------------------------------- Thumbnail & preview

    private suspend fun loadThumb(item: PhotoItem): Bitmap? {
        thumbCache.get(item.handle)?.let { return it }
        val cam = camera ?: return null
        val bmp = withContext(Dispatchers.IO) {
            val bytes = lock.withLock { runCatching { cam.getThumb(item.handle) }.getOrNull() }
                ?: return@withContext null
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            // Orientasi EXIF: dari thumbnail bila ada, kalau tidak dari 64 KB pertama file aslinya.
            var orientation = ImageUtil.readOrientation(bytes)
            if (orientation <= 1 && item.type != PhotoType.OTHER) {
                val head = lock.withLock { runCatching { cam.getPartial(item.handle, 0, 65536) }.getOrNull() }
                if (head != null) orientation = ImageUtil.readOrientation(head)
            }
            ImageUtil.applyOrientation(decoded, orientation, onlyIfLandscape = true)
        }
        if (bmp != null) thumbCache.put(item.handle, bmp)
        return bmp
    }

    // ---------------------------------------------------------------- Penampil foto layar penuh

    private fun setupPreview() {
        binding.previewClose.setOnClickListener { closePreview() }
        binding.previewPrev.setOnClickListener { showPreview(previewIndex - 1) }
        binding.previewNext.setOnClickListener { showPreview(previewIndex + 1) }
        binding.previewDownload.setOnClickListener {
            photos.getOrNull(previewIndex)?.let { downloadItems(listOf(it)) }
        }
        onBackPressedDispatcher.addCallback(this, previewBack)

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setZoom(zoom * detector.scaleFactor)
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                setZoom(if (zoom > 1.05f) 1f else 2.5f)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (zoom <= 1.05f || e2.pointerCount > 1) return false
                val iv = binding.previewImage
                val maxX = iv.width * (zoom - 1) / 2
                val maxY = iv.height * (zoom - 1) / 2
                iv.translationX = (iv.translationX - dx).coerceIn(-maxX, maxX)
                iv.translationY = (iv.translationY - dy).coerceIn(-maxY, maxY)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (zoom > 1.05f || e1 == null) return false
                val dx = e2.x - e1.x
                if (abs(dx) > 150 && abs(vx) > abs(vy)) {
                    showPreview(previewIndex + if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
        binding.previewOverlay.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
            true
        }
    }

    private fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, 6f)
        val iv = binding.previewImage
        iv.scaleX = zoom
        iv.scaleY = zoom
        if (zoom <= 1.01f) {
            iv.translationX = 0f
            iv.translationY = 0f
        }
    }

    private fun showPreview(index: Int) {
        val item = photos.getOrNull(index) ?: return
        val cam = camera ?: return
        previewIndex = index
        previewJob?.cancel()
        setZoom(1f)
        binding.previewOverlay.visibility = View.VISIBLE
        previewBack.isEnabled = true
        binding.previewTitle.text = "${item.name}  (${index + 1}/${photos.size})"
        binding.previewPrev.isEnabled = index > 0
        binding.previewNext.isEnabled = index < photos.size - 1

        val cached = previewCache.get(item.handle)
        if (cached != null) {
            binding.previewImage.setImageBitmap(cached)
            return
        }
        // Tampilkan thumbnail dulu supaya terasa instan, lalu ganti dengan versi besar.
        binding.previewImage.setImageBitmap(thumbCache.get(item.handle))

        previewJob = lifecycleScope.launch {
            setBusy(true, item.name)
            val result = runCatching { withContext(Dispatchers.IO) { loadPreviewBitmap(cam, item) } }
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            setBusy(false)
            val bmp = result.getOrNull()
            if (bmp == null) {
                toast(error?.message ?: getString(R.string.no_preview))
                return@launch
            }
            previewCache.put(item.handle, bmp)
            if (previewIndex == index) binding.previewImage.setImageBitmap(bmp)
        }
    }

    /** JPG: unduh lalu putar sesuai EXIF. RAW: ambil JPEG pratinjau terbesar di dalam file. */
    private suspend fun loadPreviewBitmap(cam: PtpCamera, item: PhotoItem): Bitmap? = when (item.type) {
        PhotoType.JPG, PhotoType.RAW -> {
            val bytes = lock.withLock { cam.downloadBytes(item.handle) }
            val bmp = if (item.type == PhotoType.JPG) {
                ImageUtil.decodeSampled(bytes, 0, bytes.size, PREVIEW_MAX_SIDE)
            } else {
                ImageUtil.largestEmbeddedJpeg(bytes, PREVIEW_MAX_SIDE)
            }
            bmp?.let { ImageUtil.applyOrientation(it, ImageUtil.readOrientation(bytes)) }
        }
        PhotoType.OTHER -> null
    }

    private fun closePreview() {
        previewJob?.cancel()
        previewJob = null
        previewIndex = -1
        previewBack.isEnabled = false
        binding.previewOverlay.visibility = View.GONE
        binding.previewImage.setImageDrawable(null)
        setZoom(1f)
        setBusy(false)
    }

    // ---------------------------------------------------------------- Seleksi (termasuk Select All)

    private fun onPhotoClick(item: PhotoItem) {
        if (actionMode != null) {
            selection.toggle(item.handle)
            updateActionMode()
        } else {
            showPreview(photos.indexOfFirst { it.handle == item.handle })
        }
    }

    private fun onPhotoLongClick(item: PhotoItem) {
        ensureActionMode()
        selection.toggle(item.handle)
        updateActionMode()
    }

    private fun ensureActionMode() {
        if (actionMode == null) {
            actionMode = startActionMode(actionCallback)
            adapter.selectionMode = true
        }
    }

    /** Pilih semua foto (JPG + RAW + lainnya); bila sudah semua terpilih, batalkan semua. */
    private fun toggleSelectAll() {
        if (photos.isEmpty()) return
        ensureActionMode()
        val all = photos.map { it.handle }
        if (selection.allSelected(all)) selection.clear() else selection.selectAll(all)
        updateActionMode()
    }

    /** Pilih semua foto dengan jenis tertentu saja (JPG atau RAW). */
    private fun selectAllOfType(type: PhotoType) {
        val handles = photos.filter { it.type == type }.map { it.handle }
        if (handles.isEmpty()) {
            toast(getString(if (type == PhotoType.JPG) R.string.no_jpg else R.string.no_raw))
            return
        }
        ensureActionMode()
        selection.replaceWith(handles)
        updateActionMode()
    }

    private fun updateActionMode() {
        adapter.refreshSelection()
        actionMode?.let {
            it.title = getString(R.string.n_selected, selection.count)
            it.subtitle = getString(
                R.string.selected_breakdown,
                photos.count { p -> p.type == PhotoType.JPG && selection.isSelected(p.handle) },
                photos.count { p -> p.type == PhotoType.RAW && selection.isSelected(p.handle) },
            )
            it.invalidate()
        }
    }

    private val actionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            mode.menuInflater.inflate(R.menu.selection_menu, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.findItem(R.id.action_select_all)?.setTitle(
                if (selection.allSelected(photos.map { it.handle })) R.string.deselect_all else R.string.select_all,
            )
            val any = selection.count > 0
            menu.findItem(R.id.action_download)?.isEnabled = any
            menu.findItem(R.id.action_delete)?.isEnabled = any
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = when (item.itemId) {
            R.id.action_select_all -> { toggleSelectAll(); true }
            R.id.action_select_jpg -> { selectAllOfType(PhotoType.JPG); true }
            R.id.action_select_raw -> { selectAllOfType(PhotoType.RAW); true }
            R.id.action_download -> { downloadSelected(); true }
            R.id.action_delete -> { confirmDelete(); true }
            else -> false
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selection.clear()
            adapter.selectionMode = false
            adapter.refreshSelection()
        }
    }

    // ---------------------------------------------------------------- Unduh / hapus / jepret

    private fun selectedItems() = photos.filter { selection.isSelected(it.handle) }

    private fun downloadSelected() = downloadItems(selectedItems())

    /** Unduhan berjalan di CameraSession (latar belakang), bukan di layar ini. */
    private fun downloadItems(items: List<PhotoItem>) {
        if (camera == null || items.isEmpty()) return
        if (CameraSession.isDownloading) return toast(getString(R.string.download_running))
        CameraSession.startDownload(applicationContext, items)
    }

    private fun confirmDelete() {
        val items = selectedItems()
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.delete)
            .setMessage(getString(R.string.delete_confirm, items.size))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> deleteItems(items) }
            .show()
    }

    private fun deleteItems(items: List<PhotoItem>) {
        val cam = camera ?: return
        lifecycleScope.launch {
            val deleted = HashSet<Int>()
            for ((i, item) in items.withIndex()) {
                setBusy(true, getString(R.string.deleting_progress, i + 1, items.size))
                val r = runCatching { withContext(Dispatchers.IO) { lock.withLock { cam.delete(item.handle) } } }
                if (r.isSuccess) deleted += item.handle
            }
            setBusy(false)
            toast(getString(R.string.delete_done, deleted.size, items.size - deleted.size))
            actionMode?.finish()
            showPhotos(photos.filterNot { it.handle in deleted })
        }
    }

    private fun capture() {
        val cam = camera ?: return toast(getString(R.string.not_connected))
        lifecycleScope.launch {
            setBusy(true, getString(R.string.capturing))
            runCatching { withContext(Dispatchers.IO) { lock.withLock { cam.capture() } } }
                .onFailure { toast(it.message ?: getString(R.string.error_generic)) }
            delay(2500) // beri waktu kamera menyimpan foto
            setBusy(false)
            refresh()
        }
    }

    // ---------------------------------------------------------------- Live view (Nikon)

    private fun startLiveView() {
        val cam = camera ?: return toast(getString(R.string.not_connected))
        if (liveJob != null) return
        actionMode?.finish()
        binding.liveOverlay.visibility = View.VISIBLE
        liveBack.isEnabled = true

        liveJob = lifecycleScope.launch {
            setBusy(true, getString(R.string.live_starting))
            val started = runCatching { withContext(Dispatchers.IO) { lock.withLock { cam.startLiveView() } } }
            setBusy(false)
            val startError = started.exceptionOrNull()
            if (startError != null) {
                if (startError is CancellationException) throw startError
                toast(startError.message ?: getString(R.string.error_generic))
                closeLiveOverlay(endOnCamera = true)
                return@launch
            }

            var frames = 0
            var failures = 0
            var windowStart = SystemClock.elapsedRealtime()
            while (isActive) {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        lock.withLock { cam.liveViewFrame() }
                            ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                }
                val frameError = result.exceptionOrNull()
                if (frameError != null) {
                    if (frameError is CancellationException) throw frameError
                    if (++failures >= 15) {
                        toast(getString(R.string.live_failed, frameError.message ?: ""))
                        closeLiveOverlay(endOnCamera = true)
                        return@launch
                    }
                    delay(100)
                    continue
                }
                failures = 0
                val bmp = result.getOrNull()
                if (bmp == null) {
                    delay(80) // kamera belum punya frame baru
                    continue
                }
                binding.liveImage.setImageBitmap(bmp)
                frames++
                val now = SystemClock.elapsedRealtime()
                if (now - windowStart >= 1000) {
                    binding.liveInfo.text = getString(R.string.live_info, frames)
                    frames = 0
                    windowStart = now
                }
            }
        }
    }

    private fun showCameraInfo() {
        val cam = camera ?: return toast(getString(R.string.not_connected))
        AlertDialog.Builder(this)
            .setTitle(R.string.camera_info)
            .setMessage(cam.describe())
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun stopLiveView() = closeLiveOverlay(endOnCamera = true)

    private fun closeLiveOverlay(endOnCamera: Boolean) {
        val job = liveJob ?: return
        liveJob = null
        job.cancel()
        binding.liveOverlay.visibility = View.GONE
        binding.liveImage.setImageDrawable(null)
        liveBack.isEnabled = false
        setBusy(false)
        val cam = camera
        if (endOnCamera && cam != null) {
            lifecycleScope.launch(Dispatchers.IO) { lock.withLock { runCatching { cam.endLiveView() } } }
        }
    }

    // ---------------------------------------------------------------- Menu utama & UI

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_select_all -> { toggleSelectAll(); true }
        R.id.action_select_jpg -> { selectAllOfType(PhotoType.JPG); true }
        R.id.action_select_raw -> { selectAllOfType(PhotoType.RAW); true }
        R.id.action_capture -> { capture(); true }
        R.id.action_live_view -> { startLiveView(); true }
        R.id.action_info -> { showCameraInfo(); true }
        R.id.action_refresh -> { refresh(); true }
        else -> super.onOptionsItemSelected(item)
    }

    private fun setBusy(on: Boolean, subtitle: String? = null) {
        binding.progress.visibility = if (on) View.VISIBLE else View.GONE
        supportActionBar?.subtitle = if (on) subtitle else null
    }

    private fun updateEmpty() {
        val connected = camera != null
        binding.emptyState.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
        binding.emptyText.setText(if (connected) R.string.no_photos else R.string.connect_hint)
        binding.connectButton.visibility = if (connected) View.GONE else View.VISIBLE
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val ACTION_USB_PERMISSION = "app.dslrphoto.USB_PERMISSION"
        private const val PREVIEW_MAX_SIDE = 2560
    }
}
