package dev.bluecarrel.app.data

/**
 * Canonical book identity & identifier normalization.
 *
 * Progress tracking prefers stable book identifiers so editing metadata inside
 * an EPUB (or replacing an edition) never orphans reading progress:
 *   1. ASIN (Amazon Standard Identification Number, 10 alphanumeric chars)
 *   2. ISBN-13 (13 digits, hyphen-stripped) / ISBN-10
 *   3. Calibre UUID (from `urn:uuid:<uuid>`)
 *   4. Partial MD5 (`KoreaderHash`) as final fallback
 */
object BookIdentity {

    private val ASIN_RE = Regex("^[A-Z0-9]{10}$")
    private val ISBN13_RE = Regex("^97[89][0-9]{10}$")
    private val ISBN10_RE = Regex("^[0-9]{9}[0-9X]$")
    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun normalizeAsin(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = stripPrefixes(raw).filter { it.isLetterOrDigit() }.uppercase()
        return stripped.takeIf { ASIN_RE.matches(it) }
    }

    fun normalizeIsbn(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = stripPrefixes(raw).filter { it.isLetterOrDigit() }.uppercase()
        return when {
            ISBN13_RE.matches(stripped) -> stripped
            ISBN10_RE.matches(stripped) -> stripped
            else -> null
        }
    }

    fun normalizeCalibreUuid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = stripPrefixes(raw).trim()
        return stripped.takeIf { UUID_RE.matches(it) }?.lowercase()
    }

    /**
     * Picks the best canonical kosync-safe document key (non-empty, colon-free, <=255 chars)
     * for a book: ASIN -> ISBN -> Calibre UUID -> fallback hash.
     */
    fun canonicalKey(
        asin: String? = null,
        isbn: String? = null,
        calibreUuid: String? = null,
        fallbackHash: String? = null,
    ): String? {
        normalizeAsin(asin)?.let { return it }
        normalizeIsbn(isbn)?.let { return it }
        normalizeCalibreUuid(calibreUuid)?.let { return it }
        return fallbackHash?.trim()?.takeIf { it.isNotEmpty() && !it.contains(':') && it.length <= 255 }
    }

    /** Returns every distinct kosync-safe key associated with a book, in priority order. */
    fun allCandidateKeys(
        asin: String? = null,
        isbn: String? = null,
        calibreUuid: String? = null,
        fallbackHash: String? = null,
    ): List<String> = buildList {
        normalizeAsin(asin)?.let { add(it) }
        normalizeIsbn(isbn)?.let { if (it !in this) add(it) }
        normalizeCalibreUuid(calibreUuid)?.let { if (it !in this) add(it) }
        fallbackHash?.trim()?.takeIf { it.isNotEmpty() && !it.contains(':') && it.length <= 255 }
            ?.let { if (it !in this) add(it) }
    }

    private fun stripPrefixes(raw: String): String {
        var s = raw.trim()
        val prefixes = listOf("urn:uuid:", "urn:isbn:", "amazon:", "asin:", "mobi-asin:", "isbn:", "calibre:")
        var changed = true
        while (changed) {
            changed = false
            val low = s.lowercase()
            for (p in prefixes) {
                if (low.startsWith(p)) {
                    s = s.substring(p.length).trim()
                    changed = true
                    break
                }
            }
        }
        return s
    }
}
