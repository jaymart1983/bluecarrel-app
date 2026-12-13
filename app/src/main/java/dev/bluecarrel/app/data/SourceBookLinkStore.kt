package dev.bluecarrel.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local app-side link between a non-CWA book (CarrelCast, OPDS, Kobo, cloud folder)
 * and a Calibre-Web Automated (CWA) book.
 *
 * Neither CWA nor CarrelCast needs to know about the other: Bluecarrel keeps this
 * lightweight text-plus-cover-reference record locally on the phone so CWA's clean
 * metadata, series info, description, and cover art augment the non-CWA entry and
 * tie matching books together across sources.
 */
data class SourceBookLink(
    /** Composite key `"$sourceId:$sourceBookId"`. */
    val sourceKey: String,
    val sourceId: String,
    val sourceBookId: String,
    /** CWA OPDS book id (typically `urn:uuid:<uuid>`). */
    val cwaBookId: String,
    val cwaTitle: String,
    val cwaAuthor: String = "",
    val cwaDescription: String = "",
    val cwaSeries: String = "",
    val cwaSeriesIndex: Double = 0.0,
    val cwaPublisher: String = "",
    val cwaLanguage: String = "",
    val cwaPublished: String = "",
    val cwaTags: List<String> = emptyList(),
    val cwaAsin: String = "",
    val cwaIsbn: String = "",
    /** CWA cover URL (loaded through [CoverCache] with CWA Basic auth, cached on disk). */
    val cwaCoverUrl: String? = null,
    val cwaFilename: String = "",
    val linkedAtMs: Long = 0L,
    /** False when explicitly picked by the user; true for automatic catalog matches. */
    val autoMatched: Boolean = false,
) {
    /** Formatted series label matching [Book.seriesLabel], e.g. `"The Empyrean #1"`. */
    val seriesLabel: String
        get() {
            if (cwaSeries.isBlank()) return ""
            if (cwaSeriesIndex <= 0.0) return cwaSeries
            val num = if (cwaSeriesIndex == cwaSeriesIndex.toLong().toDouble()) {
                cwaSeriesIndex.toLong().toString()
            } else {
                cwaSeriesIndex.toString()
            }
            return "$cwaSeries #$num"
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("sourceKey", sourceKey)
        put("sourceId", sourceId)
        put("sourceBookId", sourceBookId)
        put("cwaBookId", cwaBookId)
        put("cwaTitle", cwaTitle)
        put("cwaAuthor", cwaAuthor)
        put("cwaDescription", cwaDescription)
        put("cwaSeries", cwaSeries)
        put("cwaSeriesIndex", cwaSeriesIndex)
        put("cwaPublisher", cwaPublisher)
        put("cwaLanguage", cwaLanguage)
        put("cwaPublished", cwaPublished)
        if (cwaTags.isNotEmpty()) {
            put("cwaTags", JSONArray().apply { cwaTags.forEach { put(it) } })
        }
        put("cwaAsin", cwaAsin)
        put("cwaIsbn", cwaIsbn)
        if (!cwaCoverUrl.isNullOrBlank()) put("cwaCoverUrl", cwaCoverUrl)
        put("cwaFilename", cwaFilename)
        put("linkedAtMs", linkedAtMs)
        put("autoMatched", autoMatched)
    }

    companion object {
        fun keyOf(sourceId: String, sourceBookId: String): String =
            "${sourceId.trim()}:${sourceBookId.trim()}"

        fun fromCwaBook(
            sourceId: String,
            sourceBookId: String,
            cwaBook: Book,
            autoMatched: Boolean = false,
            linkedAtMs: Long = System.currentTimeMillis(),
        ): SourceBookLink = SourceBookLink(
            sourceKey = keyOf(sourceId, sourceBookId),
            sourceId = sourceId.trim(),
            sourceBookId = sourceBookId.trim(),
            cwaBookId = cwaBook.id.trim(),
            cwaTitle = cwaBook.title.trim(),
            cwaAuthor = cwaBook.author.trim(),
            cwaDescription = cwaBook.description.trim(),
            cwaSeries = cwaBook.series.trim(),
            cwaSeriesIndex = cwaBook.seriesIndex,
            cwaPublisher = cwaBook.publisher.trim(),
            cwaLanguage = cwaBook.language.trim(),
            cwaPublished = cwaBook.published.trim(),
            cwaTags = cwaBook.tags.filter { it.isNotBlank() },
            cwaAsin = cwaBook.asin.trim(),
            cwaIsbn = cwaBook.isbn.trim(),
            cwaCoverUrl = cwaBook.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
            cwaFilename = cwaBook.filename.trim(),
            linkedAtMs = linkedAtMs,
            autoMatched = autoMatched,
        )

        fun fromJson(obj: JSONObject): SourceBookLink? {
            val sourceId = obj.optString("sourceId").trim()
            val sourceBookId = obj.optString("sourceBookId").trim()
            val cwaBookId = obj.optString("cwaBookId").trim()
            val cwaTitle = obj.optString("cwaTitle").trim()
            if (sourceId.isEmpty() || sourceBookId.isEmpty() || cwaBookId.isEmpty() || cwaTitle.isEmpty()) {
                return null
            }
            val sourceKey = obj.optString("sourceKey").trim().ifEmpty { keyOf(sourceId, sourceBookId) }
            val tags = buildList {
                val arr = obj.optJSONArray("cwaTags")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optString(i).trim()
                        if (t.isNotEmpty()) add(t)
                    }
                }
            }
            return SourceBookLink(
                sourceKey = sourceKey,
                sourceId = sourceId,
                sourceBookId = sourceBookId,
                cwaBookId = cwaBookId,
                cwaTitle = cwaTitle,
                cwaAuthor = obj.optString("cwaAuthor").trim(),
                cwaDescription = obj.optString("cwaDescription").trim(),
                cwaSeries = obj.optString("cwaSeries").trim(),
                cwaSeriesIndex = obj.optDouble("cwaSeriesIndex", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                cwaPublisher = obj.optString("cwaPublisher").trim(),
                cwaLanguage = obj.optString("cwaLanguage").trim(),
                cwaPublished = obj.optString("cwaPublished").trim(),
                cwaTags = tags,
                cwaAsin = obj.optString("cwaAsin").trim(),
                cwaIsbn = obj.optString("cwaIsbn").trim(),
                cwaCoverUrl = obj.optString("cwaCoverUrl").trim().takeIf { it.isNotEmpty() },
                cwaFilename = obj.optString("cwaFilename").trim(),
                linkedAtMs = obj.optLong("linkedAtMs", 0L),
                autoMatched = obj.optBoolean("autoMatched", false),
            )
        }
    }
}

/**
 * Resolved display metadata for a CarrelCast or external Store book after
 * applying any manual or auto-matched CWA link.
 */
data class AugmentedBookMetadata(
    val title: String,
    val author: String,
    val description: String = "",
    val seriesLabel: String = "",
    val publisher: String = "",
    val published: String = "",
    val asin: String = "",
    val isbn: String = "",
    /** Non-null when cover art should be fetched from CWA via [CoverCache]. */
    val cwaCoverUrl: String? = null,
    /** Fallback cover URL from the origin source (e.g. CarrelCast / OPDS). */
    val sourceCoverUrl: String? = null,
    /** The active [SourceBookLink] supplying CWA data, or null when unlinked. */
    val link: SourceBookLink? = null,
) {
    val isManuallyLinked: Boolean get() = link != null && !link.autoMatched
    val isCwaAugmented: Boolean get() = link != null
}

/**
 * Lightweight local JSON database persisting user-created [SourceBookLink] records
 * in `filesDir/source-book-links.json` using atomic temp-file writes.
 */
class SourceBookLinkStore(private val file: File) {

    @Synchronized
    fun all(): Map<String, SourceBookLink> {
        if (!file.exists() || file.length() == 0L) return emptyMap()
        return parseJson(runCatching { file.readText() }.getOrDefault(""))
    }

    @Synchronized
    fun get(sourceId: String, sourceBookId: String): SourceBookLink? =
        all()[SourceBookLink.keyOf(sourceId, sourceBookId)]

    @Synchronized
    fun put(link: SourceBookLink): Map<String, SourceBookLink> {
        val map = all().toMutableMap()
        map[link.sourceKey] = link
        writeAll(map)
        return map
    }

    @Synchronized
    fun remove(sourceId: String, sourceBookId: String): Map<String, SourceBookLink> {
        val key = SourceBookLink.keyOf(sourceId, sourceBookId)
        val map = all().toMutableMap()
        if (map.remove(key) != null) {
            writeAll(map)
        }
        return map
    }

    private fun writeAll(map: Map<String, SourceBookLink>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            tmp.writeText(serializeJson(map))
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    companion object {
        const val FILENAME = "source-book-links.json"
        private const val SCHEMA_VERSION = 1

        fun parseJson(jsonText: String): Map<String, SourceBookLink> {
            if (jsonText.isBlank()) return emptyMap()
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyMap()
            val entries = root.optJSONObject("links") ?: root
            val out = LinkedHashMap<String, SourceBookLink>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = entries.optJSONObject(key) ?: continue
                val link = SourceBookLink.fromJson(obj) ?: continue
                out[link.sourceKey] = link
            }
            return out
        }

        fun serializeJson(map: Map<String, SourceBookLink>): String {
            val linksObj = JSONObject()
            for ((k, v) in map) {
                linksObj.put(k, v.toJson())
            }
            return JSONObject().apply {
                put("version", SCHEMA_VERSION)
                put("links", linksObj)
            }.toString(2)
        }

        /**
         * Overlays a [SourceBookLink] onto a [CarrelCastCatalogBook].
         * CWA supplies cleaner title, author, series, description, identifiers, and cover art
         * whenever present, while falling back to CarrelCast's own fields if blank.
         */
        fun augmentCarrelCast(
            book: CarrelCastCatalogBook,
            link: SourceBookLink?,
        ): AugmentedBookMetadata {
            if (link == null) {
                return AugmentedBookMetadata(
                    title = book.title,
                    author = book.author,
                    sourceCoverUrl = book.coverUrl?.takeIf { it.isNotBlank() },
                    link = null,
                )
            }
            return AugmentedBookMetadata(
                title = link.cwaTitle.ifBlank { book.title },
                author = link.cwaAuthor.ifBlank { book.author },
                description = link.cwaDescription,
                seriesLabel = link.seriesLabel,
                publisher = link.cwaPublisher,
                published = link.cwaPublished,
                asin = link.cwaAsin,
                isbn = link.cwaIsbn,
                cwaCoverUrl = link.cwaCoverUrl,
                sourceCoverUrl = book.coverUrl?.takeIf { it.isNotBlank() },
                link = link,
            )
        }

        /**
         * Overlays a [SourceBookLink] onto an external Store [Book] (OPDS, Kobo, cloud folder).
         */
        fun augmentExternalBook(
            book: Book,
            link: SourceBookLink?,
        ): AugmentedBookMetadata {
            if (link == null) {
                return AugmentedBookMetadata(
                    title = book.title,
                    author = book.author,
                    description = book.description,
                    seriesLabel = book.seriesLabel,
                    publisher = book.publisher,
                    published = book.published,
                    asin = book.asin,
                    isbn = book.isbn,
                    sourceCoverUrl = book.coverUrl?.takeIf { it.isNotBlank() },
                    link = null,
                )
            }
            return AugmentedBookMetadata(
                title = link.cwaTitle.ifBlank { book.title },
                author = link.cwaAuthor.ifBlank { book.author },
                description = link.cwaDescription.ifBlank { book.description },
                seriesLabel = link.seriesLabel.ifBlank { book.seriesLabel },
                publisher = link.cwaPublisher.ifBlank { book.publisher },
                published = link.cwaPublished.ifBlank { book.published },
                asin = link.cwaAsin.ifBlank { book.asin },
                isbn = link.cwaIsbn.ifBlank { book.isbn },
                cwaCoverUrl = link.cwaCoverUrl,
                sourceCoverUrl = book.coverUrl?.takeIf { it.isNotBlank() },
                link = link,
            )
        }
    }
}
