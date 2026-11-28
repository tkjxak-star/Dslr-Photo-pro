package app.dslrphoto

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var usb: UsbManager
    private lateinit var adapter: PhotoAdapter

    private val selection = SelectionState<Int>()
    private val lock = Mutex() // satu operasi USB pada satu waktu
    private val thumbCache = LruCache<Int, Bitmap>(120)

    private var camera: PtpCamera? = null
    private var connecting = false
    private var liveJob: Job? = null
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
                UsbManager.ACTION_USB_DEVICE_DETACHED -> disconnect()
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
        binding.connectButton.setOnClickListener { findCamera()?.let(::requestAccess) ?: toast(getString(R.string.no_camera)) }

        binding.liveClose.setOnClickListener { stopLiveView() }
        binding.liveShoot.setOnClickListener { capture() }
        onBackPressedDispatcher.addCallback(this, liveBack)

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        updateEmpty()
        (usbDevice(intent) ?: findCamera())?.let(::requestAccess)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        usbDevice(intent)?.let(::requestAccess)
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        camera?.close()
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

    private fun findCamera(): UsbDevice? = usb.deviceList.values.firstOrNull { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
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
            }.onFailure { toast(it.message ?: getString(R.string.error_generic)) }
            connecting = false
            setBusy(false)
            updateEmpty()
        }
    }

    private fun disconnect() {
        closeLiveOverlay(endOnCamera = false)
        actionMode?.finish()
        camera?.let { c -> lifecycleScope.launch(Dispatchers.IO) { runCatching { c.close() } } }
        camera = null
        thumbCache.evictAll()
        showPhotos(emptyList())
        toast(getString(R.string.disconnected))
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
            bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
        if (bmp != null) thumbCache.put(item.handle, bmp)
        return bmp
    }

    private fun preview(item: PhotoItem) {
        val cam = camera ?: return
        lifecycleScope.launch {
            setBusy(true, item.name)
            val full = if (item.type == PhotoType.JPG) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes = lock.withLock { cam.downloadBytes(item.handle) }
                        decodeSampled(bytes, 2048)
                    }
                }.getOrNull()
            } else null
            setBusy(false)
            val bmp = full ?: thumbCache.get(item.handle)
            if (bmp == null) {
                toast(getString(R.string.no_preview))
                return@launch
            }
            val iv = ImageView(this@MainActivity).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle(item.name)
                .setView(iv)
                .setPositiveButton(R.string.close, null)
                .show()
        }
    }

    private fun decodeSampled(bytes: ByteArray, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / sample > maxSide || o.outHeight / sample > maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ---------------------------------------------------------------- Seleksi (termasuk Select All)

    private fun onPhotoClick(item: PhotoItem) {
        if (actionMode != null) {
            selection.toggle(item.handle)
            updateActionMode()
        } else preview(item)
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

    private fun downloadSelected() {
        val cam = camera ?: return
        val items = selectedItems()
        if (items.isEmpty()) return
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            var totalBytes = 0L
            val errors = ArrayList<String>()
            val start = SystemClock.elapsedRealtime()
            for ((i, item) in items.withIndex()) {
                val secs = (SystemClock.elapsedRealtime() - start) / 1000.0
                val speed = if (secs > 1) totalBytes / 1_048_576.0 / secs else 0.0
                setBusy(true, getString(R.string.downloading_progress, i + 1, items.size, speed, ok, fail))
                val r = runCatching {
                    withContext(Dispatchers.IO) { lock.withLock { Downloader.save(this@MainActivity, cam, item) } }
                }
                r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                r.onSuccess { totalBytes += it }
                r.onFailure { errors += "${item.name} — ${it.message ?: it.javaClass.simpleName}" }
                if (r.isSuccess) ok++ else fail++
            }
            setBusy(false)
            val secs = maxOf((SystemClock.elapsedRealtime() - start) / 1000.0, 0.001)
            toast(getString(R.string.download_done, ok, fail, totalBytes / 1_048_576.0 / secs))
            if (errors.isNotEmpty()) {
                val shown = errors.take(10).joinToString("\n")
                val more = if (errors.size > 10) "\n… +${errors.size - 10}" else ""
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.download_failed_title, errors.size))
                    .setMessage(shown + more)
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
            actionMode?.finish()
        }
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
    }
}
