package dev.bluecarrel.app.data

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

/** Rich metadata extracted from (or written back into) an EPUB's `content.opf`. */
data class EpubMetadata(
    val title: String = "",
    val author: String = "",
    val description: String = "",
    val publisher: String = "",
    val language: String = "",
    val published: String = "",
    val tags: List<String> = emptyList(),
    val series: String = "",
    val seriesIndex: Double = 0.0,
    val asin: String = "",
    val isbn: String = "",
    val calibreUuid: String = "",
    val coverZipPath: String? = null,
    val coverBytes: ByteArray? = null,
    val coverMediaType: String? = null,
    val isLcpProtected: Boolean = false,
) {
    /** Merges missing fields from [other] without overwriting existing non-empty values. */
    fun fillMissingFrom(other: EpubMetadata): EpubMetadata = copy(
        title = title.ifBlank { other.title },
        author = author.ifBlank { other.author },
        description = description.ifBlank { other.description },
        publisher = publisher.ifBlank { other.publisher },
        language = language.ifBlank { other.language },
        published = published.ifBlank { other.published },
        tags = tags.ifEmpty { other.tags },
        series = series.ifBlank { other.series },
        seriesIndex = if (series.isBlank()) other.seriesIndex else seriesIndex,
        asin = asin.ifBlank { other.asin },
        isbn = isbn.ifBlank { other.isbn },
        calibreUuid = calibreUuid.ifBlank { other.calibreUuid },
        coverBytes = coverBytes ?: other.coverBytes,
        coverMediaType = coverMediaType ?: other.coverMediaType,
    )
}

/**
 * Reads full OPF metadata & cover bytes directly from an EPUB file, and writes
 * enriched metadata (including ASIN/ISBN progress keys) back into `content.opf`
 * atomically while keeping `mimetype` uncompressed as the first ZIP entry.
 */
object EpubMetadataIO {

    fun read(file: File, includeCoverBytes: Boolean = true): EpubMetadata? = runCatching {
        ZipFile(file).use { zip ->
            val isLcp = zip.getEntry("META-INF/license.lcpl") != null ||
                zip.getEntry("META-INF/encryption.xml")?.let { enc ->
                    zip.getInputStream(enc).bufferedReader().use { it.readText() }
                        .contains("xmlenc#aes256-cbc", ignoreCase = true)
                } == true
            val opfPath = findOpfPath(zip) ?: return null
            val opfDir = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            val opfEntry = zip.getEntry(opfPath) ?: return null
            val opfBytes = zip.getInputStream(opfEntry).use { it.readBytes() }
            val parsed = parseOpfBytes(opfBytes, opfDir)
            val coverBytes = if (includeCoverBytes && !isLcp && parsed.coverZipPath != null) {
                readZipEntry(zip, parsed.coverZipPath)
            } else null
            parsed.copy(coverBytes = coverBytes, isLcpProtected = isLcp)
        }
    }.getOrNull()

    /** Parses raw `content.opf` XML bytes (also used by HTTP Range ZIP indexing). */
    fun parseOpfBytes(opfBytes: ByteArray, opfDir: String = ""): EpubMetadata {
        val doc = parseXml(opfBytes.inputStream())
        var title = ""
        var author = ""
        var description = ""
        var publisher = ""
        var language = ""
        var published = ""
        val tags = mutableListOf<String>()
        var series = ""
        var seriesIndex = 0.0
        var asin = ""
        var isbn = ""
        var calibreUuid = ""
        var coverMetaId = ""

        val metaNode = doc.getElementsByTagName("*").let { list ->
            (0 until list.length).map { list.item(it) }.firstOrNull { it.localTag() == "metadata" }
        }
        if (metaNode != null) {
            val children = metaNode.childNodes
            for (i in 0 until children.length) {
                val n = children.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                val text = el.textContent.orEmpty().trim()
                when (el.localTag()) {
                    "title" -> if (title.isBlank() && text.isNotBlank()) title = text
                    "creator" -> if (author.isBlank() && text.isNotBlank()) author = text
                    "description" -> if (description.isBlank() && text.isNotBlank()) description = text
                    "publisher" -> if (publisher.isBlank() && text.isNotBlank()) publisher = text
                    "language" -> if (language.isBlank() && text.isNotBlank()) language = text
                    "date" -> if (published.isBlank() && text.isNotBlank()) published = text.take(10)
                    "subject" -> if (text.isNotBlank() && tags.size < 6 && text !in tags) tags += text
                    "identifier" -> {
                        val scheme = (el.getAttribute("opf:scheme").ifBlank { el.getAttribute("scheme") }).lowercase()
                        val idAttr = el.getAttribute("id").lowercase()
                        val low = text.lowercase()
                        if (asin.isBlank() && (scheme in setOf("amazon", "asin", "mobi-asin") ||
                                scheme.startsWith("amazon_") || low.startsWith("amazon:") || low.startsWith("asin:"))
                        ) {
                            BookIdentity.normalizeAsin(text)?.let { asin = it }
                        } else if (isbn.isBlank() && (scheme in setOf("isbn", "isbn13") ||
                                low.startsWith("urn:isbn:") || low.startsWith("isbn:"))
                        ) {
                            BookIdentity.normalizeIsbn(text)?.let { isbn = it }
                        } else if (calibreUuid.isBlank() && (scheme == "calibre" || idAttr == "calibre_id" ||
                                idAttr == "uuid_id" || low.startsWith("urn:uuid:"))
                        ) {
                            BookIdentity.normalizeCalibreUuid(text)?.let { calibreUuid = it }
                        }
                    }
                    "meta" -> {
                        val name = el.getAttribute("name").lowercase()
                        val content = el.getAttribute("content").trim()
                        val prop = el.getAttribute("property").lowercase()
                        when {
                            name == "cover" && content.isNotBlank() -> coverMetaId = content
                            name == "calibre:series" && content.isNotBlank() -> series = content
                            name == "calibre:series_index" && content.isNotBlank() -> {
                                seriesIndex = content.toDoubleOrNull() ?: 0.0
                            }
                            prop == "belongs-to-collection" && text.isNotBlank() && series.isBlank() -> series = text
                            prop == "group-position" && text.isNotBlank() && seriesIndex == 0.0 -> {
                                seriesIndex = text.toDoubleOrNull() ?: 0.0
                            }
                        }
                    }
                }
            }
        }

        // Locate cover image href from manifest
        var coverZipPath: String? = null
        var coverMediaType: String? = null
        val items = doc.getElementsByTagName("*")
        for (i in 0 until items.length) {
            val el = items.item(i) as? Element ?: continue
            if (el.localTag() != "item") continue
            val id = el.getAttribute("id").trim()
            val href = el.getAttribute("href").trim()
            val mediaType = el.getAttribute("media-type").trim()
            val props = el.getAttribute("properties").trim().split(Regex("\\s+"))
            if (!mediaType.startsWith("image/", ignoreCase = true) || href.isEmpty()) continue
            if ("cover-image" in props || (coverMetaId.isNotEmpty() && id == coverMetaId)) {
                coverZipPath = resolvePath(opfDir, href)
                coverMediaType = mediaType
                break
            }
        }

        return EpubMetadata(
            title = title,
            author = author,
            description = description,
            publisher = publisher,
            language = language,
            published = published,
            tags = tags,
            series = series,
            seriesIndex = seriesIndex,
            asin = asin,
            isbn = isbn,
            calibreUuid = calibreUuid,
            coverZipPath = coverZipPath,
            coverMediaType = coverMediaType,
        )
    }

    /**
     * Atomically writes updated metadata (title, author, description, publisher,
     * language, date, subjects, series, ASIN, ISBN) directly into the EPUB's
     * `content.opf` without touching chapters or DRM files.
     *
     * Refuses to rewrite LCP-protected EPUBs so cryptographic signatures stay intact.
     */
    fun writeMetadata(file: File, meta: EpubMetadata): Boolean {
        if (!file.exists()) return false
        val current = read(file, includeCoverBytes = false) ?: return false
        if (current.isLcpProtected) return false

        val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
        return try {
            ZipFile(file).use { zip ->
                val opfPath = findOpfPath(zip) ?: return false
                val opfEntry = zip.getEntry(opfPath) ?: return false
                val originalOpf = zip.getInputStream(opfEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val updatedOpf = patchOpfXml(originalOpf, meta)
                val updatedOpfBytes = updatedOpf.toByteArray(Charsets.UTF_8)

                ZipOutputStream(FileOutputStream(tmp)).use { zos ->
                    // EPUB spec requires `mimetype` first and uncompressed (STORED).
                    val mimeEntry = zip.getEntry("mimetype")
                    if (mimeEntry != null) {
                        val mimeBytes = zip.getInputStream(mimeEntry).use { it.readBytes() }
                        val outMime = ZipEntry("mimetype").apply {
                            method = ZipEntry.STORED
                            size = mimeBytes.size.toLong()
                            compressedSize = mimeBytes.size.toLong()
                            crc = CRC32().apply { update(mimeBytes) }.value
                        }
                        zos.putNextEntry(outMime)
                        zos.write(mimeBytes)
                        zos.closeEntry()
                    }

                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.name == "mimetype") continue
                        if (entry.name == opfPath) {
                            zos.putNextEntry(ZipEntry(entry.name))
                            zos.write(updatedOpfBytes)
                            zos.closeEntry()
                        } else {
                            zos.putNextEntry(ZipEntry(entry.name))
                            if (!entry.isDirectory) {
                                zip.getInputStream(entry).use { it.copyTo(zos) }
                            }
                            zos.closeEntry()
                        }
                    }
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    /**
     * Patches `<metadata>...</metadata>` in an OPF XML string while preserving
     * namespaces, manifest, spine, and guide verbatim.
     */
    internal fun patchOpfXml(opfXml: String, meta: EpubMetadata): String {
        val closeIdx = opfXml.indexOf("</metadata>", ignoreCase = true)
            .takeIf { it >= 0 }
            ?: opfXml.indexOf("</opf:metadata>", ignoreCase = true)
        if (closeIdx < 0) return opfXml

        val openIdx = opfXml.lastIndexOf("<metadata", closeIdx, ignoreCase = true)
            .takeIf { it >= 0 }
            ?: opfXml.lastIndexOf("<opf:metadata", closeIdx, ignoreCase = true)
        if (openIdx < 0) return opfXml

        val openEnd = opfXml.indexOf('>', openIdx)
        if (openEnd < 0 || openEnd >= closeIdx) return opfXml

        var inner = opfXml.substring(openEnd + 1, closeIdx)
        val hasOpfNs = opfXml.substring(0, openEnd + 1).contains("xmlns:opf=", ignoreCase = true)
        val schemeAttr = if (hasOpfNs) "opf:scheme" else "scheme"

        fun ensureElement(tagRegex: String, xmlLine: String, value: String) {
            if (value.isBlank()) return
            if (!Regex(tagRegex, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).containsMatchIn(inner)) {
                inner += "\n    $xmlLine"
            }
        }

        val cleanTitle = xmlEscape(meta.title)
        val cleanAuthor = xmlEscape(meta.author)
        if (meta.title.isNotBlank() && !Regex("<dc:title\\b[^>]*>\\s*\\S", RegexOption.IGNORE_CASE).containsMatchIn(inner)) {
            inner = inner.replace(Regex("<dc:title\\b[^>]*>\\s*</dc:title>", RegexOption.IGNORE_CASE), "")
            inner += "\n    <dc:title>$cleanTitle</dc:title>"
        }
        if (meta.author.isNotBlank() && !Regex("<dc:creator\\b[^>]*>\\s*\\S", RegexOption.IGNORE_CASE).containsMatchIn(inner)) {
            inner = inner.replace(Regex("<dc:creator\\b[^>]*>\\s*</dc:creator>", RegexOption.IGNORE_CASE), "")
            inner += "\n    <dc:creator>$cleanAuthor</dc:creator>"
        }
        ensureElement("<dc:description\\b", "<dc:description>${xmlEscape(meta.description)}</dc:description>", meta.description)
        ensureElement("<dc:publisher\\b", "<dc:publisher>${xmlEscape(meta.publisher)}</dc:publisher>", meta.publisher)
        ensureElement("<dc:language\\b", "<dc:language>${xmlEscape(meta.language)}</dc:language>", meta.language)
        ensureElement("<dc:date\\b", "<dc:date>${xmlEscape(meta.published)}</dc:date>", meta.published)

        if (meta.tags.isNotEmpty() && !Regex("<dc:subject\\b", RegexOption.IGNORE_CASE).containsMatchIn(inner)) {
            for (tag in meta.tags.take(6)) {
                if (tag.isNotBlank()) inner += "\n    <dc:subject>${xmlEscape(tag)}</dc:subject>"
            }
        }
        if (meta.series.isNotBlank() && !inner.contains("calibre:series", ignoreCase = true)) {
            inner += "\n    <meta name=\"calibre:series\" content=\"${xmlEscape(meta.series)}\"/>"
            if (meta.seriesIndex > 0.0) {
                inner += "\n    <meta name=\"calibre:series_index\" content=\"${meta.seriesIndex}\"/>"
            }
        }
        BookIdentity.normalizeAsin(meta.asin)?.let { asin ->
            if (!inner.contains(asin, ignoreCase = true)) {
                inner += "\n    <dc:identifier $schemeAttr=\"AMAZON\">$asin</dc:identifier>"
            }
        }
        BookIdentity.normalizeIsbn(meta.isbn)?.let { isbn ->
            if (!inner.contains(isbn, ignoreCase = true)) {
                inner += "\n    <dc:identifier $schemeAttr=\"ISBN\">$isbn</dc:identifier>"
            }
        }

        return opfXml.substring(0, openEnd + 1) + inner + "\n  " + opfXml.substring(closeIdx)
    }

    private fun xmlEscape(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    internal fun findOpfPath(zip: ZipFile): String? {
        val container = zip.getEntry("META-INF/container.xml") ?: return null
        val doc = zip.getInputStream(container).use { parseXml(it) }
        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.localTag() == "rootfile") {
                val path = el.getAttribute("full-path").trim()
                if (path.isNotEmpty()) return normalizeZipPath(path)
            }
        }
        return null
    }

    private fun readZipEntry(zip: ZipFile, path: String): ByteArray? {
        val norm = normalizeZipPath(path)
        val entry = zip.getEntry(norm)
            ?: zip.getEntry(runCatching { URLDecoder.decode(norm, "UTF-8") }.getOrDefault(norm))
            ?: return null
        if (entry.size > 8L * 1024L * 1024L) return null
        return zip.getInputStream(entry).use { it.readBytes() }
    }

    private fun parseXml(stream: InputStream) =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(stream)

    private fun resolvePath(baseDir: String, rel: String): String =
        normalizeZipPath(baseDir + rel.substringBefore('#'))

    private fun normalizeZipPath(raw: String): String {
        val parts = ArrayDeque<String>()
        for (seg in raw.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun Node.localTag(): String =
        (localName ?: nodeName).substringAfter(':').lowercase()
}
