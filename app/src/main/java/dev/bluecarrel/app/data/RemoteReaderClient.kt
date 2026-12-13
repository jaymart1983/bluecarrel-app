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

/** An Android reading app reported by legacy `GET /api/status` servers. */
data class RemoteAppEntry(
    val id: String,
    val label: String,
    val packageName: String,
    val installed: Boolean,
)

/** A supported reader site reported by `GET /api/status` (or mapped from legacy `apps`). */
data class RemoteReaderSite(
    val id: String,
    val label: String,
    val url: String = "",
    val turnMethod: String = RemoteReaderProtocol.TURN_ARROW_RIGHT,
) {
    /** Identifier sent in `{"type":"launch","package":...}` for both Chromium sites and legacy apps. */
    val launchTarget: String
        get() {
            val u = url.trim()
            val isLegacyPackage = u.isNotEmpty() &&
                !u.startsWith("http://", ignoreCase = true) &&
                !u.startsWith("https://", ignoreCase = true) &&
                '.' in u
            return if (isLegacyPackage) u else id.trim().ifEmpty { u }
        }
}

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
    val encrypted: Boolean = false,
    val bceReady: Boolean = false,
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
    val encrypted: Boolean = false,
    val bceReady: Boolean = false,
)

/** Response from `GET /health`. */
data class RemoteHealth(
    val ok: Boolean,
    val adbConnected: Boolean,
    val mode: String,
    val display: RemoteDisplayConfig,
    val activeCapture: RemoteCaptureJob?,
    val browserReady: Boolean = adbConnected,
    val backend: String? = null,
) {
    /** True when either the Chromium browser backend or a legacy ADB target is ready. */
    val isReady: Boolean get() = browserReady || adbConnected
}

/** Response from `GET /api/status`. */
data class RemoteStatus(
    val adbConnected: Boolean,
    val mode: String,
    val display: RemoteDisplayConfig,
    val apps: List<RemoteAppEntry>,
    val activeCapture: RemoteCaptureJob?,
    val jobs: List<RemoteCaptureJob>,
    val browserReady: Boolean = adbConnected,
    val backend: String? = null,
    val currentUrl: String? = null,
    val pageTitle: String? = null,
    val sites: List<RemoteReaderSite> = emptyList(),
) {
    /** True when either the Chromium browser backend or a legacy ADB target is ready. */
    val isReady: Boolean get() = browserReady || adbConnected
}

/** A book entry returned by CarrelCast `GET /api/catalog` or `POST /api/catalog/sync`. */
data class CarrelCastCatalogBook(
    val id: String,
    val site: String,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val openUrl: String? = null,
    val status: String = "available",
    val jobId: String? = null,
    val pagesCaptured: Int = 0,
    val complete: Boolean = false,
    val encrypted: Boolean = false,
)

/** Response from CarrelCast `GET /api/catalog` or `POST /api/catalog/sync`. */
data class CarrelCastCatalogResponse(
    val books: List<CarrelCastCatalogBook>,
    val lastSyncedAt: String? = null,
    val currentSite: String? = null,
)

/** Focused text-field state reported by CarrelCast over `WS /api/stream` or `POST /api/input`. */
data class RemoteInputFocus(
    val focused: Boolean,
    val inputType: String = "text",
    val placeholder: String = "",
    val seq: Long = 0L,
)

/** Touch, key, text, navigation, and launch events accepted by WS `/api/stream` and `POST /api/input`. */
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

    data class Navigate(val url: String) : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "navigate")
            put("url", url)
        }
    }

    data object Reload : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "reload")
        }
    }

    data object Back : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "back")
        }
    }

    data object Forward : RemoteInput() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "forward")
        }
    }
}

/** Tap-zone actions mirrored from the X4 Pro 4×4 reader grid (`ReaderUtils.h`). */
enum class X4ReaderTapAction {
    PREV_PAGE,
    NEXT_PAGE,
    TOP_MENU,
    READER_MENU,
}

/**
 * Pure protocol helpers, coordinate transforms, clamping, URL construction, and JSON
 * parsers for the CarrelCast server. Kept free of Android framework calls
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
    const val KEY_ENTER = 66
    const val KEY_BACKSPACE = 67
    const val KEYCODE_ENTER = KEY_ENTER
    const val KEYCODE_BACKSPACE = KEY_BACKSPACE

    const val TURN_ARROW_RIGHT = "arrow_right"
    const val TURN_TAP_RIGHT = "tap_right"
    const val TURN_VOLUME_DOWN = "volume_down"

    const val BACKEND_CHROMIUM = "chromium"

    const val FORMAT_1BIT_ZLIB = "1bit_zlib"
    const val FORMAT_1BIT_RAW = "1bit_raw"
    const val FORMAT_PNG = "png"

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

    /**
     * Maps a tap at ([x], [y]) inside a reader surface of size ([width], [height])
     * using the exact 4×4 tap grid from the X4 Pro firmware (`ReaderUtils.h`):
     *
     * - Left column (0..W/4, full height): [X4ReaderTapAction.PREV_PAGE] (or NEXT when inverted)
     * - Right column (3W/4..W, full height): [X4ReaderTapAction.NEXT_PAGE] (or PREV when inverted)
     * - Top center (W/4..3W/4, 0..H/4): [X4ReaderTapAction.TOP_MENU]
     * - Middle center (W/4..3W/4, H/4..3H/4): [X4ReaderTapAction.NEXT_PAGE]
     * - Bottom center (W/4..3W/4, 3H/4..H): [X4ReaderTapAction.READER_MENU]
     */
    fun mapX4ReaderTapZone(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        invertedTap: Boolean = false,
    ): X4ReaderTapAction {
        if (width <= 0f || height <= 0f) return X4ReaderTapAction.NEXT_PAGE
        val col = width / 4f
        val row = height / 4f
        val rightCol = width - col
        val bottomRow = height - row

        val clampedX = x.coerceIn(0f, width)
        val clampedY = y.coerceIn(0f, height)

        if (clampedX < col) {
            return if (invertedTap) X4ReaderTapAction.NEXT_PAGE else X4ReaderTapAction.PREV_PAGE
        }
        if (clampedX >= rightCol) {
            return if (invertedTap) X4ReaderTapAction.PREV_PAGE else X4ReaderTapAction.NEXT_PAGE
        }
        return when {
            clampedY < row -> X4ReaderTapAction.TOP_MENU
            clampedY >= bottomRow -> X4ReaderTapAction.READER_MENU
            else -> X4ReaderTapAction.NEXT_PAGE
        }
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

    private fun optNonBlankString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    /** Normalizes a user-typed URL (adding `https://` when omitted) and verifies it is http(s). */
    fun normalizeUserUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        val parsed = candidate.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return parsed.toString()
    }

    /** Matches [currentUrl] against server-advertised [sites] by URL prefix or host. */
    fun matchActiveSite(sites: List<RemoteReaderSite>, currentUrl: String?): RemoteReaderSite? {
        val cur = currentUrl?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val curHost = runCatching { cur.toHttpUrlOrNull()?.host?.lowercase() }.getOrNull()
        return sites.firstOrNull { site ->
            val u = site.url.trim().lowercase().trimEnd('/')
            u.isNotEmpty() && (u.startsWith("http://") || u.startsWith("https://")) && cur.startsWith(u)
        } ?: if (!curHost.isNullOrEmpty()) {
            sites.firstOrNull { site ->
                val siteHost = runCatching { site.url.trim().toHttpUrlOrNull()?.host?.lowercase() }.getOrNull()
                !siteHost.isNullOrEmpty() && (
                    curHost == siteHost ||
                        curHost.endsWith(".$siteHost") ||
                        siteHost.endsWith(".$curHost")
                    )
            }
        } else {
            null
        }
    }

    /** Chooses the default capture turn method for the active site and server backend. */
    fun defaultTurnMethod(backend: String?, activeSite: RemoteReaderSite? = null): String {
        activeSite?.turnMethod?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return if (backend.equals(BACKEND_CHROMIUM, ignoreCase = true)) {
            TURN_ARROW_RIGHT
        } else {
            TURN_TAP_RIGHT
        }
    }

    fun parseApp(obj: JSONObject): RemoteAppEntry? {
        val pkg = optNonBlankString(obj, "package").orEmpty()
        val id = optNonBlankString(obj, "id") ?: pkg
        if (pkg.isEmpty() && id.isEmpty()) return null
        val label = optNonBlankString(obj, "label") ?: id
        return RemoteAppEntry(
            id = id,
            label = label,
            packageName = pkg,
            installed = obj.optBoolean("installed", false),
        )
    }

    fun parseSite(obj: JSONObject): RemoteReaderSite? {
        val url = optNonBlankString(obj, "url").orEmpty()
        val pkg = optNonBlankString(obj, "package").orEmpty()
        val id = optNonBlankString(obj, "id") ?: pkg.ifEmpty { url }
        if (id.isEmpty() && url.isEmpty()) return null
        val label = optNonBlankString(obj, "label") ?: id
        val turnMethod = optNonBlankString(obj, "turnMethod")
            ?: if (url.isNotEmpty()) TURN_ARROW_RIGHT else TURN_TAP_RIGHT
        return RemoteReaderSite(
            id = id,
            label = label,
            url = url.ifEmpty { pkg },
            turnMethod = turnMethod,
        )
    }

    fun parseJob(obj: JSONObject?): RemoteCaptureJob? {
        if (obj == null) return null
        val jobId = obj.optString("jobId").trim()
        if (jobId.isEmpty()) return null
        val status = obj.optString("status", "capturing").trim().ifEmpty { "capturing" }
        val complete = obj.optBoolean(
            "complete",
            status.equals("complete", ignoreCase = true) || status.equals("completed", ignoreCase = true),
        )
        val err = optNonBlankString(obj, "error")
        val created = optNonBlankString(obj, "createdAt")
        val encrypted = obj.optBoolean("encrypted", obj.optJSONObject("bce") != null)
        val bceReady = obj.optBoolean("bceReady", encrypted && obj.optInt("pagesCaptured", 0) > 0)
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
            encrypted = encrypted,
            bceReady = bceReady,
        )
    }

    fun parseHealth(json: String): RemoteHealth {
        val root = JSONObject(json)
        val rawAdb = root.optBoolean("adbConnected", false)
        val rawBrowser = root.optBoolean("browserReady", false)
        val ready = rawBrowser || rawAdb
        return RemoteHealth(
            ok = root.optBoolean("ok", true),
            adbConnected = ready,
            mode = root.optString("mode", "idle").trim().ifEmpty { "idle" },
            display = parseDisplay(root.optJSONObject("display")),
            activeCapture = parseJob(root.optJSONObject("activeCapture")),
            browserReady = rawBrowser,
            backend = optNonBlankString(root, "backend"),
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
        val sitesArr = root.optJSONArray("sites")
        val sourceSitesArr = if (sitesArr != null && sitesArr.length() > 0) sitesArr else appsArr
        val sites = buildList {
            for (i in 0 until sourceSitesArr.length()) {
                sourceSitesArr.optJSONObject(i)?.let(::parseSite)?.let(::add)
            }
        }
        val jobsArr = root.optJSONArray("jobs") ?: JSONArray()
        val jobs = buildList {
            for (i in 0 until jobsArr.length()) {
                parseJob(jobsArr.optJSONObject(i))?.let(::add)
            }
        }
        val rawAdb = root.optBoolean("adbConnected", false)
        val rawBrowser = root.optBoolean("browserReady", false)
        val ready = rawBrowser || rawAdb
        return RemoteStatus(
            adbConnected = ready,
            mode = root.optString("mode", "idle").trim().ifEmpty { "idle" },
            display = parseDisplay(root.optJSONObject("display")),
            apps = apps,
            activeCapture = parseJob(root.optJSONObject("activeCapture")),
            jobs = jobs,
            browserReady = rawBrowser,
            backend = optNonBlankString(root, "backend"),
            currentUrl = optNonBlankString(root, "currentUrl"),
            pageTitle = optNonBlankString(root, "pageTitle"),
            sites = sites,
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
        val complete = root.optBoolean(
            "complete",
            status.equals("complete", ignoreCase = true) || status.equals("completed", ignoreCase = true),
        )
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
        val encrypted = root.optBoolean("encrypted", root.optJSONObject("bce") != null)
        val pagesCaptured = maxOf(root.optInt("pagesCaptured", 0), pages.size)
        val bceReady = root.optBoolean("bceReady", encrypted && pagesCaptured > 0)
        return RemoteCaptureManifest(
            jobId = jobId,
            title = root.optString("title").trim().ifEmpty { jobId },
            status = status,
            complete = complete,
            width = root.optInt("width", 480).coerceAtLeast(1),
            height = root.optInt("height", 800).coerceAtLeast(1),
            pagesCaptured = pagesCaptured,
            pages = pages,
            error = err,
            encrypted = encrypted,
            bceReady = bceReady,
        )
    }

    /** Builds the JSON body for `POST /api/catalog/{bookId}/prepare`. */
    fun buildPrepareBookPayload(
        recipientPubKey: String? = null,
        paceMs: Int = 1500,
        maxPages: Int = 0,
        renderMode: String = RENDER_MODE_TEXT,
        width: Int = 480,
        height: Int = 800,
    ): JSONObject = JSONObject().apply {
        recipientPubKey?.trim()?.lowercase()?.takeIf { BceEncryptor.isValidRecipientPubKeyHex(it) }?.let {
            put("recipientPubKey", it)
        }
        put("paceMs", paceMs.coerceIn(250, 10_000))
        put("maxPages", maxPages.coerceIn(0, 5000))
        val rm = renderMode.trim().lowercase()
            .takeIf { it == RENDER_MODE_TEXT || it == RENDER_MODE_DITHER }
            ?: RENDER_MODE_TEXT
        put("renderMode", rm)
        put("width", width.coerceAtLeast(100))
        put("height", height.coerceAtLeast(100))
    }

    fun parseCatalogBook(obj: JSONObject): CarrelCastCatalogBook? {
        val id = optNonBlankString(obj, "id") ?: return null
        val status = optNonBlankString(obj, "status") ?: "available"
        val complete = obj.optBoolean(
            "complete",
            status.equals("complete", ignoreCase = true) || status.equals("ready", ignoreCase = true),
        )
        return CarrelCastCatalogBook(
            id = id,
            site = optNonBlankString(obj, "site") ?: "",
            title = optNonBlankString(obj, "title") ?: id,
            author = optNonBlankString(obj, "author") ?: "",
            coverUrl = optNonBlankString(obj, "coverUrl"),
            openUrl = optNonBlankString(obj, "openUrl"),
            status = status,
            jobId = optNonBlankString(obj, "jobId"),
            pagesCaptured = obj.optInt("pagesCaptured", 0).coerceAtLeast(0),
            complete = complete,
            encrypted = obj.optBoolean("encrypted", false),
        )
    }

    fun parseCatalog(json: String): CarrelCastCatalogResponse {
        val trimmed = json.trim()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            val books = buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(::parseCatalogBook)?.let(::add)
                }
            }
            return CarrelCastCatalogResponse(books = books)
        }
        val root = JSONObject(trimmed)
        val arr = root.optJSONArray("books") ?: JSONArray()
        val books = buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(::parseCatalogBook)?.let(::add)
            }
        }
        return CarrelCastCatalogResponse(
            books = books,
            lastSyncedAt = optNonBlankString(root, "lastSyncedAt"),
            currentSite = optNonBlankString(root, "currentSite"),
        )
    }

    /**
     * Parses a WebSocket JSON text event with `"type": "input_focus"`.
     * Returns null for non-`input_focus` messages or invalid JSON.
     */
    fun parseInputFocus(json: String): RemoteInputFocus? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("{")) return null
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (!root.optString("type", "").trim().equals("input_focus", ignoreCase = true)) {
            return null
        }
        return parseInputFocusFields(root)
    }

    /**
     * Parses optional focus info from a `POST /api/input` HTTP response body, supporting both
     * a nested `"inputFocus"` object and a top-level `"type": "input_focus"` payload.
     */
    fun parseInputFocusFromResponse(json: String): RemoteInputFocus? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("{")) return null
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (root.optString("type", "").trim().equals("input_focus", ignoreCase = true)) {
            return parseInputFocusFields(root)
        }
        val nested = root.optJSONObject("inputFocus") ?: return null
        return parseInputFocusFields(nested)
    }

    private fun parseInputFocusFields(obj: JSONObject): RemoteInputFocus {
        val focused = obj.optBoolean("focused", false)
        val inputType = optNonBlankString(obj, "inputType")?.lowercase() ?: "text"
        val placeholder = optNonBlankString(obj, "placeholder").orEmpty()
        return RemoteInputFocus(
            focused = focused,
            inputType = inputType,
            placeholder = placeholder,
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

    suspend fun sendInput(input: RemoteInput): RemoteInputFocus? = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/input")
            .post(jsonBody(input.toJson()))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Input")
            val body = runCatching { HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "input") }
                .getOrDefault("")
            if (body.isBlank()) null else RemoteReaderProtocol.parseInputFocusFromResponse(body)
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

    suspend fun getCatalog(): CarrelCastCatalogResponse = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/catalog").get().build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Catalog")
            RemoteReaderProtocol.parseCatalog(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "catalog")
            )
        }
    }

    suspend fun syncCatalog(): CarrelCastCatalogResponse = withContext(Dispatchers.IO) {
        val req = requestBuilder("/api/catalog/sync")
            .post(jsonBody(JSONObject()))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Catalog sync")
            RemoteReaderProtocol.parseCatalog(
                HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "catalog-sync")
            )
        }
    }

    suspend fun prepareCatalogBook(
        bookId: String,
        recipientPubKey: String? = null,
        paceMs: Int = 1500,
        maxPages: Int = 0,
        renderMode: String = RemoteReaderProtocol.RENDER_MODE_TEXT,
        width: Int = 480,
        height: Int = 800,
    ): RemoteCaptureJob = withContext(Dispatchers.IO) {
        val safeId = encodeSegment(bookId)
        val payload = RemoteReaderProtocol.buildPrepareBookPayload(
            recipientPubKey = recipientPubKey,
            paceMs = paceMs,
            maxPages = maxPages,
            renderMode = renderMode,
            width = width,
            height = height,
        )
        val req = requestBuilder("/api/catalog/$safeId/prepare")
            .post(jsonBody(payload))
            .build()
        http.newCall(req).execute().use { resp ->
            checkOk(resp, "Prepare book")
            val body = HttpGuard.string(resp, HttpGuard.REMOTE_JSON_MAX, "catalog-prepare")
            val root = JSONObject(body)
            RemoteReaderProtocol.parseJob(root.optJSONObject("job") ?: root)
                ?: throw IOException("Server returned an invalid capture job")
        }
    }

    fun resolveUrl(pathOrUrl: String): String {
        val trimmed = pathOrUrl.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        return if (trimmed.startsWith("/")) "$base$trimmed" else "$base/$trimmed"
    }

    suspend fun fetchCoverBitmap(coverUrl: String): Bitmap? = withContext(Dispatchers.IO) {
        val resolved = resolveUrl(coverUrl)
        val req = Request.Builder()
            .url(resolved)
            .apply {
                if (bearer.isNotEmpty() && resolved.startsWith(base, ignoreCase = true)) {
                    header("Authorization", "Bearer $bearer")
                }
            }
            .get()
            .build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = HttpGuard.bytes(resp, HttpGuard.REMOTE_FRAME_MAX, "cover")
                if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.getOrNull()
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
        onInputFocus: (RemoteInputFocus) -> Unit = {},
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

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed.get()) return
                RemoteReaderProtocol.parseInputFocus(text)?.let(onInputFocus)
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
