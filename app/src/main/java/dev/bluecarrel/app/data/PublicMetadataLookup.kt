package dev.bluecarrel.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Enriches sparse EPUB metadata (title, author, description, publisher, tags,
 * cover URL, ISBN-13, and Amazon ASIN) from free, keyless public catalogs:
 *   1. Open Library Search API (also exposes `id_amazon` -> ASIN!)
 *   2. Google Books Volumes API (fallback for description, publisher, ISBN, cover)
 *
 * Used automatically when CWA is not connected so standalone books get clean
 * metadata and stable ASIN/ISBN progress keys written into their OPF.
 */
class PublicMetadataLookup(private val http: OkHttpClient) {

    data class Result(
        val metadata: EpubMetadata,
        val coverUrl: String? = null,
    )

    suspend fun enrich(current: EpubMetadata): Result = withContext(Dispatchers.IO) {
        var merged = current
        var coverUrl: String? = null

        val ol = runCatching { queryOpenLibrary(merged) }.getOrNull()
        if (ol != null) {
            merged = merged.fillMissingFrom(ol.metadata)
            if (coverUrl == null) coverUrl = ol.coverUrl
        }

        // Hit Google Books only if key fields (description, ISBN, or cover) are still missing.
        if (merged.description.isBlank() || merged.isbn.isBlank() || (merged.coverBytes == null && coverUrl == null)) {
            val gb = runCatching { queryGoogleBooks(merged) }.getOrNull()
            if (gb != null) {
                merged = merged.fillMissingFrom(gb.metadata)
                if (coverUrl == null) coverUrl = gb.coverUrl
            }
        }

        Result(merged, coverUrl)
    }

    private fun queryOpenLibrary(meta: EpubMetadata): Result? {
        val urlBuilder = "https://openlibrary.org/search.json".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "3")
            .addQueryParameter(
                "fields",
                "title,author_name,first_publish_year,publisher,isbn,id_amazon,subject,language,cover_i"
            )
        when {
            meta.isbn.isNotBlank() -> urlBuilder.addQueryParameter("isbn", meta.isbn)
            meta.title.isNotBlank() -> {
                urlBuilder.addQueryParameter("title", meta.title)
                if (meta.author.isNotBlank() && !meta.author.equals("Unknown", ignoreCase = true)) {
                    urlBuilder.addQueryParameter("author", meta.author)
                }
            }
            else -> return null
        }

        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", "Bluecarrel/1.0 (https://github.com/jaymart1983/bluecarrel-app)")
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = HttpGuard.string(resp, 512 * 1024, "Open Library response")
            return parseOpenLibraryJson(body)
        }
    }

    private fun queryGoogleBooks(meta: EpubMetadata): Result? {
        val q = when {
            meta.isbn.isNotBlank() -> "isbn:${meta.isbn}"
            meta.title.isNotBlank() -> buildString {
                append("intitle:").append(meta.title)
                if (meta.author.isNotBlank() && !meta.author.equals("Unknown", ignoreCase = true)) {
                    append(" inauthor:").append(meta.author)
                }
            }
            else -> return null
        }
        val url = "https://www.googleapis.com/books/v1/volumes".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("maxResults", "2")
            .build()

        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = HttpGuard.string(resp, 512 * 1024, "Google Books response")
            return parseGoogleBooksJson(body)
        }
    }

    companion object {
        internal fun parseOpenLibraryJson(jsonText: String): Result? {
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
            val docs = root.optJSONArray("docs") ?: return null
            if (docs.length() == 0) return null
            val d = docs.optJSONObject(0) ?: return null

            val title = d.optString("title").trim()
            val author = d.optJSONArray("author_name")?.optString(0)?.trim().orEmpty()
            val year = d.optInt("first_publish_year", 0).takeIf { it > 0 }?.toString().orEmpty()
            val publisher = d.optJSONArray("publisher")?.optString(0)?.trim().orEmpty()
            val language = d.optJSONArray("language")?.optString(0)?.trim().orEmpty()
            val tags = d.optJSONArray("subject")?.let { arr ->
                (0 until minOf(arr.length(), 6)).mapNotNull { arr.optString(it).trim().ifBlank { null } }
            }.orEmpty()

            var asin = ""
            d.optJSONArray("id_amazon")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val candidate = BookIdentity.normalizeAsin(arr.optString(i))
                    if (candidate != null) {
                        asin = candidate
                        break
                    }
                }
            }
            var isbn = ""
            d.optJSONArray("isbn")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val candidate = BookIdentity.normalizeIsbn(arr.optString(i))
                    if (candidate != null && candidate.length == 13) {
                        isbn = candidate
                        break
                    } else if (candidate != null && isbn.isBlank()) {
                        isbn = candidate
                    }
                }
            }
            val coverId = d.optLong("cover_i", 0L)
            val coverUrl = if (coverId > 0L) "https://covers.openlibrary.org/b/id/$coverId-M.jpg" else null

            return Result(
                metadata = EpubMetadata(
                    title = title,
                    author = author,
                    publisher = publisher,
                    language = language,
                    published = year,
                    tags = tags,
                    asin = asin,
                    isbn = isbn,
                ),
                coverUrl = coverUrl,
            )
        }

        internal fun parseGoogleBooksJson(jsonText: String): Result? {
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
            val items = root.optJSONArray("items") ?: return null
            if (items.length() == 0) return null
            val info = items.optJSONObject(0)?.optJSONObject("volumeInfo") ?: return null

            val title = info.optString("title").trim()
            val author = info.optJSONArray("authors")?.optString(0)?.trim().orEmpty()
            val description = info.optString("description").trim()
            val publisher = info.optString("publisher").trim()
            val published = info.optString("publishedDate").trim().take(10)
            val language = info.optString("language").trim()
            val tags = info.optJSONArray("categories")?.let { arr ->
                (0 until minOf(arr.length(), 6)).mapNotNull { arr.optString(it).trim().ifBlank { null } }
            }.orEmpty()

            var isbn = ""
            info.optJSONArray("industryIdentifiers")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val type = o.optString("type")
                    val id = BookIdentity.normalizeIsbn(o.optString("identifier")) ?: continue
                    if (type == "ISBN_13") {
                        isbn = id
                        break
                    } else if (isbn.isBlank()) {
                        isbn = id
                    }
                }
            }
            val thumb = info.optJSONObject("imageLinks")?.optString("thumbnail")
                ?.replace("http://", "https://")
                ?.takeIf { HttpGuard.isHttps(it) }

            return Result(
                metadata = EpubMetadata(
                    title = title,
                    author = author,
                    description = description,
                    publisher = publisher,
                    language = language,
                    published = published,
                    tags = tags,
                    isbn = isbn,
                ),
                coverUrl = thumb,
            )
        }
    }
}
