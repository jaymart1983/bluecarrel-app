package dev.bluecarrel.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Display geometry and text-sizing settings reported by the Remote Reader bridge. */
data class RemoteDisplayConfig(
    val width: Int = 480,
    val height: Int = 800,
    val dpi: Int = 220,
    val fontScale: Float = 1.0f,
) {
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 480f / 800f
}

/** Named display presets matching target e-ink hardware. */
data class RemoteDisplayProfile(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val dpi: Int,
) {
    companion object {
        val X4_PRO = RemoteDisplayProfile("x4pro", "X4 Pro 480×800", 480, 800, 220)
        val READER_6 = RemoteDisplayProfile("reader6", "6\" Reader 1072×1448", 1072, 1448, 300)
        val PRESETS = listOf(X4_PRO, READER_6)

        /**
         * Builds a "Paired Reader" profile automatically sized to the paired reader's
         * `screen_width × screen_height` (falling back to `480×800` when unknown).
         */
        fun forPairedReader(hardware: ReaderHardwareInfo): RemoteDisplayProfile {
            val w = hardware.effectiveWidth
            val h = hardware.effectiveHeight
            val dpi = when {
                w >= 800 || h >= 1200 -> 300
                w >= 540 || h >= 960 -> 240
                else -> 220
            }
            return RemoteDisplayProfile(
                id = "paired",
                label = "Paired Reader (${w}×${h})",
                width = w,
                height = h,
                dpi = dpi,
            )
        }

        /**
         * Returns the reader profile presets for the CarrelCast UI, putting the dynamic
         * "Paired Reader" profile first and keeping standard presets with distinct dimensions.
         */
        fun presetsFor(hardware: ReaderHardwareInfo): List<RemoteDisplayProfile> {
            val paired = forPairedReader(hardware)
            val others = PRESETS.filterNot { it.width == paired.width && it.height == paired.height }
            return listOf(paired) + others
        }
    }
}

/** An Android reading app reported by `GET /api/status`. */
data class RemoteAppEntry(
    val id: String,
    val label: String,
    val packageName: String,
    val installed: Boolean,
)

/** Summary of a capture job on the Remote Reader bridge. */
data class RemoteCaptureJob(
    val jobId: String,
    val title: String,
    val status: String,
    val complete: Boolean,
    val width: Int,
    val height: Int,
    val pagesCaptured: Int,
    val error: String? = null,
    val createdAt: String? = null,
)

/** A single captured page entry inside a job manifest. */
data class RemoteCapturePageEntry(
    val index: Int,
    val sha256: String,
    val bytes: Int,
)

/** Manifest returned by `GET /api/capture/{jobId}/manifest`. */
data class RemoteCaptureManifest(
    val jobId: String,
    val title: String,
    val status: String,
    val complete: Boolean,
    val width: Int,
    val height: Int,
    val pagesCaptured: Int,
    val pages: List<RemoteCapturePageEntry>,
    val error: String? = null,
)

/** Response from `GET /health`. */
data class RemoteHealth(
    val ok: Boolean,
    val adbConnected: Boolean,
    val mode: String,
    val display: RemoteDisplayConfig,
    val activeCapture: RemoteCaptureJob?,
)

/** Response from `GET /api/status`. */
data class RemoteStatus(
    val adbConnected: Boolean,
    val mode: String,
    val display: RemoteDisplayConfig,
    val apps: List<RemoteAppEntry>,
    val activeCapture: RemoteCaptureJob?,
    val jobs: List<RemoteCaptureJob>,
)

/** Touch, key, text, and app-launch events accepted by WS `/api/stream` and `POST /api/input`. */
sealed class RemoteInput {
    abstract fun toJson(): JSONObject

    data class Tap(val x: Int, val y: Int) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "tap")
            put("x", x)
            put("y", y)
        }
    }

    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int = 220,
    ) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "swipe")
            put("x1", x1)
            put("y1", y1)
            put("x2", x2)
            put("y2", y2)
            put("durationMs", durationMs.coerceIn(50, 2000))
        }
    }

    data class Key(val keycode: Int) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "key")
            put("keycode", keycode)
        }
    }

    data class Text(val text: String) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "text")
            put("text", text)
        }
    }

    data class Launch(val packageName: String) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "launch")
            put("package", packageName)
        }
    }
}

/**
 * Pure protocol helpers, coordinate transforms, clamping, URL construction, and JSON
 * parsers for the Unraid Remote Reader bridge. Kept free of Android framework calls
 * so every rule is unit-testable on the JVM.
 */
object RemoteReaderProtocol {
    const val MIN_FONT_SCALE = 0.70f
    const val MAX_FONT_SCALE = 2.00f
    const val FONT_SCALE_STEP = 0.10f
    const val MIN_DPI = 120
    const val MAX_DPI = 480
    const val DPI_STEP = 20

    const val KEYCODE_HOME = 3
    const val KEYCODE_BACK = 4
    const val KEYCODE_VOL_UP = 24
    const val KEYCODE_VOL_DOWN = 25

    const val TURN_TAP_RIGHT = "tap_right"
    const val TURN_VOLUME_DOWN = "volume_down"

    const val FORMAT_1BIT_ZLIB = "1bit_zlib"
    const val FORMAT_1BIT_RAW = "1bit_raw"
    const val FORMAT_PNG = "png"

    const val DEFAULT_KINDLE_PACKAGE = "com.amazon.kindle"
    const val DEFAULT_KOBO_PACKAGE = "com.kobobooks.android"
    const val DEFAULT_LIBBY_PACKAGE = "com.overdrive.mobile.android.libby"
    const val DEFAULT_AURORA_PACKAGE = "com.aurora.store"

    const val RENDER_MODE_TEXT = "text"
    const val RENDER_MODE_DITHER = "dither"

    /** Builds the JSON body for `POST /api/capture/start`, including optional BCE1 recipient key. */
    fun buildStartCapturePayload(
        title: String? = null,
        author: String? = null,
        paceMs: Int = 900,
        maxPages: Int = 500,
        turnMethod: String = TURN_TAP_RIGHT,
        recipientPubKey: String? = null,
        renderMode: String? = null,
    ): JSONObject = JSONObject().apply {
        title?.trim()?.takeIf { it.isNotEmpty() }?.let { put("title", it) }
        author?.trim()?.takeIf { it.isNotEmpty() }?.let { put("author", it) }
        put("paceMs", paceMs.coerceIn(250, 10_000))
        put("maxPages", maxPages.coerceIn(1, 5000))
        put("turnMethod", turnMethod)
        recipientPubKey?.trim()?.lowercase()?.takeIf { BceEncryptor.isValidRecipientPubKeyHex(it) }?.let {
            put("recipientPubKey", it)
        }
        renderMode?.trim()?.lowercase()?.takeIf { it == RENDER_MODE_TEXT || it == RENDER_MODE_DITHER }?.let {
            put("renderMode", it)
        }
    }

    /** Clamps [value] to [MIN_FONT_SCALE]..[MAX_FONT_SCALE] and rounds to 2 decimal places. */
    fun clampFontScale(value: Float): Float {
        if (!value.isFinite()) return 1.0f
        val clamped = value.coerceIn(MIN_FONT_SCALE, MAX_FONT_SCALE)
        return (clamped * 100f).roundToInt() / 100f
    }

    /** Clamps display density to [MIN_DPI]..[MAX_DPI]. */
    fun clampDpi(value: Int): Int = value.coerceIn(MIN_DPI, MAX_DPI)

    /**
     * Maps a pointer position ([viewX], [viewY]) inside a Compose box of size
     * ([viewWidth], [viewHeight]) rendering a ContentScale.Fit remote image of
     * ([deviceWidth], [deviceHeight]) into exact remote pixel coordinates.
     */
    fun mapViewToDevice(
        viewX: Float,
        viewY: Float,
        viewWidth: Float,
        viewHeight: Float,
        deviceWidth: Int,
        deviceHeight: Int,
    ): Pair<Int, Int> {
        val dw = deviceWidth.coerceAtLeast(1)
        val dh = deviceHeight.coerceAtLeast(1)
        if (viewWidth <= 0f || viewHeight <= 0f) return 0 to 0

        val scale = minOf(viewWidth / dw.toFloat(), viewHeight / dh.toFloat())
        val renderedW = dw * scale
        val renderedH = dh * scale
        val offsetX = (viewWidth - renderedW) / 2f
        val offsetY = (viewHeight - renderedH) / 2f

        val normX = ((viewX - offsetX) / renderedW).coerceIn(0f, 1f)
        val normY = ((viewY - offsetY) / renderedH).coerceIn(0f, 1f)

        val devX = (normX * (dw - 1)).roundToInt().coerceIn(0, dw - 1)
        val devY = (normY * (dh - 1)).roundToInt().coerceIn(0, dh - 1)
        return devX to devY
    }

    /** Builds the WebSocket URL for `/api/stream`, converting `http(s)` to `ws(s)`. */
    fun buildStreamUrl(
        baseUrl: String,
        token: String = "",
        format: String = "jpeg",
        quality: Int = 75,
        fps: Int = 4,
        preview1bit: Boolean = false,
    ): String {
        val parsed = baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid Remote Reader URL")
        val built = parsed.newBuilder()
            .addPathSegments("api/stream")
            .addQueryParameter("format", format)
            .addQueryParameter("quality", quality.coerceIn(10, 100).toString())
            .addQueryParameter("fps", fps.coerceIn(1, 15).toString())
            .addQueryParameter("preview1bit", if (preview1bit) "1" else "0")
            .apply {
                val t = token.trim()
                if (t.isNotEmpty()) addQueryParameter("token", t)
            }
            .build()
            .toString()
        return when {
            built.startsWith("https://", ignoreCase = true) -> "wss://" + built.substring(8)
            built.startsWith("http://", ignoreCase = true) -> "ws://" + built.substring(7)
            else -> built
        }
    }

    fun parseDisplay(obj: JSONObject?): RemoteDisplayConfig {
        if (obj == null) return RemoteDisplayConfig()
        val width = obj.optInt("width", 480).coerceAtLeast(1)
        val height = obj.optInt("height", 800).coerceAtLeast(1)
        val dpi = clampDpi(obj.optInt("dpi", 220))
        val fontScale = clampFontScale(obj.optDouble("fontScale", 1.0).toFloat())
        return RemoteDisplayConfig(width = width, height = height, dpi = dpi, fontScale = fontScale)
    }

    fun parseDisplayEnvelope(json: String): RemoteDisplayConfig {
        val root = JSONObject(json)
        val nested = root.optJSONObject("display")
        return parseDisplay(nested ?: root)
    }

    fun parseApp(obj: JSONObject): RemoteAppEntry? {
        val pkg = obj.optString("package").trim()
        val id = obj.optString("id").trim().ifEmpty { pkg }
        if (pkg.isEmpty() && id.isEmpty()) return null
        val label = obj.optString("label").trim().ifEmpty { id }
        return RemoteAppEntry(
            id = id,
            label = label,
            packageName = pkg,
            installed = obj.optBoolean("installed", false),
        )
    }

    fun parseJob(obj: JSONObject?): RemoteCaptureJob? {
        if (obj == null) return null
        val jobId = obj.optString("jobId").trim()
        if (jobId.isEmpty()) return null
        val status = obj.optString("status", "capturing").trim().ifEmpty { "capturing" }
        val complete = obj.optBoolean("complete", status.equals("complete", ignoreCase = true))
        val err = obj.optString("error").trim().takeIf { it.isNotEmpty() && it != "null" }
        val created = obj.optString("createdAt").trim().takeIf { it.isNotEmpty() && it != "null" }
        return RemoteCaptureJob(
            jobId = jobId,
            title = obj.optString("title").trim().ifEmpty { jobId },
            status = status,
            complete = complete,
            width = obj.optInt("width", 480).coerceAtLeast(1),
            height = obj.optInt("height", 800).coerceAtLeast(1),
            pagesCaptured = obj.optInt("pagesCaptured", 0).coerceAtLeast(0),
            error = err,
            createdAt = created,
        )
    }

    fun parseHealth(json: String): RemoteHealth {
        val root = JSONObject(json)
        return RemoteHealth(
            ok = root.optBoolean("ok", true),
            adbConnected = root.optBoolean("adbConnected", false),
            mode = root.optString("mode", "idle").trim().ifEmpty { "idle" },
            display = parseDisplay(root.optJSONObject("display")),
            activeCapture = parseJob(root.optJSONObject("activeCapture")),
        )
    }

    fun parseStatus(json: String): RemoteStatus {
        val root = JSONObject(json)
        val appsArr = root.optJSONArray("apps") ?: JSONArray()
        val apps = buildList {
            for (i in 0 until appsArr.length()) {
                appsArr.optJSONObject(i)?.let(::parseApp)?.let(::add)
            }
        }
        val jobsArr = root.optJSONArray("jobs") ?: JSONArray()
        val jobs = buildList {
            for (i in 0 until jobsArr.length()) {
                parseJob(jobsArr.optJSONObject(i))?.let(::add)
            }
        }
        return RemoteStatus(
            adbConnected = root.optBoolean("adbConnected", false),
            mode = root.optString("mode", "idle").trim().ifEmpty { "idle" },
            display = parseDisplay(root.optJSONObject("display")),
            apps = apps,
            activeCapture = parseJob(root.optJSONObject("activeCapture")),
            jobs = jobs,
        )
    }

    fun parseJobsList(json: String): List<RemoteCaptureJob> {
        val trimmed = json.trim()
        val arr = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("jobs") ?: JSONArray()
        }
        return buildList {
            for (i in 0 until arr.length()) {
                parseJob(arr.optJSONObject(i))?.let(::add)
            }
        }
    }

    fun parseManifest(json: String): RemoteCaptureManifest {
        val root = JSONObject(json)
        val jobId = root.optString("jobId").trim()
        require(jobId.isNotEmpty()) { "Manifest missing jobId" }
        val status = root.optString("status", "capturing").trim().ifEmpty { "capturing" }
        val complete = root.optBoolean("complete", status.equals("complete", ignoreCase = true))
        val pagesArr = root.optJSONArray("pages") ?: JSONArray()
        val pages = buildList {
            for (i in 0 until pagesArr.length()) {
                val p = pagesArr.optJSONObject(i) ?: continue
                val idx = p.optInt("index", -1)
                if (idx < 0) continue
                add(
                    RemoteCapturePageEntry(
                        index = idx,
                        sha256 = p.optString("sha256", "").trim(),
                        bytes = p.optInt("bytes", 0).coerceAtLeast(0),
                    )
                )
            }
        }.sortedBy { it.index }
        val err = root.optString("error").trim().takeIf { it.isNotEmpty() && it != "null" }
        return RemoteCaptureManifest(
            jobId = jobId,
            title = root.optString("title").trim().ifEmpty { jobId },
            status = status,
            complete = complete,
            width = root.optInt("width", 480).coerceAtLeast(1),
            height = root.optInt("height", 800).coerceAtLeast(1),
            pagesCaptured = maxOf(root.optInt("pagesCaptured", 0), pages.size),
            pages = pages,
            error = err,
        )
    }
}

/**
 * Active WebSocket live-preview session. Decodes incoming binary frames off the main thread
 * while dropping stale frames if decoding lags behind the server's FPS.
 */
class RemoteStreamSession internal constructor(
    private val ws: WebSocket,
    private val closed: AtomicBoolean,
) {
    /** True when the socket is open and accepted the JSON input payload. */
    fun sendInput(input: RemoteInput): Boolean {
        if (closed.get()) return false
        return runCatching { ws.send(input.toJson().toString()) }.getOrDefault(false)
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { ws.close(1000, "client closed") }
            runCatching { ws.cancel() }
        }
    }
}

/**
 * HTTP + WebSocket client for the Unraid `bluecarrel-remote-bridge` service.
 */
class RemoteReaderClient(
    private val http: OkHttpClient,
    baseUrl: String,
    token: String = "",
) {
    private val base: String = baseUrl.trim().trimEnd('/')
    private val bearer: String = token.trim()

    init {
        require(HttpGuard.isRemoteReaderUrl(base)) { REMOTE_URL_REQUIRED }
    }

    private fun requestBuilder(path: String): Request.Builder {
        val url = if (path.startsWith("/")) "$base$path" else "$base/$path"
        return Request.Builder()
            .url(url)
            .apply {
                if (bearer.isNotEmpty()) header("Authorization", "Bearer $bearer")
            }
    }

    private fun jsonBody(obj: JSONObject) =
        obj.toString().toRequestBody(JSON_MEDIA_TYPE)

    private fun checkOk(resp: Response, what: String) {
        if (!resp.isSuccessful) {
            val detail = runCatching { HttpGuard.string(resp, 4096, what) }
                .getOrDefault("")
                .let { raw ->
                    runCatching { JSONObject(raw).optString("error").ifBlank { raw } }
                        .getOrDefault(raw)
                }
                .trim()
                .take(160)
            val suffix = if (detail.isNotEmpty()) ": $detail" else ""
            throw IOException("$what failed (HTTP ${resp.code})$suffix")
        }
    }

    suspend fun health(): RemoteHealth = withContext(Dispatchers.IO) {
        val req = requestBuilder("/health").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Health check")
            RemoteReaderProtocol.parseHealth(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "health")
            )
        }
    }

    suspend fun status(): RemoteStatus = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/status").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Status")
            RemoteReaderProtocol.parseStatus(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "status")
            )
        }
    }

    suspend fun fetchFrameBytes(preview1bit: Boolean): ByteArray = withContext(Dispatchers.IO) {
        val flag = if (preview1bit) "1" else "0"
        val req = requestBuilder("/api/frame.png?preview1bit=$flag").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Frame fetch")
            HttpGuard.bytes(resp, HttpGuard.REMOTE_FRAME_MAX, "frame")
        }
    }

    suspend fun fetchFrameBitmap(preview1bit: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = fetchFrameBytes(preview1bit)
        if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    suspend fun sendInput(input: RemoteInput) = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/input")
            .post(jsonBody(input.toJson()))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Input")
        }
    }

    suspend fun setTextSize(
        fontScale: Float? = null,
        dpi: Int? = null,
        action: String? = null,
    ): RemoteDisplayConfig = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            fontScale?.let { put("fontScale", RemoteReaderProtocol.clampFontScale(it).toDouble()) }
            dpi?.let { put("dpi", RemoteReaderProtocol.clampDpi(it)) }
            action?.takeIf { it.isNotBlank() }?.let { put("action", it) }
        }
        val req = requestBuilder("/api/display/text-size")
            .post(jsonBody(payload))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Text size")
            RemoteReaderProtocol.parseDisplayEnvelope(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "text-size")
            )
        }
    }

    suspend fun setDisplayProfile(
        width: Int,
        height: Int,
        dpi: Int,
    ): RemoteDisplayConfig = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("width", width.coerceAtLeast(100))
            put("height", height.coerceAtLeast(100))
            put("dpi", RemoteReaderProtocol.clampDpi(dpi))
        }
        val req = requestBuilder("/api/display/profile")
            .post(jsonBody(payload))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Display profile")
            RemoteReaderProtocol.parseDisplayEnvelope(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "display-profile")
            )
        }
    }

    suspend fun startCapture(
        title: String? = null,
        paceMs: Int = 900,
        maxPages: Int = 500,
        turnMethod: String = RemoteReaderProtocol.TURN_TAP_RIGHT,
        recipientPubKey: String? = null,
        author: String? = null,
        renderMode: String? = null,
    ): RemoteCaptureJob = withContext(Dispatchers.IO) {
        val payload = RemoteReaderProtocol.buildStartCapturePayload(
            title = title,
            author = author,
            paceMs = paceMs,
            maxPages = maxPages,
            turnMethod = turnMethod,
            recipientPubKey = recipientPubKey,
            renderMode = renderMode,
        )
        val req = requestBuilder("/api/capture/start")
            .post(jsonBody(payload))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Start capture")
            val body = HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "capture-start")
            val root = JSONObject(body)
            RemoteReaderProtocol.parseJob(root.optJSONObject("job") ?: root)
                ?: throw IOException("Server returned an invalid capture job")
        }
    }

    suspend fun stopCapture(jobId: String? = null) = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            jobId?.takeIf { it.isNotBlank() }?.let { put("jobId", it) }
        }
        val req = requestBuilder("/api/capture/stop")
            .post(jsonBody(payload))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Stop capture")
        }
    }

    suspend fun pauseCapture(jobId: String): RemoteCaptureJob? = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId/pause")
            .post(jsonBody(JSONObject()))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Pause capture")
            val body = runCatching { HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "capture-pause") }
                .getOrDefault("")
            if (body.isBlank()) null
            else runCatching {
                val root = JSONObject(body)
                RemoteReaderProtocol.parseJob(root.optJSONObject("job") ?: root)
            }.getOrNull()
        }
    }

    suspend fun resumeCapture(jobId: String): RemoteCaptureJob? = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId/resume")
            .post(jsonBody(JSONObject()))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Resume capture")
            val body = runCatching { HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "capture-resume") }
                .getOrDefault("")
            if (body.isBlank()) null
            else runCatching {
                val root = JSONObject(body)
                RemoteReaderProtocol.parseJob(root.optJSONObject("job") ?: root)
            }.getOrNull()
        }
    }

    suspend fun listJobs(): List<RemoteCaptureJob> = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/capture/jobs").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Capture jobs")
            RemoteReaderProtocol.parseJobsList(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "capture-jobs")
            )
        }
    }

    suspend fun getManifest(jobId: String): RemoteCaptureManifest = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId/manifest").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Capture manifest")
            RemoteReaderProtocol.parseManifest(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "capture-manifest")
            )
        }
    }

    suspend fun downloadPage(
        jobId: String,
        index: Int,
        format: String = RemoteReaderProtocol.FORMAT_1BIT_ZLIB,
    ): ByteArray = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId/pages/$index?format=$format").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Page $index download")
            HttpGuard.bytes(resp, HttpGuard.REMOTE_PAGE_MAX, "page $index")
        }
    }

    /**
     * Downloads the encrypted BCE1 book container (`GET /api/capture/{jobId}/book.bce`) as
     * opaque ciphertext. Returns null if the server has no `.bce` file for this job (HTTP 404).
     */
    suspend fun downloadBceBook(jobId: String): ByteArray? = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId/book.bce")
            .header("Accept", "application/octet-stream")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404 || resp.code == 409) return@withContext null
            checkOk(resp, "BCE1 book download")
            val bytes = HttpGuard.bytes(resp, HttpGuard.BOOK_MAX, "book.bce")
            bytes.takeIf { it.isNotEmpty() }
        }
    }

    suspend fun deleteJob(jobId: String) = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(jobId)
        val req = requestBuilder("/api/capture/$safeId").delete().build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return@use
            checkOk(resp, "Delete job")
        }
    }

    /**
     * Opens a WebSocket stream to `/api/stream`. Binary image frames are decoded on
     * [Dispatchers.IO] via [scope]; overlapping frames are dropped while a decode is in flight.
     */
    fun openStream(
        scope: CoroutineScope,
        preview1bit: Boolean,
        fps: Int = 4,
        quality: Int = 75,
        onOpen: () -> Unit,
        onFrame: (Bitmap) -> Unit,
        onClosed: (reason: String?) -> Unit,
    ): RemoteStreamSession {
        val wsUrl = RemoteReaderProtocol.buildStreamUrl(
            baseUrl = base,
            token = bearer,
            format = "jpeg",
            quality = quality,
            fps = fps,
            preview1bit = preview1bit,
        )
        val req = Request.Builder()
            .url(wsUrl)
            .apply {
                if (bearer.isNotEmpty()) header("Authorization", "Bearer $bearer")
            }
            .build()
        val closed = AtomicBoolean(false)
        val decoding = AtomicBoolean(false)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!closed.get()) onOpen()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (closed.get()) return
                if (!decoding.compareAndSet(false, true)) return
                val raw = bytes.toByteArray()
                scope.launch(Dispatchers.IO) {
                    try {
                        if (!closed.get() && raw.isNotEmpty()) {
                            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                            if (bmp != null && !closed.get()) {
                                onFrame(bmp)
                            }
                        }
                    } finally {
                        decoding.set(false)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.compareAndSet(false, true)) {
                    onClosed(reason.ifBlank { null })
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.compareAndSet(false, true)) {
                    val msg = t.message ?: response?.message ?: "Stream disconnected"
                    onClosed(msg)
                }
            }
        }

        val ws = http.newWebSocket(req, listener)
        return RemoteStreamSession(ws, closed)
    }

    private fun encodeSegment(segment: String): String =
        java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
