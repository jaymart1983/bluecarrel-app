package dev.bluecarrel.app.data

import java.text.Normalizer
import java.util.Locale

/** Lightweight book descriptor from one configured Store source for cross-source matching. */
data class StoreSourceBookRef(
    val sourceId: String,
    val sourceLabel: String,
    val title: String,
    val author: String = "",
    val asin: String? = null,
    val isbn: String? = null,
    val calibreUuid: String? = null,
)

/**
 * Pure, fast, JVM-testable index mapping books across all Store sources
 * (`"cwa"` -> `"Calibre"`, external [BookSourceConfig] sources, and CarrelCast).
 *
 * Matching rules (any hit links books across different `sourceId`s):
 *   1. Normalized ASIN (including CarrelCast prefixed IDs such as `"kindle:B08XYZ1234"`).
 *   2. Normalized ISBN-13 / ISBN-10.
 *   3. Normalized Calibre UUID.
 *   4. Normalized `title + author` key (diacritic-stripped, subtitle-stripped,
 *      leading article stripped, `"Last, First"` / `"First Last"` aligned).
 *   5. Normalized `title`-only fallback ONLY when at least one side has a blank
 *      author AND normalized title length >= 5 chars (prevents false positives
 *      on short titles like `"It"`).
 */
class CrossSourceBookIndex(
    entries: Iterable<StoreSourceBookRef> = emptyList(),
) {
    private data class SourceTag(
        val sourceId: String,
        val sourceLabel: String,
    )

    private val byAsin = HashMap<String, MutableSet<SourceTag>>()
    private val byIsbn = HashMap<String, MutableSet<SourceTag>>()
    private val byCalibreUuid = HashMap<String, MutableSet<SourceTag>>()
    private val byTitleAuthor = HashMap<String, MutableSet<SourceTag>>()
    private val byTitleAny = HashMap<String, MutableSet<SourceTag>>()
    private val byTitleNoAuthor = HashMap<String, MutableSet<SourceTag>>()

    init {
        for (ref in entries) {
            val sid = ref.sourceId.trim()
            val label = ref.sourceLabel.trim()
            if (sid.isEmpty() || label.isEmpty()) continue
            val tag = SourceTag(sid, label)

            extractAsin(ref.asin)?.let { key ->
                byAsin.getOrPut(key) { LinkedHashSet() }.add(tag)
            }
            extractIsbn(ref.isbn)?.let { key ->
                byIsbn.getOrPut(key) { LinkedHashSet() }.add(tag)
            }
            BookIdentity.normalizeCalibreUuid(ref.calibreUuid)?.let { key ->
                byCalibreUuid.getOrPut(key) { LinkedHashSet() }.add(tag)
            }

            val normTitle = normalizeTitle(ref.title)
            if (normTitle.isNotEmpty()) {
                val normAuthors = normalizeAuthors(ref.author)
                for (normAuthor in normAuthors) {
                    byTitleAuthor.getOrPut("$normTitle|$normAuthor") { LinkedHashSet() }.add(tag)
                }
                if (normTitle.length >= MIN_TITLE_ONLY_LENGTH) {
                    byTitleAny.getOrPut(normTitle) { LinkedHashSet() }.add(tag)
                    if (normAuthors.isEmpty()) {
                        byTitleNoAuthor.getOrPut(normTitle) { LinkedHashSet() }.add(tag)
                    }
                }
            }
        }
    }

    /**
     * Returns distinct, alphabetically sorted labels of OTHER Store sources
     * (`sourceId != currentSourceId`) that also contain this book.
     */
    fun otherSourcesFor(
        currentSourceId: String,
        title: String,
        author: String = "",
        asin: String? = null,
        isbn: String? = null,
        calibreUuid: String? = null,
    ): List<String> {
        val currentId = currentSourceId.trim()
        val matched = LinkedHashSet<String>()

        fun collect(tags: Set<SourceTag>?) {
            if (tags.isNullOrEmpty()) return
            for (tag in tags) {
                if (tag.sourceId != currentId) {
                    matched.add(tag.sourceLabel)
                }
            }
        }

        extractAsin(asin)?.let { collect(byAsin[it]) }
        extractIsbn(isbn)?.let { collect(byIsbn[it]) }
        BookIdentity.normalizeCalibreUuid(calibreUuid)?.let { collect(byCalibreUuid[it]) }

        val normTitle = normalizeTitle(title)
        if (normTitle.isNotEmpty()) {
            val normAuthors = normalizeAuthors(author)
            if (normAuthors.isNotEmpty()) {
                for (normAuthor in normAuthors) {
                    collect(byTitleAuthor["$normTitle|$normAuthor"])
                }
                if (normTitle.length >= MIN_TITLE_ONLY_LENGTH) {
                    collect(byTitleNoAuthor[normTitle])
                }
            } else if (normTitle.length >= MIN_TITLE_ONLY_LENGTH) {
                collect(byTitleAny[normTitle])
            }
        }

        if (matched.isEmpty()) return emptyList()
        return matched.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /** Convenience lookup for a CWA or external Store [Book]. */
    fun otherSourcesFor(currentSourceId: String, book: Book): List<String> = otherSourcesFor(
        currentSourceId = currentSourceId,
        title = book.title,
        author = book.author,
        asin = book.asin.ifBlank { null },
        isbn = book.isbn.ifBlank { null },
        calibreUuid = book.id.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
    )

    /** Convenience lookup for a [CarrelCastCatalogBook] (extracts ASIN/ISBN from [CarrelCastCatalogBook.id]). */
    fun otherSourcesFor(currentSourceId: String, book: CarrelCastCatalogBook): List<String> = otherSourcesFor(
        currentSourceId = currentSourceId,
        title = book.title,
        author = book.author,
        asin = extractAsinFromCarrelCastId(book.id),
        isbn = extractIsbnFromCarrelCastId(book.id),
        calibreUuid = BookIdentity.normalizeCalibreUuid(book.id),
    )

    /** Formats matched source labels concisely: `"In Calibre"`, `"In Calibre, Kobo"`, `"In Calibre, Kobo +1"`. */
    fun formatOtherSourcesLabel(sources: List<String>): String? = Companion.formatOtherSourcesLabel(sources)

    companion object {
        const val CWA_SOURCE_ID = "cwa"
        const val CWA_SOURCE_LABEL = "Calibre"
        const val DEFAULT_CARRELCAST_LABEL = "CarrelCast"
        private const val MIN_BASE_TITLE_LENGTH = 4
        private const val MIN_TITLE_ONLY_LENGTH = 5

        val EMPTY = CrossSourceBookIndex(emptyList())

        private val COMBINING_MARKS_RE = Regex("\\p{Mn}+")
        private val APOSTROPHE_RE = Regex("['’`]")
        private val NON_ALNUM_RE = Regex("[^\\p{L}\\p{N}]+")
        private val AMAZON_B_ASIN_RE = Regex("^B0[A-Z0-9]{8}$")
        private val ASIN_ID_PREFIXES = setOf("kindle", "amazon", "asin", "mobi-asin", "kindle-cloud")
        private val LEADING_ARTICLES = listOf("the ", "an ", "a ")
        private val MULTI_AUTHOR_SEPARATORS = listOf(";", " & ", " and ", " / ", "|")
        private val BLANK_AUTHOR_SENTINELS = setOf("unknown", "unknown author", "anonymous", "various", "n/a", "none")
        private val AUTHOR_SUFFIXES = setOf("jr", "sr", "ii", "iii", "iv", "phd", "md", "ed", "eds", "editor")

        /**
         * Formats matched source labels concisely so badges never crowd a book row:
         *   - 0 sources -> `null`
         *   - 1 source  -> `"In Calibre"`
         *   - 2 sources -> `"In Calibre, Kobo"`
         *   - 3+ sources -> `"In Calibre, Kobo +1"`
         */
        fun formatOtherSourcesLabel(sources: List<String>): String? {
            val clean = sources.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            return when (clean.size) {
                0 -> null
                1 -> "In ${clean[0]}"
                2 -> "In ${clean[0]}, ${clean[1]}"
                else -> "In ${clean[0]}, ${clean[1]} +${clean.size - 2}"
            }
        }

        /**
         * Extracts a normalized 10-character ASIN from raw metadata or CarrelCast IDs
         * such as `"B08XYZ1234"`, `"amazon:B08XYZ1234"`, or `"kindle:B08XYZ1234"`.
         */
        fun extractAsin(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            BookIdentity.normalizeAsin(raw)?.let { return it }
            val colonIdx = raw.indexOf(':')
            if (colonIdx < 0) return null
            val prefix = raw.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
            val afterFirst = raw.substring(colonIdx + 1).trim()
            if (prefix in ASIN_ID_PREFIXES) {
                BookIdentity.normalizeAsin(afterFirst)?.let { return it }
            }
            val tail = raw.substringAfterLast(':').trim()
            val candidate = BookIdentity.normalizeAsin(tail)
            return candidate?.takeIf { AMAZON_B_ASIN_RE.matches(it) }
        }

        /** Extracts an ASIN from a CarrelCast catalog book ID (e.g. `"kindle:B08XYZ1234"`). */
        fun extractAsinFromCarrelCastId(id: String?): String? = extractAsin(id)

        /** Extracts a normalized ISBN from raw metadata or an explicit ISBN/ISBN-13 CarrelCast ID. */
        fun extractIsbn(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            BookIdentity.normalizeIsbn(raw)?.let { return it }
            if (':' !in raw) return null
            val tail = raw.substringAfterLast(':').trim()
            val candidate = BookIdentity.normalizeIsbn(tail)
            return candidate?.takeIf { it.length == 13 }
        }

        /** Extracts a normalized ISBN from a CarrelCast catalog book ID when present. */
        fun extractIsbnFromCarrelCastId(id: String?): String? = extractIsbn(id)

        /**
         * Normalizes a title for fuzzy cross-source matching:
         * lowercase, diacritic-stripped, subtitle after `:` or ` (` stripped when
         * base >= 4 chars, punctuation removed, whitespace collapsed, and leading
         * `"the "` / `"a "` / `"an "` stripped when remaining >= 4 chars.
         */
        fun normalizeTitle(raw: String): String {
            var s = stripDiacritics(raw.lowercase(Locale.ROOT)).trim()
            if (s.isEmpty()) return ""

            val colonIdx = s.indexOf(':')
            if (colonIdx > 0) {
                val base = s.substring(0, colonIdx).trim()
                if (base.length >= MIN_BASE_TITLE_LENGTH) {
                    s = base
                }
            }
            val parenIdx = s.indexOf(" (")
            if (parenIdx > 0) {
                val base = s.substring(0, parenIdx).trim()
                if (base.length >= MIN_BASE_TITLE_LENGTH) {
                    s = base
                }
            }

            s = APOSTROPHE_RE.replace(s, "")
            s = NON_ALNUM_RE.replace(s, " ").trim()

            for (article in LEADING_ARTICLES) {
                if (s.startsWith(article)) {
                    val rest = s.substring(article.length).trim()
                    if (rest.length >= MIN_BASE_TITLE_LENGTH) {
                        s = rest
                    }
                    break
                }
            }
            return s
        }

        private val MULTI_AUTHOR_SPLIT_RE = Regex("\\s*(?:;|\\s&\\s|\\sand\\s|\\s/\\s|\\|)\\s*", RegexOption.IGNORE_CASE)

        /**
         * Normalizes every co-author in [raw] to their surname token so multi-author books
         * match regardless of co-author ordering (e.g. `"Hilderbrand, Elin; Cunningham, Shelby"`
         * vs `"Cunningham, Shelby & Hilderbrand, Elin"`).
         */
        fun normalizeAuthors(raw: String): Set<String> {
            val cleaned = stripDiacritics(raw.lowercase(Locale.ROOT)).trim()
            if (cleaned.isEmpty() || cleaned in BLANK_AUTHOR_SENTINELS) return emptySet()
            val out = LinkedHashSet<String>()
            for (part in MULTI_AUTHOR_SPLIT_RE.split(cleaned)) {
                val surname = normalizeSingleAuthor(part)
                if (surname.isNotEmpty()) out.add(surname)
            }
            return out
        }

        /**
         * Normalizes an author to its primary last-name token so `"Last, First"` and
         * `"First Last"` (as well as multi-author strings and accents) align cleanly.
         * Returns `""` for blank or sentinel values like `"Unknown"`.
         */
        fun normalizeAuthor(raw: String): String = normalizeAuthors(raw).firstOrNull().orEmpty()

        private fun normalizeSingleAuthor(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty() || s in BLANK_AUTHOR_SENTINELS) return ""
            val primaryPart = if (',' in s) s.substringBefore(',').trim() else s
            val cleaned = APOSTROPHE_RE.replace(primaryPart, "")
            val tokens = NON_ALNUM_RE.split(cleaned).filter { it.isNotEmpty() }.toMutableList()
            while (tokens.size > 1 && tokens.last() in AUTHOR_SUFFIXES) {
                tokens.removeAt(tokens.lastIndex)
            }
            return tokens.lastOrNull().orEmpty()
        }

        /** Builds a [CrossSourceBookIndex] directly from the Store tab's cached per-source book lists. */
        fun fromStoreState(
            cwaConfigured: Boolean,
            cwaBooks: List<Book>,
            externalSourceBooksCache: Map<String, List<Book>>,
            bookSources: List<BookSourceConfig>,
            carrelCastBooks: List<CarrelCastCatalogBook>,
            carrelCastSourceId: String,
            carrelCastSourceLabel: String = DEFAULT_CARRELCAST_LABEL,
            sourceBookLinks: Map<String, SourceBookLink> = emptyMap(),
        ): CrossSourceBookIndex {
            val refs = ArrayList<StoreSourceBookRef>(
                (if (cwaConfigured) cwaBooks.size else 0) +
                    externalSourceBooksCache.values.sumOf { it.size } +
                    carrelCastBooks.size +
                    sourceBookLinks.size * 2
            )

            if (cwaConfigured) {
                for (b in cwaBooks) {
                    refs.add(
                        StoreSourceBookRef(
                            sourceId = CWA_SOURCE_ID,
                            sourceLabel = CWA_SOURCE_LABEL,
                            title = b.title,
                            author = b.author,
                            asin = b.asin.ifBlank { null },
                            isbn = b.isbn.ifBlank { null },
                            calibreUuid = b.id.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                        )
                    )
                }
            }

            val sourceById = bookSources.associateBy { it.id }
            for ((sourceId, books) in externalSourceBooksCache) {
                val cfg = sourceById[sourceId] ?: continue
                val label = cfg.name.ifBlank { cfg.type.label }
                for (b in books) {
                    val link = sourceBookLinks[SourceBookLink.keyOf(sourceId, b.id)]
                    refs.add(
                        StoreSourceBookRef(
                            sourceId = sourceId,
                            sourceLabel = label,
                            title = b.title,
                            author = b.author,
                            asin = b.asin.ifBlank { link?.cwaAsin?.ifBlank { null } },
                            isbn = b.isbn.ifBlank { link?.cwaIsbn?.ifBlank { null } },
                            calibreUuid = b.id.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) }
                                ?: link?.cwaBookId?.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                        )
                    )
                    if (link != null && cwaConfigured) {
                        // Bridge explicitly linked books even when titles/authors differ.
                        refs.add(
                            StoreSourceBookRef(
                                sourceId = sourceId,
                                sourceLabel = label,
                                title = link.cwaTitle,
                                author = link.cwaAuthor,
                                asin = link.cwaAsin.ifBlank { null },
                                isbn = link.cwaIsbn.ifBlank { null },
                                calibreUuid = link.cwaBookId.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                            )
                        )
                        refs.add(
                            StoreSourceBookRef(
                                sourceId = CWA_SOURCE_ID,
                                sourceLabel = CWA_SOURCE_LABEL,
                                title = b.title,
                                author = b.author,
                                asin = b.asin.ifBlank { link.cwaAsin.ifBlank { null } },
                                isbn = b.isbn.ifBlank { link.cwaIsbn.ifBlank { null } },
                                calibreUuid = link.cwaBookId.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                            )
                        )
                    }
                }
            }

            if (carrelCastBooks.isNotEmpty() && carrelCastSourceId.isNotBlank()) {
                val ccLabel = carrelCastSourceLabel.ifBlank { DEFAULT_CARRELCAST_LABEL }
                for (b in carrelCastBooks) {
                    val link = sourceBookLinks[SourceBookLink.keyOf(carrelCastSourceId, b.id)]
                    val ccAsin = extractAsinFromCarrelCastId(b.id)
                    val ccIsbn = extractIsbnFromCarrelCastId(b.id)
                    val ccUuid = BookIdentity.normalizeCalibreUuid(b.id)
                    refs.add(
                        StoreSourceBookRef(
                            sourceId = carrelCastSourceId,
                            sourceLabel = ccLabel,
                            title = b.title,
                            author = b.author,
                            asin = ccAsin ?: link?.cwaAsin?.ifBlank { null },
                            isbn = ccIsbn ?: link?.cwaIsbn?.ifBlank { null },
                            calibreUuid = ccUuid ?: link?.cwaBookId?.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                        )
                    )
                    if (link != null && cwaConfigured) {
                        refs.add(
                            StoreSourceBookRef(
                                sourceId = carrelCastSourceId,
                                sourceLabel = ccLabel,
                                title = link.cwaTitle,
                                author = link.cwaAuthor,
                                asin = link.cwaAsin.ifBlank { null },
                                isbn = link.cwaIsbn.ifBlank { null },
                                calibreUuid = link.cwaBookId.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                            )
                        )
                        refs.add(
                            StoreSourceBookRef(
                                sourceId = CWA_SOURCE_ID,
                                sourceLabel = CWA_SOURCE_LABEL,
                                title = b.title,
                                author = b.author,
                                asin = ccAsin ?: link.cwaAsin.ifBlank { null },
                                isbn = ccIsbn ?: link.cwaIsbn.ifBlank { null },
                                calibreUuid = link.cwaBookId.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
                            )
                        )
                    }
                }
            }

            return if (refs.isEmpty()) EMPTY else CrossSourceBookIndex(refs)
        }

        /**
         * Finds the best matching CWA [Book] for a non-CWA entry using the same
         * identifier and normalized title/author rules as [CrossSourceBookIndex].
         */
        fun findCwaMatch(
            cwaBooks: List<Book>,
            title: String,
            author: String = "",
            asin: String? = null,
            isbn: String? = null,
            calibreUuid: String? = null,
        ): Book? {
            if (cwaBooks.isEmpty()) return null
            val targetAsin = extractAsin(asin)
            val targetIsbn = extractIsbn(isbn)
            val targetUuid = BookIdentity.normalizeCalibreUuid(calibreUuid)

            if (targetAsin != null || targetIsbn != null || targetUuid != null) {
                for (b in cwaBooks) {
                    if (targetAsin != null && extractAsin(b.asin) == targetAsin) return b
                    if (targetIsbn != null && extractIsbn(b.isbn) == targetIsbn) return b
                    if (targetUuid != null && BookIdentity.normalizeCalibreUuid(b.id) == targetUuid) return b
                }
            }

            val normTitle = normalizeTitle(title)
            if (normTitle.isEmpty()) return null
            val normAuthors = normalizeAuthors(author)

            if (normAuthors.isNotEmpty()) {
                for (b in cwaBooks) {
                    if (normalizeTitle(b.title) == normTitle) {
                        val cwaAuthors = normalizeAuthors(b.author)
                        if (cwaAuthors.any { it in normAuthors }) return b
                    }
                }
                if (normTitle.length >= MIN_TITLE_ONLY_LENGTH) {
                    for (b in cwaBooks) {
                        if (normalizeTitle(b.title) == normTitle && normalizeAuthors(b.author).isEmpty()) {
                            return b
                        }
                    }
                }
            } else if (normTitle.length >= MIN_TITLE_ONLY_LENGTH) {
                for (b in cwaBooks) {
                    if (normalizeTitle(b.title) == normTitle) return b
                }
            }
            return null
        }

        /** Resolves the effective [SourceBookLink] for a CarrelCast book: manual link first, else auto-match. */
        fun resolveCwaLink(
            sourceId: String,
            book: CarrelCastCatalogBook,
            manualLinks: Map<String, SourceBookLink>,
            cwaBooks: List<Book>,
        ): SourceBookLink? {
            manualLinks[SourceBookLink.keyOf(sourceId, book.id)]?.let { return it }
            val matched = findCwaMatch(
                cwaBooks = cwaBooks,
                title = book.title,
                author = book.author,
                asin = extractAsinFromCarrelCastId(book.id),
                isbn = extractIsbnFromCarrelCastId(book.id),
                calibreUuid = BookIdentity.normalizeCalibreUuid(book.id),
            ) ?: return null
            return SourceBookLink.fromCwaBook(
                sourceId = sourceId,
                sourceBookId = book.id,
                cwaBook = matched,
                autoMatched = true,
            )
        }

        /** Resolves the effective [SourceBookLink] for an external Store [Book]: manual link first, else auto-match. */
        fun resolveCwaLink(
            sourceId: String,
            book: Book,
            manualLinks: Map<String, SourceBookLink>,
            cwaBooks: List<Book>,
        ): SourceBookLink? {
            manualLinks[SourceBookLink.keyOf(sourceId, book.id)]?.let { return it }
            val matched = findCwaMatch(
                cwaBooks = cwaBooks,
                title = book.title,
                author = book.author,
                asin = book.asin.ifBlank { null },
                isbn = book.isbn.ifBlank { null },
                calibreUuid = book.id.takeIf { it.startsWith("urn:uuid:", ignoreCase = true) },
            ) ?: return null
            return SourceBookLink.fromCwaBook(
                sourceId = sourceId,
                sourceBookId = book.id,
                cwaBook = matched,
                autoMatched = true,
            )
        }

        private fun stripDiacritics(input: String): String {
            val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
            return COMBINING_MARKS_RE.replace(normalized, "")
        }
    }
}
