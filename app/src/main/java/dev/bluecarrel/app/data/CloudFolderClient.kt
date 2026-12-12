package dev.bluecarrel.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Direct REST + OAuth 2.0 PKCE client for cloud folders (Dropbox, OneDrive,
 * Google Drive) plus Android SAF (`OpenDocumentTree`) local/synced folders.
 *
 * Keeps metadata & progress portable WITH the books via two tiny files inside
 * the connected folder:
 *   - `.bluecarrel-index.json`    (cached OPF metadata keyed by fileId + modified)
 *   - `.bluecarrel-progress.json` (kosync-format reading progress when CWA isn't set)
 */
class CloudFolderClient(
    private val context: Context,
    private val http: OkHttpClient,
    private val source: BookSourceConfig,
) {
    data class RemoteFile(
        val id: String,
        val name: String,
        val sizeBytes: Long,
        val modifiedKey: String,
        val downloadRef: String,
    )

    data class FolderSyncResult(
        val books: List<Book>,
        val indexUpdated: Boolean = false,
    )

    suspend fun listAndIndexBooks(
        metadataLookup: PublicMetadataLookup? = null,
        enrichMissing: Boolean = false,
    ): FolderSyncResult = withContext(Dispatchers.IO) {
        val remoteFiles = listRemoteFiles()
        val epubFiles = remoteFiles.filter { it.name.endsWith(".epub", ignoreCase = true) }
        val indexFile = remoteFiles.firstOrNull { it.name == INDEX_FILENAME }
        val existingIndex = indexFile?.let { f ->
            runCatching { parseIndexJson(downloadText(f)) }.getOrNull()
        }?.toMutableMap() ?: LinkedHashMap()

        var dirty = false
        val resultBooks = mutableListOf<Book>()

        for (rf in epubFiles) {
            val cached = existingIndex[rf.id]
            val book = if (cached != null && cached.modifiedKey == rf.modifiedKey) {
                cached.book.copy(
                    downloadUrl = rf.downloadRef,
                    sizeBytes = rf.sizeBytes,
                    sourceId = source.id,
                    sourceType = source.type.name,
                )
            } else {
                dirty = true
                // Try HTTP Range ZIP OPF extraction first (avoids downloading full EPUB!).
                var meta = extractMetadataViaRange(rf)
                var coverUrl: String? = null
                if (meta == null) {
                    meta = EpubMetadata(
                        title = rf.name.removeSuffix(".epub").replace('_', ' ').replace('-', ' ').trim()
                    )
                }
                if (enrichMissing && metadataLookup != null && (meta.asin.isBlank() || meta.author.isBlank())) {
                    val enriched = runCatching { metadataLookup.enrich(meta) }.getOrNull()
                    if (enriched != null) {
                        meta = enriched.metadata
                        coverUrl = enriched.coverUrl
                    }
                }
                val b = Book(
                    id = BookIdentity.canonicalKey(meta.asin, meta.isbn, meta.calibreUuid) ?: "${source.id}:${rf.id}",
                    title = meta.title.ifBlank { rf.name.removeSuffix(".epub") },
                    author = meta.author.ifBlank { "Unknown" },
                    downloadUrl = rf.downloadRef,
                    coverUrl = coverUrl,
                    filename = rf.name,
                    description = meta.description,
                    format = "epub",
                    sizeBytes = rf.sizeBytes,
                    publisher = meta.publisher,
                    language = meta.language,
                    published = meta.published,
                    tags = meta.tags,
                    series = meta.series,
                    seriesIndex = meta.seriesIndex,
                    updated = rf.modifiedKey,
                    asin = meta.asin,
                    isbn = meta.isbn,
                    sourceId = source.id,
                    sourceType = source.type.name,
                    isLcp = meta.isLcpProtected,
                    drmLabel = if (meta.isLcpProtected) "Readium LCP" else "",
                )
                existingIndex[rf.id] = IndexEntry(rf.id, rf.modifiedKey, b)
                b
            }
            resultBooks += book
        }

        // Prune deleted files from index
        val activeIds = epubFiles.map { it.id }.toSet()
        if (existingIndex.keys.retainAll(activeIds)) dirty = true

        if (dirty) {
            runCatching { uploadText(INDEX_FILENAME, serializeIndexJson(existingIndex)) }
        }

        FolderSyncResult(books = resultBooks.sortedBy { it.title.lowercase() }, indexUpdated = dirty)
    }

    /** Downloads one EPUB from this cloud/SAF folder into [target]. */
    suspend fun downloadBook(downloadRef: String, target: File): File = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.part")
        try {
            when (source.type) {
                BookSourceType.SAF_FOLDER -> {
                    val uri = Uri.parse(downloadRef)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    } ?: error("Cannot read file from folder")
                }
                BookSourceType.DROPBOX -> {
                    val req = Request.Builder()
                        .url("https://content.dropboxapi.com/2/files/download")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Dropbox-API-Arg", JSONObject().put("path", downloadRef).toString())
                        .post(ByteArray(0).toRequestBody(null))
                        .build()
                    streamHttpToFile(req, tmp)
                }
                BookSourceType.ONEDRIVE -> {
                    val req = Request.Builder()
                        .url("https://graph.microsoft.com/v1.0/me/drive/items/$downloadRef/content")
                        .header("Authorization", "Bearer ${source.secret}")
                        .get()
                        .build()
                    streamHttpToFile(req, tmp)
                }
                BookSourceType.GOOGLE_DRIVE -> {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/drive/v3/files/$downloadRef?alt=media")
                        .header("Authorization", "Bearer ${source.secret}")
                        .get()
                        .build()
                    streamHttpToFile(req, tmp)
                }
                else -> error("Unsupported folder type: ${source.type}")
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

    /** Syncs `.bluecarrel-progress.json` inside this folder with [localProgress]. */
    suspend fun syncProgressJson(localProgress: LocalProgressStore): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val remoteFiles = listRemoteFiles()
            val progFile = remoteFiles.firstOrNull { it.name == LocalProgressStore.CLOUD_PROGRESS_FILENAME }
            val remoteJson = progFile?.let { runCatching { downloadText(it) }.getOrDefault("") }.orEmpty()
            val (_, remoteNeedsUpdate) = localProgress.mergeRemoteJson(remoteJson)
            if (remoteNeedsUpdate || progFile == null) {
                uploadText(LocalProgressStore.CLOUD_PROGRESS_FILENAME, localProgress.exportJson())
            }
            true
        }.getOrDefault(false)
    }

    /** Uploads an updated EPUB back to the cloud/SAF folder (standalone metadata writeback). */
    suspend fun uploadBinary(filename: String, file: File): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            when (source.type) {
                BookSourceType.DROPBOX -> {
                    val path = normalizeDropboxPath(source.folderPath, filename)
                    val arg = JSONObject().put("path", path).put("mode", "overwrite").toString()
                    val req = Request.Builder()
                        .url("https://content.dropboxapi.com/2/files/upload")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Dropbox-API-Arg", arg)
                        .post(file.readBytes().toRequestBody("application/octet-stream".toMediaType()))
                        .build()
                    http.newCall(req).execute().use { it.isSuccessful }
                }
                BookSourceType.ONEDRIVE -> {
                    val folder = source.folderPath.trim('/').ifBlank { "Bluecarrel" }
                    val url = "https://graph.microsoft.com/v1.0/me/drive/root:/$folder/$filename:/content"
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer ${source.secret}")
                        .put(file.readBytes().toRequestBody("application/epub+zip".toMediaType()))
                        .build()
                    http.newCall(req).execute().use { it.isSuccessful }
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------- provider REST

    private fun listRemoteFiles(): List<RemoteFile> = when (source.type) {
        BookSourceType.SAF_FOLDER -> listSafFiles()
        BookSourceType.DROPBOX -> listDropboxFiles()
        BookSourceType.ONEDRIVE -> listOneDriveFiles()
        BookSourceType.GOOGLE_DRIVE -> listGoogleDriveFiles()
        else -> emptyList()
    }

    private fun listSafFiles(): List<RemoteFile> {
        val treeUri = Uri.parse(source.folderPath)
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = mutableListOf<RemoteFile>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val size = c.getLong(2)
                val mod = c.getLong(3)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id).toString()
                out += RemoteFile(id = id, name = name, sizeBytes = size, modifiedKey = mod.toString(), downloadRef = docUri)
            }
        }
        return out
    }

    private fun listDropboxFiles(): List<RemoteFile> {
        require(source.secret.isNotBlank()) { "Dropbox access token is not configured" }
        val folder = source.folderPath.trim().let { if (it == "/" || it.isEmpty()) "" else "/${it.trim('/')}" }
        val req = Request.Builder()
            .url("https://api.dropboxapi.com/2/files/list_folder")
            .header("Authorization", "Bearer ${source.secret}")
            .post(
                JSONObject().put("path", folder).put("recursive", false).toString()
                    .toRequestBody("application/json".toMediaType())
            )
            .build()
        val out = mutableListOf<RemoteFile>()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Dropbox list_folder failed (${resp.code})")
            val root = JSONObject(HttpGuard.string(resp, 2 * 1024 * 1024, "Dropbox listing"))
            val entries = root.optJSONArray("entries") ?: return emptyList()
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                if (e.optString(".tag") != "file") continue
                val path = e.optString("path_lower").ifBlank { e.optString("path_display") }
                out += RemoteFile(
                    id = e.optString("id").ifBlank { path },
                    name = e.optString("name"),
                    sizeBytes = e.optLong("size", 0L),
                    modifiedKey = e.optString("rev").ifBlank { e.optString("server_modified") },
                    downloadRef = path,
                )
            }
        }
        return out
    }

    private fun listOneDriveFiles(): List<RemoteFile> {
        require(source.secret.isNotBlank()) { "OneDrive access token is not configured" }
        val folder = source.folderPath.trim('/')
        val url = if (folder.isEmpty()) {
            "https://graph.microsoft.com/v1.0/me/drive/root/children?\$top=200"
        } else {
            "https://graph.microsoft.com/v1.0/me/drive/root:/$folder:/children?\$top=200"
        }
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${source.secret}").get().build()
        val out = mutableListOf<RemoteFile>()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("OneDrive listing failed (${resp.code})")
            val root = JSONObject(HttpGuard.string(resp, 2 * 1024 * 1024, "OneDrive listing"))
            val values = root.optJSONArray("value") ?: return emptyList()
            for (i in 0 until values.length()) {
                val item = values.optJSONObject(i) ?: continue
                if (item.optJSONObject("file") == null) continue
                val id = item.optString("id")
                out += RemoteFile(
                    id = id,
                    name = item.optString("name"),
                    sizeBytes = item.optLong("size", 0L),
                    modifiedKey = item.optString("eTag").ifBlank { item.optString("lastModifiedDateTime") },
                    downloadRef = id,
                )
            }
        }
        return out
    }

    private fun listGoogleDriveFiles(): List<RemoteFile> {
        require(source.secret.isNotBlank()) { "Google Drive access token is not configured" }
        val folderId = source.folderPath.trim().ifBlank { "root" }
        val q = "'$folderId' in parents and trashed = false"
        val url = "https://www.googleapis.com/drive/v3/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("fields", "files(id,name,size,modifiedTime,mimeType)")
            .addQueryParameter("pageSize", "200")
            .build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${source.secret}").get().build()
        val out = mutableListOf<RemoteFile>()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Google Drive listing failed (${resp.code})")
            val root = JSONObject(HttpGuard.string(resp, 2 * 1024 * 1024, "Drive listing"))
            val files = root.optJSONArray("files") ?: return emptyList()
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                if (f.optString("mimeType") == "application/vnd.google-apps.folder") continue
                val id = f.optString("id")
                out += RemoteFile(
                    id = id,
                    name = f.optString("name"),
                    sizeBytes = f.optString("size").toLongOrNull() ?: 0L,
                    modifiedKey = f.optString("modifiedTime"),
                    downloadRef = id,
                )
            }
        }
        return out
    }

    private fun downloadText(rf: RemoteFile): String {
        val tmp = File(context.cacheDir, "cloud-txt-${System.nanoTime()}.tmp")
        return try {
            when (source.type) {
                BookSourceType.SAF_FOLDER -> context.contentResolver.openInputStream(Uri.parse(rf.downloadRef))
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                BookSourceType.DROPBOX -> {
                    val req = Request.Builder()
                        .url("https://content.dropboxapi.com/2/files/download")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Dropbox-API-Arg", JSONObject().put("path", rf.downloadRef).toString())
                        .post(ByteArray(0).toRequestBody(null))
                        .build()
                    http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                }
                BookSourceType.ONEDRIVE -> {
                    val req = Request.Builder()
                        .url("https://graph.microsoft.com/v1.0/me/drive/items/${rf.downloadRef}/content")
                        .header("Authorization", "Bearer ${source.secret}")
                        .get().build()
                    http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                }
                BookSourceType.GOOGLE_DRIVE -> {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/drive/v3/files/${rf.downloadRef}?alt=media")
                        .header("Authorization", "Bearer ${source.secret}")
                        .get().build()
                    http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                }
                else -> ""
            }
        } finally {
            tmp.delete()
        }
    }

    private fun uploadText(filename: String, content: String): Boolean = when (source.type) {
        BookSourceType.SAF_FOLDER -> {
            val treeUri = Uri.parse(source.folderPath)
            val existing = listSafFiles().firstOrNull { it.name == filename }
            val targetUri = if (existing != null) {
                Uri.parse(existing.downloadRef)
            } else {
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                DocumentsContract.createDocument(context.contentResolver, parentUri, "application/json", filename)
            }
            if (targetUri != null) {
                context.contentResolver.openOutputStream(targetUri, "wt")?.use {
                    it.write(content.toByteArray(Charsets.UTF_8))
                }
                true
            } else false
        }
        BookSourceType.DROPBOX -> {
            val path = normalizeDropboxPath(source.folderPath, filename)
            val arg = JSONObject().put("path", path).put("mode", "overwrite").toString()
            val req = Request.Builder()
                .url("https://content.dropboxapi.com/2/files/upload")
                .header("Authorization", "Bearer ${source.secret}")
                .header("Dropbox-API-Arg", arg)
                .post(content.toByteArray(Charsets.UTF_8).toRequestBody("application/octet-stream".toMediaType()))
                .build()
            http.newCall(req).execute().use { it.isSuccessful }
        }
        BookSourceType.ONEDRIVE -> {
            val folder = source.folderPath.trim('/')
            val rel = if (folder.isEmpty()) filename else "$folder/$filename"
            val req = Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me/drive/root:/$rel:/content")
                .header("Authorization", "Bearer ${source.secret}")
                .put(content.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { it.isSuccessful }
        }
        BookSourceType.GOOGLE_DRIVE -> {
            val existing = listGoogleDriveFiles().firstOrNull { it.name == filename }
            val req = if (existing != null) {
                Request.Builder()
                    .url("https://www.googleapis.com/upload/drive/v3/files/${existing.id}?uploadType=media")
                    .header("Authorization", "Bearer ${source.secret}")
                    .patch(content.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                    .build()
            } else {
                val boundary = "bluecarrel-${System.nanoTime()}"
                val meta = JSONObject().put("name", filename)
                    .apply { if (source.folderPath.isNotBlank()) put("parents", JSONArray().put(source.folderPath.trim())) }
                val body = buildString {
                    append("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n")
                    append(meta.toString())
                    append("\r\n--$boundary\r\nContent-Type: application/json\r\n\r\n")
                    append(content)
                    append("\r\n--$boundary--\r\n")
                }
                Request.Builder()
                    .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
                    .header("Authorization", "Bearer ${source.secret}")
                    .post(body.toByteArray(Charsets.UTF_8).toRequestBody("multipart/related; boundary=$boundary".toMediaType()))
                    .build()
            }
            http.newCall(req).execute().use { it.isSuccessful }
        }
        else -> false
    }

    private fun streamHttpToFile(req: Request, target: File) {
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Cloud download failed (${resp.code})")
            HttpGuard.checkDeclared(resp, HttpGuard.BOOK_MAX, "cloud book")
            HttpGuard.CappedInputStream(resp.body!!.byteStream(), HttpGuard.BOOK_MAX, "cloud book").use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
        }
    }

    /**
     * Reads `META-INF/container.xml` + `content.opf` directly from a remote EPUB
     * using HTTP `Range` requests on the ZIP central directory — avoids downloading
     * multi-megabyte EPUBs just to index titles, authors, and ASINs.
     */
    private fun extractMetadataViaRange(rf: RemoteFile): EpubMetadata? {
        if (source.type == BookSourceType.SAF_FOLDER) {
            val tmp = File(context.cacheDir, "saf-meta-${System.nanoTime()}.epub")
            return try {
                context.contentResolver.openInputStream(Uri.parse(rf.downloadRef))?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                EpubMetadataIO.read(tmp, includeCoverBytes = false)
            } catch (_: Exception) {
                null
            } finally {
                tmp.delete()
            }
        }
        if (rf.sizeBytes < 64 || rf.sizeBytes > HttpGuard.BOOK_MAX) return null
        val fetchRange: (Long, Long) -> ByteArray? = { start, endInclusive ->
            runCatching {
                val rangeHeader = "bytes=$start-$endInclusive"
                val req = when (source.type) {
                    BookSourceType.DROPBOX -> Request.Builder()
                        .url("https://content.dropboxapi.com/2/files/download")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Dropbox-API-Arg", JSONObject().put("path", rf.downloadRef).toString())
                        .header("Range", rangeHeader)
                        .post(ByteArray(0).toRequestBody(null))
                        .build()
                    BookSourceType.ONEDRIVE -> Request.Builder()
                        .url("https://graph.microsoft.com/v1.0/me/drive/items/${rf.downloadRef}/content")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Range", rangeHeader)
                        .get().build()
                    BookSourceType.GOOGLE_DRIVE -> Request.Builder()
                        .url("https://www.googleapis.com/drive/v3/files/${rf.downloadRef}?alt=media")
                        .header("Authorization", "Bearer ${source.secret}")
                        .header("Range", rangeHeader)
                        .get().build()
                    else -> null
                } ?: return@runCatching null
                http.newCall(req).execute().use { resp ->
                    if (resp.code == 206 || resp.isSuccessful) resp.body?.bytes() else null
                }
            }.getOrNull()
        }
        return ZipRangeMetadata.readOpfFromRange(rf.sizeBytes, fetchRange)
    }

    private fun normalizeDropboxPath(folder: String, filename: String): String {
        val cleanFolder = folder.trim().trim('/')
        return if (cleanFolder.isEmpty()) "/$filename" else "/$cleanFolder/$filename"
    }

    data class IndexEntry(val id: String, val modifiedKey: String, val book: Book)

    companion object {
        const val INDEX_FILENAME = ".bluecarrel-index.json"
        const val OAUTH_REDIRECT_URI = "bluecarrel://oauth/callback"

        /** Generates a PKCE `(codeVerifier, codeChallenge)` pair for OAuth 2.0 public clients. */
        fun generatePkce(): Pair<String, String> {
            val raw = ByteArray(32).apply { SecureRandom().nextBytes(this) }
            val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return verifier to challenge
        }

        /** Builds the OAuth 2.0 PKCE authorization URL for Dropbox, OneDrive, or Google Drive. */
        fun buildOAuthUrl(type: BookSourceType, clientId: String, state: String, codeChallenge: String): String =
            when (type) {
                BookSourceType.DROPBOX -> "https://www.dropbox.com/oauth2/authorize".toHttpUrl().newBuilder()
                    .addQueryParameter("client_id", clientId)
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("token_access_type", "offline")
                    .addQueryParameter("code_challenge", codeChallenge)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
                    .addQueryParameter("state", state)
                    .build().toString()
                BookSourceType.ONEDRIVE -> "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize".toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("client_id", clientId)
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("scope", "Files.ReadWrite offline_access")
                    .addQueryParameter("code_challenge", codeChallenge)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
                    .addQueryParameter("state", state)
                    .build().toString()
                BookSourceType.GOOGLE_DRIVE -> "https://accounts.google.com/o/oauth2/v2/auth".toHttpUrl().newBuilder()
                    .addQueryParameter("client_id", clientId)
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("scope", "https://www.googleapis.com/auth/drive.file")
                    .addQueryParameter("access_type", "offline")
                    .addQueryParameter("code_challenge", codeChallenge)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
                    .addQueryParameter("state", state)
                    .build().toString()
                else -> error("OAuth not used for $type")
            }

        /** Exchanges an OAuth 2.0 PKCE authorization code for `(accessToken, refreshToken)`. */
        suspend fun exchangeOAuthCode(
            http: OkHttpClient,
            type: BookSourceType,
            clientId: String,
            code: String,
            codeVerifier: String,
        ): Pair<String, String> = withContext(Dispatchers.IO) {
            val tokenUrl = when (type) {
                BookSourceType.DROPBOX -> "https://api.dropboxapi.com/oauth2/token"
                BookSourceType.ONEDRIVE -> "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
                BookSourceType.GOOGLE_DRIVE -> "https://oauth2.googleapis.com/token"
                else -> error("OAuth not used for $type")
            }
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", clientId)
                .add("code", code)
                .add("code_verifier", codeVerifier)
                .add("redirect_uri", OAUTH_REDIRECT_URI)
                .build()
            val req = Request.Builder().url(tokenUrl).post(form).build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("OAuth token exchange failed (${resp.code})")
                val json = JSONObject(body)
                val access = json.optString("access_token").ifBlank { error("Missing access_token") }
                val refresh = json.optString("refresh_token")
                access to refresh
            }
        }

        fun serializeIndexJson(map: Map<String, IndexEntry>): String {
            val entries = JSONObject()
            for ((id, item) in map) {
                val b = item.book
                entries.put(
                    id,
                    JSONObject()
                        .put("modified", item.modifiedKey)
                        .put("title", b.title)
                        .put("author", b.author)
                        .put("filename", b.filename)
                        .put("description", b.description)
                        .put("publisher", b.publisher)
                        .put("language", b.language)
                        .put("published", b.published)
                        .put("tags", JSONArray(b.tags))
                        .put("series", b.series)
                        .put("series_index", b.seriesIndex)
                        .put("asin", b.asin)
                        .put("isbn", b.isbn)
                        .put("cover_url", b.coverUrl)
                        .put("is_lcp", b.isLcp),
                )
            }
            return JSONObject().put("version", 1).put("entries", entries).toString(2)
        }

        fun parseIndexJson(jsonText: String): Map<String, IndexEntry> {
            if (jsonText.isBlank()) return emptyMap()
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyMap()
            val entries = root.optJSONObject("entries") ?: return emptyMap()
            val out = LinkedHashMap<String, IndexEntry>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = entries.optJSONObject(id) ?: continue
                val filename = o.optString("filename").ifBlank { "$id.epub" }
                val asin = o.optString("asin")
                val isbn = o.optString("isbn")
                val isLcp = o.optBoolean("is_lcp", false)
                out[id] = IndexEntry(
                    id = id,
                    modifiedKey = o.optString("modified"),
                    book = Book(
                        id = BookIdentity.canonicalKey(asin, isbn) ?: id,
                        title = o.optString("title").ifBlank { filename.removeSuffix(".epub") },
                        author = o.optString("author").ifBlank { "Unknown" },
                        downloadUrl = null,
                        coverUrl = o.optString("cover_url").ifBlank { null },
                        filename = filename,
                        description = o.optString("description"),
                        publisher = o.optString("publisher"),
                        language = o.optString("language"),
                        published = o.optString("published"),
                        tags = o.optJSONArray("tags")?.let { arr ->
                            (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
                        }.orEmpty(),
                        series = o.optString("series"),
                        seriesIndex = o.optDouble("series_index", 0.0),
                        asin = asin,
                        isbn = isbn,
                        isLcp = isLcp,
                        drmLabel = if (isLcp) "Readium LCP" else "",
                    ),
                )
            }
            return out
        }
    }
}

/**
 * Minimal ZIP central-directory reader over HTTP `Range` requests so cloud
 * folders can extract EPUB `content.opf` metadata in ~20 KB instead of pulling
 * multi-megabyte books.
 */
object ZipRangeMetadata {
    private data class CdEntry(
        val name: String,
        val method: Int,
        val compSize: Long,
        val localOffset: Long,
    )

    fun readOpfFromRange(totalSize: Long, fetchRange: (Long, Long) -> ByteArray?): EpubMetadata? {
        val tailLen = minOf(totalSize, 65536L)
        val tailStart = totalSize - tailLen
        val tail = fetchRange(tailStart, totalSize - 1) ?: return null
        // Locate End of Central Directory (PK\x05\x06)
        var eocdPos = -1
        for (i in tail.size - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                eocdPos = i
                break
            }
        }
        if (eocdPos < 0) return null
        val bb = ByteBuffer.wrap(tail, eocdPos, tail.size - eocdPos).slice().order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val cdOffset = bb.getInt(16).toLong() and 0xFFFFFFFFL
        if (cdSize <= 0 || cdSize > 512 * 1024 || cdOffset + cdSize > totalSize) return null

        val cdBytes = if (cdOffset >= tailStart && cdOffset + cdSize <= totalSize) {
            tail.copyOfRange((cdOffset - tailStart).toInt(), (cdOffset - tailStart + cdSize).toInt())
        } else {
            fetchRange(cdOffset, cdOffset + cdSize - 1) ?: return null
        }

        val entries = parseCentralDir(cdBytes)
        val isLcp = entries.containsKey("META-INF/license.lcpl")
        val opfEntry = entries.values.firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }
            ?: return null
        if (opfEntry.compSize <= 0 || opfEntry.compSize > 256 * 1024) return null

        val localEnd = minOf(totalSize - 1, opfEntry.localOffset + 30 + 256 + opfEntry.compSize)
        val localBuf = fetchRange(opfEntry.localOffset, localEnd) ?: return null
        if (localBuf.size < 30) return null
        val lbb = ByteBuffer.wrap(localBuf).order(ByteOrder.LITTLE_ENDIAN)
        if (lbb.getInt(0) != 0x04034B50) return null
        val nameLen = lbb.getShort(26).toInt() and 0xFFFF
        val extraLen = lbb.getShort(28).toInt() and 0xFFFF
        val dataStart = 30 + nameLen + extraLen
        val dataEnd = dataStart + opfEntry.compSize.toInt()
        if (dataEnd > localBuf.size) return null

        val raw = localBuf.copyOfRange(dataStart, dataEnd)
        val opfBytes = when (opfEntry.method) {
            0 -> raw
            8 -> InflaterInputStream(ByteArrayInputStream(raw), Inflater(true)).use { it.readBytes() }
            else -> return null
        }
        val opfDir = opfEntry.name.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        return EpubMetadataIO.parseOpfBytes(opfBytes, opfDir).copy(isLcpProtected = isLcp)
    }

    private fun parseCentralDir(cd: ByteArray): Map<String, CdEntry> {
        val out = LinkedHashMap<String, CdEntry>()
        val bb = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos + 46 <= cd.size) {
            if (bb.getInt(pos) != 0x02014B50) break
            val method = bb.getShort(pos + 10).toInt() and 0xFFFF
            val compSize = bb.getInt(pos + 20).toLong() and 0xFFFFFFFFL
            val nameLen = bb.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = bb.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = bb.getShort(pos + 32).toInt() and 0xFFFF
            val localOffset = bb.getInt(pos + 42).toLong() and 0xFFFFFFFFL
            if (pos + 46 + nameLen > cd.size) break
            val name = String(cd, pos + 46, nameLen, Charsets.UTF_8)
            out[name] = CdEntry(name, method, compSize, localOffset)
            pos += 46 + nameLen + extraLen + commentLen
        }
        return out
    }
}
