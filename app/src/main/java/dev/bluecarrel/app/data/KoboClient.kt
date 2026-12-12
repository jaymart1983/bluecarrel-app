package dev.bluecarrel.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Kobo Sync API client (`storeapi.kobo.com`) emulating a virtual Kobo e-reader.
 *
 * Capabilities:
 *  - Persistent virtual device identity (`deviceId` + `serialNumber`)
 *  - Token refresh (`POST /v1/auth/refresh`) and device registration (`POST /v1/auth/device`)
 *  - Incremental library sync (`GET /v1/library/sync` with `x-kobo-synctoken`)
 *  - Direct download of DRM-free KEPUB/EPUB and Readium LCP titles
 *  - Clear UI badging for Kobo-DRM (`KDRM`) / Adobe ADEPT titles (never strips DRM)
 *  - Reading-state sync (`PUT /v1/library/{entitlementId}/state`)
 */
class KoboClient(
    private val http: OkHttpClient,
    private val source: BookSourceConfig,
) {
    data class SyncResult(
        val books: List<Book>,
        val nextSyncToken: String,
        val readingStates: Map<String, Float>, // entitlementId -> 0..1 fraction
    )

    data class AuthTokens(
        val accessToken: String,
        val refreshToken: String,
        val userKey: String,
    )

    /** Refreshes Kobo bearer tokens using the stored `refreshToken`. */
    suspend fun refreshAuth(): AuthTokens = withContext(Dispatchers.IO) {
        require(source.refreshToken.isNotBlank()) { "Kobo refresh token is missing" }
        val body = JSONObject()
            .put("AppVersion", KOBO_APP_VERSION)
            .put("ClientKey", KOBO_CLIENT_KEY)
            .put("PlatformId", KOBO_PLATFORM_ID)
            .put("RefreshToken", source.refreshToken)
            .toString()
        val req = Request.Builder()
            .url("$API_BASE/v1/auth/refresh")
            .header("User-Agent", KOBO_USER_AGENT)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Kobo auth refresh failed (${resp.code})")
            val j = JSONObject(text)
            AuthTokens(
                accessToken = j.optString("AccessToken").ifBlank { error("Missing AccessToken") },
                refreshToken = j.optString("RefreshToken").ifBlank { source.refreshToken },
                userKey = j.optString("UserKey").ifBlank { source.userKey },
            )
        }
    }

    /** Registers a virtual Kobo device identity (pre-auth / anonymous or with a userKey from web activation). */
    suspend fun registerDevice(deviceId: String, serialNumber: String, userKey: String = ""): AuthTokens =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
                .put("AffiliateName", "Kobo")
                .put("AppVersion", KOBO_APP_VERSION)
                .put("ClientKey", KOBO_CLIENT_KEY)
                .put("DeviceId", deviceId)
                .put("PlatformId", KOBO_PLATFORM_ID)
                .put("SerialNumber", serialNumber)
                .apply { if (userKey.isNotBlank()) put("UserKey", userKey) }
            val req = Request.Builder()
                .url("$API_BASE/v1/auth/device")
                .header("User-Agent", KOBO_USER_AGENT)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Kobo device registration failed (${resp.code})")
                val j = JSONObject(text)
                AuthTokens(
                    accessToken = j.optString("AccessToken").ifBlank { error("Missing AccessToken") },
                    refreshToken = j.optString("RefreshToken"),
                    userKey = j.optString("UserKey").ifBlank { userKey },
                )
            }
        }

    /** Pulls the user's Kobo library via `GET /v1/library/sync`. */
    suspend fun syncLibrary(accessToken: String = source.secret, syncToken: String = source.syncToken): SyncResult =
        withContext(Dispatchers.IO) {
            require(accessToken.isNotBlank()) { "Sign in to Kobo first" }
            val reqBuilder = Request.Builder()
                .url("$API_BASE/v1/library/sync")
                .header("Authorization", "Bearer $accessToken")
                .header("User-Agent", KOBO_USER_AGENT)
                .get()
            if (syncToken.isNotBlank()) reqBuilder.header("x-kobo-synctoken", syncToken)

            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401) error("Kobo session expired — refresh or sign in again")
                if (!resp.isSuccessful) error("Kobo sync failed (${resp.code})")
                val nextToken = resp.header("x-kobo-synctoken").orEmpty().ifBlank { syncToken }
                val body = HttpGuard.string(resp, 8 * 1024 * 1024, "Kobo library sync")
                parseSyncPayload(body, source.id, nextToken)
            }
        }

    /** Resolves a fresh download URL for a Kobo entitlement and downloads the file into [target]. */
    suspend fun downloadBook(book: Book, target: File, accessToken: String = source.secret): File =
        withContext(Dispatchers.IO) {
            if (book.drmLabel.startsWith("Kobo DRM") || book.drmLabel.startsWith("Adobe DRM")) {
                error("${book.drmLabel}: cannot be transferred to the X4 Pro without Readium LCP or a DRM-free edition")
            }
            val url = book.downloadUrl?.takeIf { HttpGuard.isHttps(it) }
                ?: resolveAccessUrl(book.koboEntitlementId, accessToken)
                ?: error("No downloadable DRM-free or LCP file available for this Kobo title")

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("User-Agent", KOBO_USER_AGENT)
                .get()
                .build()
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.part")
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Kobo download failed (${resp.code})")
                    HttpGuard.checkDeclared(resp, HttpGuard.BOOK_MAX, "Kobo book")
                    HttpGuard.CappedInputStream(resp.body!!.byteStream(), HttpGuard.BOOK_MAX, "Kobo book").use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                target
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }

    /** Pushes reading progress (0..1) back to Kobo's reading-state endpoint. */
    suspend fun pushReadingState(entitlementId: String, percentage: Float, accessToken: String = source.secret): Boolean =
        withContext(Dispatchers.IO) {
            if (entitlementId.isBlank() || accessToken.isBlank()) return@withContext false
            val pct = (percentage.coerceIn(0f, 1f) * 100f)
            val status = when {
                pct >= 99f -> "Finished"
                pct > 0f -> "Reading"
                else -> "ReadyToRead"
            }
            val payload = JSONObject().put(
                "ReadingStates",
                JSONArray().put(
                    JSONObject()
                        .put("EntitlementId", entitlementId)
                        .put("StatusInfo", JSONObject().put("Status", status))
                        .put(
                            "CurrentBookmark",
                            JSONObject().put("ProgressPercent", pct.toInt())
                        )
                )
            )
            val req = Request.Builder()
                .url("$API_BASE/v1/library/$entitlementId/state")
                .header("Authorization", "Bearer $accessToken")
                .header("User-Agent", KOBO_USER_AGENT)
                .put(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            runCatching { http.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
        }

    private fun resolveAccessUrl(entitlementId: String, accessToken: String): String? {
        if (entitlementId.isBlank()) return null
        val req = Request.Builder()
            .url("$API_BASE/v1/content/$entitlementId/access")
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", KOBO_USER_AGENT)
            .get().build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = JSONObject(resp.body?.string().orEmpty())
                val urls = obj.optJSONArray("ContentUrls") ?: return@use null
                for (i in 0 until urls.length()) {
                    val u = urls.optJSONObject(i) ?: continue
                    val drm = u.optString("DrmType").lowercase()
                    if (drm.isEmpty() || drm == "none" || drm.contains("lcp")) {
                        return@use u.optString("DownloadUrl").takeIf { HttpGuard.isHttps(it) }
                    }
                }
                null
            }
        }.getOrNull()
    }

    companion object {
        const val API_BASE = "https://storeapi.kobo.com"
        const val ACTIVATION_URL = "https://authorize.kobo.com/signin"
        private const val KOBO_APP_VERSION = "4.38.23171"
        private const val KOBO_PLATFORM_ID = "00000000-0000-0000-0000-000000000389"
        private const val KOBO_CLIENT_KEY = "c9f7e9e4-37c2-4ef2-9f4c-000000000001"
        private const val KOBO_USER_AGENT = "Mozilla/5.0 (Linux; U; Android) KoboTouch/4.38"

        fun newVirtualIdentity(): Pair<String, String> {
            val deviceId = UUID.randomUUID().toString().replace("-", "") +
                UUID.randomUUID().toString().replace("-", "")
            val serial = "N418" + UUID.randomUUID().toString().replace("-", "").take(9).uppercase()
            return deviceId to serial
        }

        fun parseSyncPayload(jsonText: String, sourceId: String, nextSyncToken: String): SyncResult {
            val arr = runCatching { JSONArray(jsonText) }.getOrNull()
                ?: return SyncResult(emptyList(), nextSyncToken, emptyMap())
            val books = mutableListOf<Book>()
            val states = LinkedHashMap<String, Float>()

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                item.optJSONObject("ChangedReadingState")?.optJSONObject("ReadingState")?.let { rs ->
                    val entId = rs.optString("EntitlementId")
                    val pct = rs.optJSONObject("CurrentBookmark")?.optDouble("ProgressPercent", -1.0) ?: -1.0
                    if (entId.isNotBlank() && pct >= 0.0) {
                        states[entId] = (pct / 100.0).toFloat().coerceIn(0f, 1f)
                    }
                }
                val newEnt = item.optJSONObject("NewEntitlement") ?: continue
                val meta = newEnt.optJSONObject("BookMetadata") ?: continue
                val ent = newEnt.optJSONObject("BookEntitlement")
                val entId = ent?.optString("Id").orEmpty().ifBlank { meta.optString("RevisionId") }
                val title = meta.optString("Title").trim()
                if (title.isBlank()) continue
                val author = meta.optJSONArray("ContributorRoles")?.let { roles ->
                    (0 until roles.length()).mapNotNull { roles.optJSONObject(it)?.optString("Name")?.trim()?.ifBlank { null } }
                        .joinToString(", ")
                }.orEmpty().ifBlank { "Unknown" }
                val isbn = BookIdentity.normalizeIsbn(meta.optString("Isbn")).orEmpty()
                val description = meta.optString("Description").trim()
                val publisher = meta.optJSONObject("Publisher")?.optString("Name").orEmpty().trim()
                val language = meta.optString("Language").trim()
                val published = meta.optString("PublicationDate").trim().take(10)
                val seriesObj = meta.optJSONObject("Series")
                val series = seriesObj?.optString("Name").orEmpty().trim()
                val seriesIndex = seriesObj?.optString("Number")?.toDoubleOrNull() ?: 0.0
                val coverId = meta.optString("CoverImageId").trim()
                val coverUrl = if (coverId.isNotEmpty()) {
                    "https://cdn.kobo.com/book-images/$coverId/353/569/90/False/cover.jpg"
                } else null

                var downloadUrl: String? = null
                var drmLabel = ""
                var isLcp = false
                val dlUrls = meta.optJSONArray("DownloadUrls")
                if (dlUrls != null) {
                    for (j in 0 until dlUrls.length()) {
                        val u = dlUrls.optJSONObject(j) ?: continue
                        val drm = u.optString("DrmType").lowercase()
                        val candidateUrl = u.optString("Url").takeIf { HttpGuard.isHttps(it) }
                        when {
                            drm.isEmpty() || drm == "none" -> {
                                downloadUrl = candidateUrl
                                drmLabel = ""
                                isLcp = false
                                break
                            }
                            drm.contains("lcp") -> {
                                downloadUrl = candidateUrl
                                drmLabel = "Readium LCP"
                                isLcp = true
                            }
                            drm.contains("kdrm") || drm.contains("kobo") -> {
                                if (downloadUrl == null) drmLabel = "Kobo DRM (unsupported on X4 Pro)"
                            }
                            drm.contains("adobe") -> {
                                if (downloadUrl == null) drmLabel = "Adobe DRM (unsupported on X4 Pro)"
                            }
                        }
                    }
                }

                newEnt.optJSONObject("ReadingState")?.let { rs ->
                    val pct = rs.optJSONObject("CurrentBookmark")?.optDouble("ProgressPercent", -1.0) ?: -1.0
                    if (entId.isNotBlank() && pct >= 0.0) {
                        states[entId] = (pct / 100.0).toFloat().coerceIn(0f, 1f)
                    }
                }

                books += Book(
                    id = BookIdentity.canonicalKey(isbn = isbn) ?: "kobo:$entId",
                    title = title,
                    author = author,
                    downloadUrl = downloadUrl,
                    coverUrl = coverUrl,
                    filename = GenericOpdsClient.safeFilenameFor(title, author, "epub"),
                    description = description,
                    format = if (isLcp) "lcpl" else "epub",
                    publisher = publisher,
                    language = language,
                    published = published,
                    series = series,
                    seriesIndex = seriesIndex,
                    isbn = isbn,
                    sourceId = sourceId,
                    sourceType = BookSourceType.KOBO.name,
                    isLcp = isLcp,
                    drmLabel = drmLabel,
                    koboEntitlementId = entId,
                )
            }

            return SyncResult(books = books, nextSyncToken = nextSyncToken, readingStates = states)
        }
    }
}
