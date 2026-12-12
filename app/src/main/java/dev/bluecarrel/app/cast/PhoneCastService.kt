package dev.bluecarrel.app.cast

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.bluecarrel.app.MainActivity
import dev.bluecarrel.app.R
import dev.bluecarrel.app.data.BceEncryptor
import dev.bluecarrel.app.data.RemoteReaderProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Supported local reading apps that can be cast directly from the user's phone. */
data class LocalReadingApp(
    val id: String,
    val label: String,
    val packageName: String,
    val installed: Boolean = false,
) {
    companion object {
        val CATALOG: List<LocalReadingApp> = listOf(
            LocalReadingApp("kindle", "Kindle", RemoteReaderProtocol.DEFAULT_KINDLE_PACKAGE),
            LocalReadingApp("kobo", "Kobo", RemoteReaderProtocol.DEFAULT_KOBO_PACKAGE),
            LocalReadingApp("libby", "Libby", RemoteReaderProtocol.DEFAULT_LIBBY_PACKAGE),
        )

        fun detectInstalled(context: Context): List<LocalReadingApp> {
            val pm = context.packageManager
            return CATALOG.map { app ->
                val found = runCatching {
                    pm.getLaunchIntentForPackage(app.packageName) != null ||
                        pm.getPackageInfo(app.packageName, 0) != null
                }.getOrDefault(false)
                app.copy(installed = found)
            }
        }
    }
}

/** Live status of [PhoneCastService] observed by the UI and ViewModel. */
data class PhoneCastState(
    val projectionActive: Boolean = false,
    val curtainEnabled: Boolean = true,
    val curtainActive: Boolean = false,
    val capturing: Boolean = false,
    val captureTitle: String = "",
    val capturePages: Int = 0,
    val captureMaxPages: Int = 0,
    val targetPackage: String = RemoteReaderProtocol.DEFAULT_KINDLE_PACKAGE,
    val targetWidth: Int = PhoneCastFrameProcessor.TARGET_WIDTH,
    val targetHeight: Int = PhoneCastFrameProcessor.TARGET_HEIGHT,
    val statusNote: String? = null,
    val error: String? = null,
)

/**
 * Result produced when a Phone Cast batch capture completes (or is stopped with >= 1 page).
 */
data class PhoneCastBceResult(
    val jobId: String,
    val title: String,
    val pageCount: Int,
    val width: Int,
    val height: Int,
    val bceBytes: ByteArray,
    val thumbnailPng: ByteArray?,
)

/**
 * Foreground `mediaProjection` service for Local Phone App Casting (Kindle / Kobo / Libby):
 *  - Captures the phone screen via `MediaProjection` + `VirtualDisplay` + `ImageReader`
 *  - Crops status & navigation bars, aspect-fits into `480x800` (e.g. `411x800` centered with white margins),
 *    and runs sharp white-clip 1-bit conversion (`>= 215 -> white`)
 *  - Manages the OLED Black Curtain overlay (`#000000`, `screenBrightness = 0.01f`, instant dismiss on
 *    phone tap, ~100ms blink-hide on capture)
 *  - Auto-reopens the target reading app if it was backgrounded before injecting a page turn
 *  - Supports live single-frame preview/BMP AND batch capture encrypted into a device-bound `.bce` book
 */
class PhoneCastService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureLock = Mutex()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null

    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400
    private var screenDpi: Int = 420
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0

    private var curtainView: View? = null
    private val curtainDismissedByUser = AtomicBoolean(false)
    private var batchJob: Job? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopProjectionInternal("Screen capture stopped")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode != Activity.RESULT_OK || data == null) {
                    _state.update { it.copy(error = "Screen capture permission was not granted") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithType("Phone Cast ready")
                startProjection(resultCode, data)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        batchJob?.cancel()
        removeCurtainOverlay()
        releaseProjection()
        serviceScope.cancel()
        if (instance === this) instance = null
        _state.update {
            it.copy(
                projectionActive = false,
                curtainActive = false,
                capturing = false,
            )
        }
    }

    // --------------------------------------------------------- MediaProjection

    private fun startProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        measureDisplayMetrics()
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val proj = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull()
        if (proj == null) {
            _state.update { it.copy(error = "Could not start MediaProjection") }
            stopSelf()
            return
        }
        mediaProjection = proj
        val thread = HandlerThread("PhoneCastImage").apply { start() }
        imageThread = thread
        val readerHandler = Handler(thread.looper)

        // Android 14 requires registering a MediaProjection.Callback before createVirtualDisplay().
        proj.registerCallback(projectionCallback, mainHandler)

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "BluecarrelPhoneCast",
            screenWidth,
            screenHeight,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            readerHandler,
        )

        _state.update {
            it.copy(
                projectionActive = true,
                error = null,
                statusNote = "Screen capture ready (${screenWidth}×${screenHeight})",
            )
        }
    }

    private fun releaseProjection() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        }
        mediaProjection = null
        runCatching { imageThread?.quitSafely() }
        imageThread = null
    }

    private fun stopProjectionInternal(note: String) {
        batchJob?.cancel()
        removeCurtainOverlay()
        releaseProjection()
        _state.update {
            it.copy(
                projectionActive = false,
                curtainActive = false,
                capturing = false,
                statusNote = note,
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun stopAllAndFinish() {
        stopProjectionInternal("Phone Cast stopped")
    }

    private fun measureDisplayMetrics() {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            screenWidth = bounds.width().coerceAtLeast(320)
            screenHeight = bounds.height().coerceAtLeast(480)
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
            )
            topInsetPx = insets.top.coerceAtLeast(0)
            bottomInsetPx = insets.bottom.coerceAtLeast(0)
            screenDpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels.coerceAtLeast(320)
            screenHeight = dm.heightPixels.coerceAtLeast(480)
            screenDpi = dm.densityDpi.coerceAtLeast(160)
            topInsetPx = systemBarPx("status_bar_height")
            bottomInsetPx = systemBarPx("navigation_bar_height")
        }
    }

    private fun systemBarPx(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    // --------------------------------------------------- OLED Black Curtain

    private fun canDrawOverlay(): Boolean = Settings.canDrawOverlays(this)

    private suspend fun showCurtainOverlay(): Boolean = withContext(Dispatchers.Main) {
        if (!canDrawOverlay()) return@withContext false
        if (curtainView != null) {
            curtainView?.visibility = View.VISIBLE
            _state.update { it.copy(curtainActive = true) }
            return@withContext true
        }
        curtainDismissedByUser.set(false)
        val wm = getSystemService(WindowManager::class.java)
        val view = FrameLayout(this@PhoneCastService).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = false
            setOnClickListener {
                // Instant dismiss on phone tap so the user can always take control immediately.
                curtainDismissedByUser.set(true)
                removeCurtainOverlayNow()
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = CURTAIN_MIN_BRIGHTNESS
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val added = runCatching {
            wm.addView(view, params)
            curtainView = view
            _state.update { it.copy(curtainActive = true) }
            true
        }.getOrDefault(false)
        added
    }

    private fun removeCurtainOverlay() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeCurtainOverlayNow()
        } else {
            mainHandler.post { removeCurtainOverlayNow() }
        }
    }

    private fun removeCurtainOverlayNow() {
        val v = curtainView ?: return
        curtainView = null
        runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(v) }
        _state.update { it.copy(curtainActive = false) }
    }

    private suspend fun setCurtainVisible(visible: Boolean) = withContext(Dispatchers.Main) {
        val v = curtainView ?: return@withContext
        v.visibility = if (visible) View.VISIBLE else View.GONE
    }

    // ----------------------------------------------- Auto-reopen & Page Turn

    /**
     * Ensures [targetPackage] is in the foreground before turning a page or capturing.
     * Uses [PhoneCastAccessibilityService.foregroundPackage] to avoid unnecessary relaunches.
     */
    private suspend fun ensureTargetAppForeground(targetPackage: String): Boolean {
        if (targetPackage.isBlank()) return false
        val current = PhoneCastAccessibilityService.foregroundPackage.value
        if (current == targetPackage) return true
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)?.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        } ?: return false
        withContext(Dispatchers.Main) {
            runCatching { startActivity(launchIntent) }
        }
        delay(REOPEN_SETTLE_MS)
        return true
    }

    // --------------------------------------------------- Frame Capture Core

    /**
     * Captures a single clean packed 1-bit frame at `[targetWidth] × [targetHeight]`, temporarily
     * blink-hiding the OLED curtain (~100ms) when active so the underlying reading app renders cleanly.
     */
    suspend fun captureCleanFrame1Bit(
        targetWidth: Int = _state.value.targetWidth,
        targetHeight: Int = _state.value.targetHeight,
    ): ByteArray? = captureLock.withLock {
        val reader = imageReader ?: return@withLock null
        val outW = targetWidth.coerceIn(100, 4096)
        val outH = targetHeight.coerceIn(100, 4096)
        val hadCurtain = curtainView != null && !curtainDismissedByUser.get()
        if (hadCurtain) {
            setCurtainVisible(false)
            delay(CURTAIN_BLINK_MS)
        }
        try {
            val bitmap = acquireLatestBitmap(reader) ?: return@withLock null
            try {
                val packed = PhoneCastFrameProcessor.processBitmapTo1Bit(
                    src = bitmap,
                    topInsetPx = topInsetPx,
                    bottomInsetPx = bottomInsetPx,
                    targetWidth = outW,
                    targetHeight = outH,
                )
                _latestPacked1Bit.value = packed
                _latestPackedDimensions.value = outW to outH
                _latestPreviewFrame.value = PhoneCastFrameProcessor.packed1BitToBitmap(packed, outW, outH)
                return@withLock packed
            } finally {
                bitmap.recycle()
            }
        } finally {
            if (hadCurtain && !curtainDismissedByUser.get() && curtainView != null) {
                setCurtainVisible(true)
            }
        }
    }

    private suspend fun acquireLatestBitmap(reader: ImageReader): Bitmap? = withContext(Dispatchers.IO) {
        // Retry briefly if the virtual display hasn't pushed a fresh frame yet.
        var img: Image? = null
        for (attempt in 0 until 8) {
            img = runCatching { reader.acquireLatestImage() }.getOrNull()
            if (img != null) break
            delay(50L)
        }
        val acquired = img ?: return@withContext null
        try {
            val plane = acquired.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * acquired.width
            val fullWidth = acquired.width + rowPadding / pixelStride
            val rawBmp = Bitmap.createBitmap(fullWidth, acquired.height, Bitmap.Config.ARGB_8888)
            rawBmp.copyPixelsFromBuffer(buffer)
            if (fullWidth == acquired.width) {
                rawBmp
            } else {
                val cropped = Bitmap.createBitmap(rawBmp, 0, 0, acquired.width, acquired.height)
                rawBmp.recycle()
                cropped
            }
        } finally {
            acquired.close()
        }
    }

    // ----------------------------------------- Public Cast & Batch Workflows

    /**
     * Auto-reopens [targetPackage] if needed, optionally turns one page forward/backward via
     * [PhoneCastAccessibilityService], and captures a clean 1-bit frame at `[targetWidth] × [targetHeight]`.
     */
    suspend fun turnPageAndCapture(
        targetPackage: String,
        direction: Int = 0, // 0 = capture current, +1 = next page, -1 = previous page
        settleMs: Long = 650L,
        useCurtain: Boolean = _state.value.curtainEnabled,
        targetWidth: Int = _state.value.targetWidth,
        targetHeight: Int = _state.value.targetHeight,
    ): ByteArray? {
        if (!_state.value.projectionActive) {
            _state.update { it.copy(error = "Enable Screen Capture first") }
            return null
        }
        val outW = targetWidth.coerceIn(100, 4096)
        val outH = targetHeight.coerceIn(100, 4096)
        _state.update {
            it.copy(
                targetPackage = targetPackage,
                targetWidth = outW,
                targetHeight = outH,
                error = null,
            )
        }
        ensureTargetAppForeground(targetPackage)
        if (useCurtain && canDrawOverlay() && !curtainDismissedByUser.get()) {
            showCurtainOverlay()
        }
        if (direction != 0) {
            val acc = PhoneCastAccessibilityService.instance
            if (acc == null) {
                _state.update { it.copy(error = "Enable Bluecarrel Accessibility service to turn pages") }
                return null
            }
            val ok = if (direction > 0) {
                acc.tapNextPage(screenWidth, screenHeight)
            } else {
                acc.tapPreviousPage(screenWidth, screenHeight)
            }
            if (!ok) {
                _state.update { it.copy(error = "Page turn gesture was cancelled") }
                return null
            }
            delay(settleMs.coerceIn(250L, 5_000L))
        }
        return captureCleanFrame1Bit(targetWidth = outW, targetHeight = outH)
    }

    /**
     * Captures a multi-page book directly from [targetPackage] on the phone and encrypts all
     * pages into a device-bound BCE1 `.bce` container for [recipientPubKeyHex] at `[targetWidth] × [targetHeight]`.
     */
    fun startBatchCaptureToBce(
        targetPackage: String,
        title: String,
        recipientPubKeyHex: String,
        maxPages: Int = 200,
        paceMs: Long = 1_200L,
        useCurtain: Boolean = _state.value.curtainEnabled,
        targetWidth: Int = _state.value.targetWidth,
        targetHeight: Int = _state.value.targetHeight,
        onComplete: suspend (PhoneCastBceResult) -> Unit,
    ) {
        if (!_state.value.projectionActive) {
            _state.update { it.copy(error = "Grant Screen Capture permission first") }
            return
        }
        if (PhoneCastAccessibilityService.instance == null) {
            _state.update { it.copy(error = "Enable Accessibility service for automatic page turns") }
            return
        }
        if (!BceEncryptor.isValidRecipientPubKeyHex(recipientPubKeyHex)) {
            _state.update { it.copy(error = "Connect your paired reader once so its BCE1 device key is stored") }
            return
        }
        batchJob?.cancel()
        val safeTitle = title.trim().ifBlank { "Phone Cast Book" }
        val limit = maxPages.coerceIn(1, 2000)
        val pace = paceMs.coerceIn(450L, 10_000L)
        val outW = targetWidth.coerceIn(100, 4096)
        val outH = targetHeight.coerceIn(100, 4096)

        batchJob = serviceScope.launch {
            val pages = ArrayList<ByteArray>(minOf(limit, 64))
            var thumbPng: ByteArray? = null
            var lastDigest: ByteArray? = null
            var duplicateRun = 0
            curtainDismissedByUser.set(false)

            _state.update {
                it.copy(
                    capturing = true,
                    captureTitle = safeTitle,
                    capturePages = 0,
                    captureMaxPages = limit,
                    targetPackage = targetPackage,
                    targetWidth = outW,
                    targetHeight = outH,
                    error = null,
                    statusNote = "Opening reading app…",
                )
            }
            updateNotification("Capturing \"$safeTitle\" (0/$limit)…")

            try {
                if (!ensureTargetAppForeground(targetPackage)) {
                    _state.update { it.copy(error = "Could not launch selected reading app") }
                    return@launch
                }
                if (useCurtain && canDrawOverlay()) {
                    showCurtainOverlay()
                }
                // Brief pause after launch/curtain before page 0 capture.
                delay(400L)

                while (isActive && pages.size < limit) {
                    ensureTargetAppForeground(targetPackage)
                    val packed = captureCleanFrame1Bit(targetWidth = outW, targetHeight = outH)
                    if (packed == null) {
                        delay(300L)
                        continue
                    }
                    val digest = PhoneCastFrameProcessor.frameDigest(packed)
                    if (lastDigest != null && lastDigest.contentEquals(digest)) {
                        duplicateRun++
                        if (duplicateRun >= END_OF_BOOK_DUPLICATES) {
                            _state.update { it.copy(statusNote = "Reached end of book (${pages.size} pages)") }
                            break
                        }
                    } else {
                        duplicateRun = 0
                        lastDigest = digest
                        if (pages.isEmpty()) {
                            thumbPng = runCatching {
                                PhoneCastFrameProcessor.packed1BitToPngBytes(packed, outW, outH)
                            }.getOrNull()
                        }
                        pages += packed
                        _state.update {
                            it.copy(
                                capturePages = pages.size,
                                statusNote = "Captured ${pages.size} / $limit pages…",
                            )
                        }
                        updateNotification("Capturing \"$safeTitle\" (${pages.size}/$limit)…")
                    }

                    if (pages.size >= limit || !isActive) break

                    val acc = PhoneCastAccessibilityService.instance
                    if (acc == null) {
                        _state.update { it.copy(error = "Accessibility service disconnected") }
                        break
                    }
                    acc.tapNextPage(screenWidth, screenHeight)
                    delay(pace)
                }
            } catch (ce: CancellationException) {
                // User pressed Stop: still encrypt whatever pages were captured below.
            } catch (e: Exception) {
                _state.update { it.copy(error = "Capture error: ${e.message}") }
            } finally {
                removeCurtainOverlay()
                if (pages.isNotEmpty()) {
                    _state.update { it.copy(statusNote = "Encrypting ${pages.size} pages into BCE1 (.bce)…") }
                    runCatching {
                        val bceBytes = BceEncryptor.encryptPageBook(
                            recipientPubKeyHex = recipientPubKeyHex,
                            pages = pages,
                            width = outW,
                            height = outH,
                            title = safeTitle,
                            author = "",
                            compress = true,
                            complete = true,
                        )
                        val jobId = "phonecast_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
                        onComplete(
                            PhoneCastBceResult(
                                jobId = jobId,
                                title = safeTitle,
                                pageCount = pages.size,
                                width = outW,
                                height = outH,
                                bceBytes = bceBytes,
                                thumbnailPng = thumbPng,
                            )
                        )
                        _state.update {
                            it.copy(
                                capturing = false,
                                statusNote = "Encrypted ${pages.size} pages (${outW}×${outH}) into .bce (${bceBytes.size / 1024} KB)",
                            )
                        }
                    }.onFailure { e ->
                        _state.update {
                            it.copy(
                                capturing = false,
                                error = "BCE1 encryption failed: ${e.message}",
                            )
                        }
                    }
                } else {
                    _state.update { it.copy(capturing = false) }
                }
                updateNotification("Phone Cast ready")
            }
        }
    }

    fun stopBatchCapture() {
        batchJob?.cancel()
        batchJob = null
    }

    // ----------------------------------------------------------- Notifications

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Phone Cast",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Captures local reading apps for your Bluecarrel e-ink reader."
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PhoneCastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Bluecarrel Phone Cast")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun startForegroundWithType(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    companion object {
        private const val CHANNEL_ID = "phone_cast"
        private const val NOTIFICATION_ID = 4207
        private const val ACTION_START_PROJECTION = "dev.bluecarrel.app.cast.START_PROJECTION"
        private const val ACTION_STOP = "dev.bluecarrel.app.cast.STOP"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** Pure black OLED curtain brightness floor (1%). */
        const val CURTAIN_MIN_BRIGHTNESS = 0.01f
        /** Blink-hide window so SurfaceFlinger composites the underlying reading app cleanly. */
        const val CURTAIN_BLINK_MS = 100L
        /** Settle delay after relaunching a backgrounded reading app. */
        const val REOPEN_SETTLE_MS = 900L
        /** Consecutive identical frames before batch capture concludes end-of-book. */
        const val END_OF_BOOK_DUPLICATES = 3

        @Volatile
        var instance: PhoneCastService? = null
            private set

        private val _state = MutableStateFlow(PhoneCastState())
        val state: StateFlow<PhoneCastState> = _state.asStateFlow()

        private val _latestPreviewFrame = MutableStateFlow<Bitmap?>(null)
        val latestPreviewFrame: StateFlow<Bitmap?> = _latestPreviewFrame.asStateFlow()

        private val _latestPacked1Bit = MutableStateFlow<ByteArray?>(null)
        val latestPacked1Bit: StateFlow<ByteArray?> = _latestPacked1Bit.asStateFlow()

        private val _latestPackedDimensions = MutableStateFlow(
            PhoneCastFrameProcessor.TARGET_WIDTH to PhoneCastFrameProcessor.TARGET_HEIGHT
        )
        val latestPackedDimensions: StateFlow<Pair<Int, Int>> = _latestPackedDimensions.asStateFlow()

        fun startWithProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, PhoneCastService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            instance?.stopAllAndFinish() ?: run {
                val intent = Intent(context, PhoneCastService::class.java).setAction(ACTION_STOP)
                runCatching { context.stopService(intent) }
            }
        }

        fun setCurtainEnabled(enabled: Boolean) {
            _state.update { it.copy(curtainEnabled = enabled) }
            if (!enabled) {
                instance?.removeCurtainOverlay()
            }
        }

        fun setTargetPackage(pkg: String) {
            _state.update { it.copy(targetPackage = pkg) }
        }

        fun setTargetDimensions(width: Int, height: Int) {
            val w = width.coerceIn(100, 4096)
            val h = height.coerceIn(100, 4096)
            _state.update { it.copy(targetWidth = w, targetHeight = h) }
        }
    }
}
