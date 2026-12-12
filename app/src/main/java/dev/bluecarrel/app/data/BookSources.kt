package dev.bluecarrel.app.data

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.UUID

enum class BookSourceType(val label: String) {
    OPDS("OPDS catalog"),
    DROPBOX("Dropbox folder"),
    ONEDRIVE("OneDrive folder"),
    GOOGLE_DRIVE("Google Drive folder"),
    SAF_FOLDER("Device / synced folder"),
    KOBO("Kobo library"),
    CARRELCAST("CarrelCast server"),
}

enum class BookSourceAuth(val label: String) {
    NONE("No auth"),
    BASIC("Username & password"),
    BEARER("Bearer token"),
    OPDS_OAUTH("OPDS OAuth / Sign-in"),
}

/** Configuration for one external book source (OPDS, Cloud folder, SAF, or Kobo). */
data class BookSourceConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: BookSourceType,
    val url: String = "",
    val auth: BookSourceAuth = BookSourceAuth.NONE,
    val username: String = "",
    val secret: String = "",
    val refreshToken: String = "",
    val clientId: String = "",
    val folderPath: String = "",
    val deviceId: String = "",
    val serialNumber: String = "",
    val userKey: String = "",
    val syncToken: String = "",
    val lcpEnabled: Boolean = false,
    val authDocUrl: String = "",
    val tokenUrl: String = "",
    val refreshUrl: String = "",
    val authDocId: String = "",
) {
    val isCloudFolder: Boolean
        get() = type == BookSourceType.DROPBOX ||
            type == BookSourceType.ONEDRIVE ||
            type == BookSourceType.GOOGLE_DRIVE ||
            type == BookSourceType.SAF_FOLDER
}

/** A navigable category/subsection link inside an OPDS 1.2 or OPDS 2.0 feed. */
data class OpdsNavLink(
    val title: String,
    val href: String,
    val subtitle: String = "",
)

/** Unified result of browsing a Generic OPDS 1.2 or OPDS 2.0 page. */
data class GenericOpdsPage(
    val title: String,
    val books: List<Book>,
    val navigation: List<OpdsNavLink> = emptyList(),
    val nextUrl: String? = null,
    val searchUrlTemplate: String? = null,
    val authDocumentUrl: String? = null,
)

/** Persists configured external book sources in `filesDir/book-sources.json`. */
class BookSourceStore(private val file: File) {

    @Synchronized
    fun list(): List<BookSourceConfig> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return parse(runCatching { file.readText() }.getOrDefault(""))
    }

    @Synchronized
    fun saveAll(sources: List<BookSourceConfig>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            tmp.writeText(serialize(sources))
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    @Synchronized
    fun upsert(source: BookSourceConfig): List<BookSourceConfig> {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == source.id }
        if (idx >= 0) current[idx] = source else current += source
        saveAll(current)
        return current
    }

    @Synchronized
    fun remove(sourceId: String): List<BookSourceConfig> {
        val next = list().filterNot { it.id == sourceId }
        saveAll(next)
        return next
    }

    companion object {
        /** One-tap starter OPDS 1.2 / 2.0 catalogs users can add in Book Sources. */
        val PRESETS: List<BookSourceConfig> = listOf(
            BookSourceConfig(
                id = "preset-standard-ebooks",
                name = "Standard Ebooks",
                type = BookSourceType.OPDS,
                url = "https://standardebooks.org/feeds/opds",
            ),
            BookSourceConfig(
                id = "preset-gutenberg",
                name = "Project Gutenberg",
                type = BookSourceType.OPDS,
                url = "https://m.gutenberg.org/ebooks.opds/",
            ),
            BookSourceConfig(
                id = "preset-internet-archive",
                name = "Internet Archive",
                type = BookSourceType.OPDS,
                url = "https://bookserver.archive.org/catalog/",
            ),
            BookSourceConfig(
                id = "preset-ebooks-com",
                name = "eBooks.com Bookshelf (OPDS + LCP)",
                type = BookSourceType.OPDS,
                url = "https://gateway.ebooks.com/library/v1/library",
                auth = BookSourceAuth.OPDS_OAUTH,
                lcpEnabled = true,
            ),
            BookSourceConfig(
                id = "preset-readino-lcp",
                name = "Readino (OPDS 2.0 + LCP)",
                type = BookSourceType.OPDS,
                url = "https://readino.com/api/v2/opds2",
                auth = BookSourceAuth.OPDS_OAUTH,
                lcpEnabled = true,
            ),
            BookSourceConfig(
                id = "preset-edrlab-lcp-test",
                name = "EDRLab LCP Test Books",
                type = BookSourceType.OPDS,
                url = "https://www.edrlab.org/readium-lcp/testing-readium-lcp-compliant-devices/",
                lcpEnabled = true,
            ),
        )

        fun serialize(sources: List<BookSourceConfig>): String {
            val arr = JSONArray()
            for (s in sources) {
                arr.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("name", s.name)
                        .put("type", s.type.name)
                        .put("url", s.url)
                        .put("auth", s.auth.name)
                        .put("username", s.username)
                        .put("secret", s.secret)
                        .put("refresh_token", s.refreshToken)
                        .put("client_id", s.clientId)
                        .put("folder_path", s.folderPath)
                        .put("device_id", s.deviceId)
                        .put("serial_number", s.serialNumber)
                        .put("user_key", s.userKey)
                        .put("sync_token", s.syncToken)
                        .put("lcp_enabled", s.lcpEnabled)
                        .put("auth_doc_url", s.authDocUrl)
                        .put("token_url", s.tokenUrl)
                        .put("refresh_url", s.refreshUrl)
                        .put("auth_doc_id", s.authDocId)
                )
            }
            return JSONObject().put("version", 1).put("sources", arr).toString(2)
        }

        fun parse(jsonText: String): List<BookSourceConfig> {
            if (jsonText.isBlank()) return emptyList()
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
            val arr = root.optJSONArray("sources") ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val type = runCatching { BookSourceType.valueOf(o.optString("type")) }.getOrNull() ?: continue
                    val auth = runCatching { BookSourceAuth.valueOf(o.optString("auth")) }.getOrDefault(BookSourceAuth.NONE)
                    val id = o.optString("id").ifBlank { UUID.randomUUID().toString() }
                    val rawUrl = o.optString("url")
                    val url = if (id == "preset-readino-lcp" && rawUrl.trimEnd('/') == "https://readino.com/opds") {
                        "https://readino.com/api/v2/opds2"
                    } else {
                        rawUrl
                    }
                    add(
                        BookSourceConfig(
                            id = id,
                            name = o.optString("name").ifBlank { type.label },
                            type = type,
                            url = url,
                            auth = auth,
                            username = o.optString("username"),
                            secret = o.optString("secret"),
                            refreshToken = o.optString("refresh_token"),
                            clientId = o.optString("client_id"),
                            folderPath = o.optString("folder_path"),
                            deviceId = o.optString("device_id"),
                            serialNumber = o.optString("serial_number"),
                            userKey = o.optString("user_key"),
                            syncToken = o.optString("sync_token"),
                            lcpEnabled = o.optBoolean("lcp_enabled", false),
                            authDocUrl = o.optString("auth_doc_url"),
                            tokenUrl = o.optString("token_url"),
                            refreshUrl = o.optString("refresh_url"),
                            authDocId = o.optString("auth_doc_id"),
                        )
                    )
                }
            }
        }
    }
}

/**
 * Generic OPDS 1.2 (Atom XML) and OPDS 2.0 (JSON) catalog client.
 *
 * Works with Standard Ebooks, Project Gutenberg, Internet Archive, stock Calibre
 * Content Server, Kavita, Komga, BookLore, Readino (OPDS 2.0 + LCP), etc.
 */
class GenericOpdsClient(
    private val http: OkHttpClient,
    private var source: BookSourceConfig,
    private val onTokenRefreshed: (suspend (accessToken: String, refreshToken: String) -> Unit)? = null,
) {
    private fun request(url: String): Request {
        val b = Request.Builder()
            .url(url)
            .header(
                "Accept",
                "application/opds+json, application/opds-authentication+json, application/atom+xml;profile=opds-catalog, application/atom+xml, */*;q=0.5"
            )
            .header("User-Agent", "Bluecarrel/1.0")
        val sameOrigin = source.url.isNotBlank() && HttpGuard.sameOrigin(url, source.url)
        val sameSite = source.url.isNotBlank() && HttpGuard.sameSite(url, source.url)
        when (source.auth) {
            BookSourceAuth.BASIC -> if (sameOrigin && source.username.isNotBlank()) {
                b.header("Authorization", Credentials.basic(source.username, source.secret))
            }
            BookSourceAuth.BEARER, BookSourceAuth.OPDS_OAUTH -> if ((sameOrigin || sameSite) && source.secret.isNotBlank()) {
                b.header("Authorization", "Bearer ${source.secret}")
            }
            BookSourceAuth.NONE -> Unit
        }
        return b.build()
    }

    private suspend fun tryRefreshToken(): Boolean {
        val refresh = source.refreshToken.trim()
        val endpoint = source.refreshUrl.ifBlank { source.tokenUrl }.trim()
        if (refresh.isEmpty() || endpoint.isEmpty()) return false
        val tokens = runCatching {
            OpdsAuth.refreshAccessToken(
                http = http,
                refreshUrl = endpoint,
                clientId = source.clientId.ifBlank { OpdsAuth.SHARED_CLIENT_ID },
                refreshToken = refresh,
            )
        }.getOrNull() ?: return false
        val nextRefresh = tokens.refreshToken.ifBlank { refresh }
        source = source.copy(auth = BookSourceAuth.OPDS_OAUTH, secret = tokens.accessToken, refreshToken = nextRefresh)
        onTokenRefreshed?.invoke(tokens.accessToken, nextRefresh)
        return true
    }

    private suspend fun throwIfAuthChallenge(resp: okhttp3.Response, url: String) {
        if (resp.code != 401 && resp.code != 403) return
        val contentType = resp.header("Content-Type").orEmpty().lowercase()
        val linkHeader = resp.header("Link")
        val bodyText = runCatching { HttpGuard.string(resp, 256 * 1024, "OPDS auth response") }.getOrDefault("")
        val directDoc = if (contentType.contains("opds-authentication") || bodyText.trimStart().startsWith("{")) {
            OpdsAuth.parseDocument(bodyText, url)
        } else null
        if (directDoc != null) {
            throw OpdsAuth.AuthRequiredException(directDoc, failedUrl = url, authDocUrl = source.authDocUrl.ifBlank { null })
        }
        val linkDocUrl = OpdsAuth.parseAuthDocLinkHeader(linkHeader, url)
            ?: source.authDocUrl.takeIf { it.isNotBlank() && HttpGuard.isHttps(it) }
        if (linkDocUrl != null) {
            val fetched = runCatching { OpdsAuth.fetchAuthDocument(http, linkDocUrl) }.getOrNull()
            if (fetched != null) {
                throw OpdsAuth.AuthRequiredException(fetched, failedUrl = url, authDocUrl = linkDocUrl)
            }
        }
        if (resp.code == 401 && resp.header("WWW-Authenticate").orEmpty().contains("basic", ignoreCase = true)) {
            throw OpdsAuth.AuthRequiredException(
                document = OpdsAuth.AuthDocument(
                    id = url,
                    title = source.name.ifBlank { "OPDS Sign-in" },
                    description = "Enter your credentials for this catalog.",
                    flows = listOf(OpdsAuth.AuthFlow(OpdsAuth.FlowType.BASIC, "http://opds-spec.org/auth/basic")),
                ),
                failedUrl = url,
            )
        }
    }

    suspend fun fetch(url: String = source.url): GenericOpdsPage = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(url)) error("OPDS catalog must use https:// ($url)")
        var retried = false
        while (true) {
            http.newCall(request(url)).execute().use { resp ->
                if (resp.code == 401 && !retried && tryRefreshToken()) {
                    retried = true
                    return@use
                }
                if (resp.code == 401 || resp.code == 403) {
                    throwIfAuthChallenge(resp, url)
                    error("OPDS ${resp.code} from $url")
                }
                if (!resp.isSuccessful) error("OPDS ${resp.code} from $url")
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                val headerAuthDoc = OpdsAuth.parseAuthDocLinkHeader(resp.header("Link"), url)
                val bodyBytes = HttpGuard.CappedInputStream(resp.body!!.byteStream(), HttpGuard.OPDS_FEED_MAX, "OPDS feed")
                    .use { it.readBytes() }
                val text = String(bodyBytes, Charsets.UTF_8).trimStart()
                if (contentType.contains("opds-authentication")) {
                    val doc = OpdsAuth.parseDocument(text, url)
                    if (doc != null) throw OpdsAuth.AuthRequiredException(doc, failedUrl = url)
                }
                val isJson = contentType.contains("json") || text.startsWith("{")
                val page = if (isJson) {
                    parseOpds2Json(text, url, source.id)
                } else {
                    parseOpds1Xml(bodyBytes.inputStream(), url, source.id)
                }
                return@withContext if (page.authDocumentUrl == null && headerAuthDoc != null) {
                    page.copy(authDocumentUrl = headerAuthDoc)
                } else page
            }
        }
        error("OPDS fetch failed for $url")
    }

    suspend fun search(templateUrl: String, query: String): GenericOpdsPage {
        val resolved = expandSearchTemplate(templateUrl, query)
        return fetch(resolved)
    }

    suspend fun download(url: String, target: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): File =
        withContext(Dispatchers.IO) {
            if (!HttpGuard.isHttps(url)) error("Download link must use https://")
            var retried = false
            while (true) {
                http.newCall(request(url)).execute().use { resp ->
                    if (resp.code == 401 && !retried && tryRefreshToken()) {
                        retried = true
                        return@use
                    }
                    if (resp.code == 401 || resp.code == 403) {
                        throwIfAuthChallenge(resp, url)
                        error("Download ${resp.code} from $url")
                    }
                    if (!resp.isSuccessful) error("Download ${resp.code} from $url")
                    val total = resp.body?.contentLength() ?: -1L
                    HttpGuard.checkDeclared(resp, HttpGuard.BOOK_MAX, "book download")
                    target.parentFile?.mkdirs()
                    val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.part")
                    try {
                        HttpGuard.CappedInputStream(resp.body!!.byteStream(), HttpGuard.BOOK_MAX, "book download")
                            .use { input ->
                                tmp.outputStream().use { out ->
                                    val buf = ByteArray(16 * 1024)
                                    var got = 0L
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        got += n
                                        onProgress(got, total)
                                    }
                                }
                            }
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                        return@withContext target
                    } catch (e: Exception) {
                        tmp.delete()
                        throw e
                    }
                }
            }
            error("Download failed for $url")
        }

    companion object {
        const val LCP_LICENSE_MIME = "application/vnd.readium.lcp.license.v1.0+json"

        fun expandSearchTemplate(template: String, query: String): String {
            val enc = java.net.URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
            return when {
                template.contains("{searchTerms}") -> template.replace("{searchTerms}", enc)
                template.contains("{?query}") -> template.replace("{?query}", "?query=$enc")
                template.contains("{&query}") -> template.replace("{&query}", "&query=$enc")
                template.contains("{query}") -> template.replace("{query}", enc)
                template.contains("?") -> "$template&query=$enc"
                else -> "$template?query=$enc"
            }
        }

        fun parseOpds2Json(jsonText: String, baseUrl: String, sourceId: String): GenericOpdsPage {
            val root = JSONObject(jsonText)
            val title = root.optJSONObject("metadata")?.optString("title").orEmpty().ifBlank { "Catalog" }
            val navigation = mutableListOf<OpdsNavLink>()
            val books = mutableListOf<Book>()
            var nextUrl: String? = null
            var searchTemplate: String? = null
            var authDocUrl: String? = null

            fun linkRels(l: JSONObject): List<String> {
                val raw = l.opt("rel") ?: return emptyList()
                return when (raw) {
                    is String -> listOf(raw.lowercase())
                    is JSONArray -> (0 until raw.length()).mapNotNull { idx ->
                        raw.optString(idx).takeIf { it.isNotBlank() }?.lowercase()
                    }
                    else -> emptyList()
                }
            }

            fun checkAuthHint(l: JSONObject) {
                if (authDocUrl != null) return
                val authObj = l.optJSONObject("properties")?.optJSONObject("authenticate")
                val hintHref = authObj?.optString("href").orEmpty()
                if (hintHref.isNotBlank()) {
                    authDocUrl = resolveHref(baseUrl, hintHref)
                }
            }

            root.optJSONArray("links")?.let { links ->
                for (i in 0 until links.length()) {
                    val l = links.optJSONObject(i) ?: continue
                    val rels = linkRels(l)
                    val type = l.optString("type").lowercase()
                    val href = resolveHref(baseUrl, l.optString("href")) ?: continue
                    if ("next" in rels) nextUrl = href
                    if ("search" in rels) searchTemplate = href
                    if (OpdsAuth.REL_AUTH_DOC in rels || type.contains("opds-authentication")) {
                        authDocUrl = href
                    }
                    checkAuthHint(l)
                }
            }

            root.optJSONArray("navigation")?.let { nav ->
                for (i in 0 until nav.length()) {
                    val item = nav.optJSONObject(i) ?: continue
                    val href = resolveHref(baseUrl, item.optString("href")) ?: continue
                    checkAuthHint(item)
                    navigation += OpdsNavLink(
                        title = item.optString("title").ifBlank { href },
                        href = href,
                    )
                }
            }

            fun parsePublication(pub: JSONObject) {
                val meta = pub.optJSONObject("metadata") ?: return
                val pubTitle = meta.optString("title").trim().ifBlank { return }
                val author = extractOpds2Author(meta).ifBlank { "Unknown" }
                val id = meta.optString("identifier").ifBlank { "$sourceId:$pubTitle:$author" }
                val description = meta.optString("description").trim()
                val publisher = extractOpds2Name(meta.opt("publisher"))
                val language = meta.optString("language").trim()
                val published = meta.optString("published").trim().take(10)
                val tags = extractOpds2Subjects(meta)
                val (series, seriesIndex) = extractOpds2Series(meta)

                var epubUrl: String? = null
                var lcpUrl: String? = null
                var lcpHashedPassphrase = ""
                var buyUrl: String? = null
                var priceLabel = ""
                var sizeBytes = 0L
                pub.optJSONArray("links")?.let { links ->
                    for (i in 0 until links.length()) {
                        val l = links.optJSONObject(i) ?: continue
                        val rels = linkRels(l)
                        val type = l.optString("type").lowercase()
                        val href = resolveHref(baseUrl, l.optString("href")) ?: continue
                        val props = l.optJSONObject("properties")
                        checkAuthHint(l)
                        if (rels.none { it.contains("acquisition") }) continue

                        val isBuyLink = rels.any { it.endsWith("/buy") } &&
                            (type.contains("text/html") || type.isEmpty())
                        if (isBuyLink) {
                            if (buyUrl == null) buyUrl = href
                            val price = props?.optJSONObject("price")
                            if (price != null && priceLabel.isBlank()) {
                                val cur = price.optString("currency").trim()
                                val valStr = price.opt("value")?.toString()?.trim().orEmpty()
                                if (valStr.isNotBlank()) priceLabel = "$cur $valStr".trim()
                            }
                            continue
                        }

                        val hashed = props?.optString("lcp_hashed_passphrase").orEmpty().trim()
                        if (type.contains("lcp.license") || href.endsWith(".lcpl", ignoreCase = true)) {
                            if (lcpUrl == null) {
                                lcpUrl = href
                                if (hashed.isNotBlank()) lcpHashedPassphrase = hashed
                            }
                        } else if (type.contains("epub") || href.endsWith(".epub", ignoreCase = true)) {
                            if (epubUrl == null) {
                                epubUrl = href
                                sizeBytes = l.optLong("length", 0L)
                            }
                        } else {
                            val indirect = props?.optJSONArray("indirectAcquisition")
                            if (indirect != null) {
                                val str = indirect.toString().lowercase()
                                if (str.contains("lcp") && lcpUrl == null) {
                                    lcpUrl = href
                                    if (hashed.isNotBlank()) lcpHashedPassphrase = hashed
                                } else if (str.contains("epub") && epubUrl == null) {
                                    epubUrl = href
                                }
                            }
                        }
                    }
                }

                var coverUrl: String? = null
                pub.optJSONArray("images")?.let { imgs ->
                    for (i in 0 until imgs.length()) {
                        val img = imgs.optJSONObject(i) ?: continue
                        val href = resolveHref(baseUrl, img.optString("href")) ?: continue
                        coverUrl = href
                        break
                    }
                }

                val chosenUrl = epubUrl ?: lcpUrl
                val isLcp = (epubUrl == null && lcpUrl != null)
                val isbn = BookIdentity.normalizeIsbn(id).orEmpty()
                val asin = BookIdentity.normalizeAsin(id).orEmpty()
                books += Book(
                    id = id,
                    title = pubTitle,
                    author = author,
                    downloadUrl = chosenUrl,
                    coverUrl = coverUrl,
                    filename = safeFilenameFor(pubTitle, author, "epub"),
                    description = description,
                    format = if (isLcp) "lcpl" else "epub",
                    sizeBytes = sizeBytes,
                    publisher = publisher,
                    language = language,
                    published = published,
                    tags = tags,
                    series = series,
                    seriesIndex = seriesIndex,
                    asin = asin,
                    isbn = isbn,
                    sourceId = sourceId,
                    sourceType = BookSourceType.OPDS.name,
                    isLcp = isLcp,
                    drmLabel = if (isLcp) "Readium LCP" else "",
                    lcpHashedPassphrase = lcpHashedPassphrase,
                    buyUrl = buyUrl,
                    priceLabel = priceLabel,
                )
            }

            root.optJSONArray("publications")?.let { pubs ->
                for (i in 0 until pubs.length()) {
                    pubs.optJSONObject(i)?.let(::parsePublication)
                }
            }
            root.optJSONArray("groups")?.let { groups ->
                for (i in 0 until groups.length()) {
                    val g = groups.optJSONObject(i) ?: continue
                    val gTitle = g.optJSONObject("metadata")?.optString("title").orEmpty()
                    g.optJSONArray("links")?.let { links ->
                        for (j in 0 until links.length()) {
                            val l = links.optJSONObject(j) ?: continue
                            val href = resolveHref(baseUrl, l.optString("href")) ?: continue
                            checkAuthHint(l)
                            if ("self" in linkRels(l) && gTitle.isNotBlank()) {
                                navigation += OpdsNavLink(gTitle, href)
                            }
                        }
                    }
                    g.optJSONArray("navigation")?.let { nav ->
                        for (j in 0 until nav.length()) {
                            val item = nav.optJSONObject(j) ?: continue
                            val href = resolveHref(baseUrl, item.optString("href")) ?: continue
                            checkAuthHint(item)
                            navigation += OpdsNavLink(
                                title = item.optString("title").ifBlank { href },
                                href = href,
                                subtitle = gTitle,
                            )
                        }
                    }
                    g.optJSONArray("publications")?.let { pubs ->
                        for (j in 0 until pubs.length()) {
                            pubs.optJSONObject(j)?.let(::parsePublication)
                        }
                    }
                }
            }

            return GenericOpdsPage(
                title = title,
                books = books,
                navigation = navigation,
                nextUrl = nextUrl,
                searchUrlTemplate = searchTemplate,
                authDocumentUrl = authDocUrl,
            )
        }

        fun parseOpds1Xml(input: InputStream, baseUrl: String, sourceId: String): GenericOpdsPage {
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setInput(input, null)
            }
            var feedTitle = "Catalog"
            val books = mutableListOf<Book>()
            val nav = mutableListOf<OpdsNavLink>()
            var nextUrl: String? = null
            var searchUrl: String? = null

            var inEntry = false
            var inAuthor = false
            var tag = ""
            var id = ""
            var title = ""
            var author = ""
            var summary = ""
            var publisher = ""
            var language = ""
            var published = ""
            var epubUrl: String? = null
            var lcpUrl: String? = null
            var coverUrl: String? = null
            var navHref: String? = null
            var sizeBytes = 0L
            val tags = mutableListOf<String>()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        tag = parser.name.lowercase()
                        when {
                            tag == "entry" -> {
                                inEntry = true
                                id = ""; title = ""; author = ""; summary = ""
                                publisher = ""; language = ""; published = ""
                                epubUrl = null; lcpUrl = null; coverUrl = null; navHref = null
                                sizeBytes = 0L; tags.clear()
                            }
                            inEntry && tag == "author" -> inAuthor = true
                            tag == "link" -> {
                                val rel = parser.getAttributeValue(null, "rel").orEmpty().lowercase()
                                val type = parser.getAttributeValue(null, "type").orEmpty().lowercase()
                                val href = resolveHref(baseUrl, parser.getAttributeValue(null, "href"))
                                val length = parser.getAttributeValue(null, "length")?.toLongOrNull() ?: 0L
                                if (href != null) {
                                    if (!inEntry) {
                                        if (rel == "next") nextUrl = href
                                        if (rel == "search" && (type.contains("atom") || type.contains("opds") || searchUrl == null)) {
                                            searchUrl = href
                                        }
                                    } else {
                                        when {
                                            rel.contains("acquisition") && (type.contains("lcp.license") || href.endsWith(".lcpl", ignoreCase = true)) -> {
                                                if (lcpUrl == null) lcpUrl = href
                                            }
                                            rel.contains("acquisition") && (type.contains("epub") || href.endsWith(".epub", ignoreCase = true)) -> {
                                                if (epubUrl == null) {
                                                    epubUrl = href
                                                    sizeBytes = length
                                                }
                                            }
                                            rel.contains("image/thumbnail") || rel.contains("/image") -> {
                                                if (coverUrl == null || rel.contains("thumbnail")) coverUrl = href
                                            }
                                            type.contains("profile=opds-catalog") || rel == "subsection" || rel == "http://opds-spec.org/sort/new" -> {
                                                if (navHref == null) navHref = href
                                            }
                                        }
                                    }
                                }
                            }
                            inEntry && tag == "category" -> {
                                val label = parser.getAttributeValue(null, "label")
                                    ?: parser.getAttributeValue(null, "term")
                                if (!label.isNullOrBlank() && tags.size < 6 && label !in tags) tags += label.trim()
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val text = parser.text.orEmpty().trim()
                        if (text.isNotEmpty()) {
                            if (!inEntry && tag == "title") feedTitle = text
                            else if (inEntry) {
                                when {
                                    inAuthor && tag == "name" -> if (author.isBlank()) author = text
                                    tag == "id" -> id = text
                                    tag == "title" -> title = text
                                    tag == "summary" || tag == "content" -> if (summary.isBlank()) summary = text
                                    tag == "publisher" -> if (publisher.isBlank()) publisher = text
                                    tag == "language" -> if (language.isBlank()) language = text
                                    tag == "issued" || tag == "published" -> if (published.isBlank()) published = text.take(10)
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val endTag = parser.name.lowercase()
                        if (endTag == "author") inAuthor = false
                        if (endTag == "entry" && inEntry) {
                            inEntry = false
                            val dl = epubUrl ?: lcpUrl
                            if (dl != null && title.isNotBlank()) {
                                val isLcp = (epubUrl == null && lcpUrl != null)
                                val isbn = BookIdentity.normalizeIsbn(id).orEmpty()
                                val asin = BookIdentity.normalizeAsin(id).orEmpty()
                                books += Book(
                                    id = id.ifBlank { "$sourceId:$title" },
                                    title = title,
                                    author = author.ifBlank { "Unknown" },
                                    downloadUrl = dl,
                                    coverUrl = coverUrl,
                                    filename = safeFilenameFor(title, author.ifBlank { "Unknown" }, "epub"),
                                    description = summary,
                                    format = if (isLcp) "lcpl" else "epub",
                                    sizeBytes = sizeBytes,
                                    publisher = publisher,
                                    language = language,
                                    published = published,
                                    tags = tags.toList(),
                                    asin = asin,
                                    isbn = isbn,
                                    sourceId = sourceId,
                                    sourceType = BookSourceType.OPDS.name,
                                    isLcp = isLcp,
                                    drmLabel = if (isLcp) "Readium LCP" else "",
                                )
                            } else if (navHref != null && title.isNotBlank()) {
                                nav += OpdsNavLink(title = title, href = navHref!!, subtitle = summary.take(100))
                            }
                        }
                        tag = ""
                    }
                }
                event = parser.next()
            }

            return GenericOpdsPage(
                title = feedTitle,
                books = books,
                navigation = nav,
                nextUrl = nextUrl,
                searchUrlTemplate = searchUrl,
            )
        }

        fun safeFilenameFor(title: String, author: String, ext: String = "epub"): String {
            val base = listOf(title, author)
                .filter { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                .joinToString(" - ")
                .replace(Regex("[^A-Za-z0-9._ -]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(80)
                .ifBlank { "Book-${System.currentTimeMillis()}" }
            return "$base.$ext"
        }

        private fun resolveHref(baseUrl: String, href: String?): String? {
            if (href.isNullOrBlank()) return null
            val trimmed = href.trim()
            val encoded = trimmed.replace("{", "%7B").replace("}", "%7D")
            return runCatching { URI(baseUrl).resolve(encoded).toString() }
                .getOrNull()
                ?.replace("%7B", "{")
                ?.replace("%7D", "}")
                ?.takeIf { HttpGuard.isHttps(it) }
        }

        private fun extractOpds2Author(meta: JSONObject): String {
            val raw = meta.opt("author") ?: return ""
            return extractOpds2Name(raw)
        }

        private fun extractOpds2Name(raw: Any?): String = when (raw) {
            is String -> raw.trim()
            is JSONObject -> raw.optString("name").trim()
            is JSONArray -> (0 until raw.length()).mapNotNull { extractOpds2Name(raw.opt(it)).ifBlank { null } }
                .joinToString(", ")
            else -> ""
        }

        private fun extractOpds2Subjects(meta: JSONObject): List<String> {
            val raw = meta.opt("subject") ?: return emptyList()
            val list = when (raw) {
                is String -> listOf(raw)
                is JSONObject -> listOf(raw.optString("name"))
                is JSONArray -> (0 until raw.length()).map { extractOpds2Name(raw.opt(it)) }
                else -> emptyList()
            }
            return list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(6)
        }

        private fun extractOpds2Series(meta: JSONObject): Pair<String, Double> {
            val belongs = meta.optJSONObject("belongsTo") ?: return "" to 0.0
            val s = belongs.opt("series") ?: return "" to 0.0
            val obj = when (s) {
                is JSONObject -> s
                is JSONArray -> s.optJSONObject(0)
                else -> null
            } ?: return (s as? String).orEmpty() to 0.0
            return obj.optString("name").trim() to obj.optDouble("position", 0.0)
        }
    }
}
