package dev.bluecarrel.app.data

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Lightweight, dependency-free EPUB parser backed directly by [ZipFile].
 *
 * Parses `META-INF/container.xml`, the OPF `<manifest>` and `<spine>`, and the
 * EPUB 3 Nav or EPUB 2 NCX table of contents. Spine indices and cumulative byte
 * weighting mirror CrossPoint firmware's `Epub` class so synced positions
 * (`spine`, `spine_frac`, `spine_n`, `pct`) map cleanly between phone and X4 Pro.
 */
class EpubBook private constructor(
    private val zip: ZipFile,
    val title: String,
    val author: String,
    val spine: List<SpineItem>,
    val toc: List<TocEntry>,
    private val cumulativeSizes: LongArray,
    val totalSize: Long,
    private val lcpContentKey: ByteArray? = null,
    private val lcpEncryptedEntries: Map<String, Boolean> = emptyMap(),
) : Closeable {

    data class SpineItem(
        val index: Int,
        val id: String,
        val zipPath: String,
        val mediaType: String,
        val sizeBytes: Long,
    )

    data class TocEntry(
        val title: String,
        val spineIndex: Int,
        val fragment: String? = null,
        val depth: Int = 0,
    )

    val spineCount: Int get() = spine.size

    /**
     * Book-wide progress in 0..1, matching CrossPoint's `Epub::calculateProgress`
     * (weighted by uncompressed spine entry byte sizes).
     */
    fun calculateProgress(spineIndex: Int, spineFraction: Float): Float {
        if (spine.isEmpty() || totalSize <= 0L) return 0f
        val idx = spineIndex.coerceIn(0, spine.lastIndex)
        val frac = spineFraction.coerceIn(0f, 1f)
        val prev = if (idx > 0) cumulativeSizes[idx - 1] else 0L
        val cur = spine[idx].sizeBytes.coerceAtLeast(1L)
        return ((prev + cur * frac.toDouble()) / totalSize.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /** Inverse of [calculateProgress]: maps a 0..1 book fraction to (spineIndex, spineFraction). */
    fun positionForPercent(percent: Float): Pair<Int, Float> {
        if (spine.isEmpty() || totalSize <= 0L) return 0 to 0f
        val p = percent.coerceIn(0f, 1f)
        val targetBytes = (totalSize.toDouble() * p.toDouble()).toLong().coerceAtMost(totalSize - 1)
        for (i in spine.indices) {
            if (targetBytes <= cumulativeSizes[i]) {
                val prev = if (i > 0) cumulativeSizes[i - 1] else 0L
                val span = (cumulativeSizes[i] - prev).coerceAtLeast(1L)
                val frac = ((targetBytes - prev).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
                return i to frac
            }
        }
        return spine.lastIndex to 1f
    }

    /** Finds the spine index for a zip-relative path (ignoring URL fragment). */
    fun spineIndexForPath(path: String): Int {
        val clean = normalizeZipPath(path.substringBefore('#'))
        return spine.indexOfFirst { it.zipPath.equals(clean, ignoreCase = true) }
    }

    /** Best chapter title for [spineIndex], falling back to "Chapter N". */
    fun chapterTitleFor(spineIndex: Int): String {
        val exact = toc.lastOrNull { it.spineIndex <= spineIndex }
        return exact?.title?.ifBlank { null } ?: "Chapter ${spineIndex + 1}"
    }

    /** Reads raw bytes of any resource inside the EPUB archive (decrypting LCP entries in RAM). */
    fun readEntry(zipPath: String): ByteArray? {
        val normalized = normalizeZipPath(zipPath)
        val entry = zip.getEntry(normalized)
            ?: zip.getEntry(runCatching { URLDecoder.decode(normalized, "UTF-8") }.getOrDefault(normalized))
            ?: return null
        val raw = zip.getInputStream(entry).use { it.readBytes() }
        val deflateCompressed = lcpEncryptedEntries[normalized] ?: return raw
        val key = lcpContentKey ?: return null
        return ReadiumLcp.decryptResource(key, raw, deflateCompressed)
    }

    override fun close() {
        runCatching { zip.close() }
    }

    companion object {
        fun open(file: File, lcpContentKey: ByteArray? = null): EpubBook {
            val zip = ZipFile(file)
            try {
                val lcpEntries = parseEncryptionXml(zip)
                val opfPath = findOpfPath(zip)
                val opfDir = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                val opfEntry = zip.getEntry(opfPath) ?: error("Missing OPF package: $opfPath")
                val opfDoc = zip.getInputStream(opfEntry).use { parseXml(it) }

                var title = ""
                var author = ""
                val metadata = opfDoc.getElementsByTagName("*").asSequence()
                    .filter { it.localNameOrTag() == "metadata" }
                    .firstOrNull()
                if (metadata != null) {
                    val children = metadata.childNodes
                    for (i in 0 until children.length) {
                        val n = children.item(i)
                        if (n.nodeType != Node.ELEMENT_NODE) continue
                        when (n.localNameOrTag()) {
                            "title" -> if (title.isBlank()) title = n.textContent.orEmpty().trim()
                            "creator" -> if (author.isBlank()) author = n.textContent.orEmpty().trim()
                        }
                    }
                }

                data class ManifestItem(val id: String, val zipPath: String, val mediaType: String, val properties: String)
                val manifest = LinkedHashMap<String, ManifestItem>()
                var navPath: String? = null
                var ncxPath: String? = null
                val items = opfDoc.getElementsByTagName("*")
                for (i in 0 until items.length) {
                    val el = items.item(i) as? Element ?: continue
                    if (el.localNameOrTag() != "item") continue
                    val id = el.getAttribute("id").trim()
                    val href = el.getAttribute("href").trim()
                    if (id.isEmpty() || href.isEmpty()) continue
                    val mediaType = el.getAttribute("media-type").trim()
                    val props = el.getAttribute("properties").trim()
                    val resolved = resolvePath(opfDir, href)
                    manifest[id] = ManifestItem(id, resolved, mediaType, props)
                    if (props.split(Regex("\\s+")).contains("nav") && navPath == null) {
                        navPath = resolved
                    }
                    if (mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) && ncxPath == null) {
                        ncxPath = resolved
                    }
                }

                val spineEl = opfDoc.getElementsByTagName("*").asSequence()
                    .filter { it.localNameOrTag() == "spine" }
                    .firstOrNull()
                if (ncxPath == null && spineEl is Element) {
                    val tocId = spineEl.getAttribute("toc").trim()
                    if (tocId.isNotEmpty()) ncxPath = manifest[tocId]?.zipPath
                }

                val spineList = mutableListOf<SpineItem>()
                val itemRefs = opfDoc.getElementsByTagName("*")
                for (i in 0 until itemRefs.length) {
                    val el = itemRefs.item(i) as? Element ?: continue
                    if (el.localNameOrTag() != "itemref") continue
                    val idref = el.getAttribute("idref").trim()
                    val m = manifest[idref] ?: continue
                    val entry = zip.getEntry(m.zipPath)
                        ?: zip.getEntry(runCatching { URLDecoder.decode(m.zipPath, "UTF-8") }.getOrDefault(m.zipPath))
                    val size = entry?.size?.takeIf { it > 0L } ?: 1024L
                    spineList += SpineItem(
                        index = spineList.size,
                        id = m.id,
                        zipPath = m.zipPath,
                        mediaType = m.mediaType.ifBlank { "application/xhtml+xml" },
                        sizeBytes = size,
                    )
                }

                val cumulative = LongArray(spineList.size)
                var running = 0L
                for (i in spineList.indices) {
                    running += spineList[i].sizeBytes.coerceAtLeast(1L)
                    cumulative[i] = running
                }

                val toc = parseToc(zip, navPath, ncxPath, spineList)

                return EpubBook(
                    zip = zip,
                    title = title.ifBlank { file.nameWithoutExtension },
                    author = author,
                    spine = spineList,
                    toc = toc,
                    cumulativeSizes = cumulative,
                    totalSize = running,
                    lcpContentKey = lcpContentKey,
                    lcpEncryptedEntries = lcpEntries,
                )
            } catch (t: Throwable) {
                runCatching { zip.close() }
                throw t
            }
        }

        private fun parseEncryptionXml(zip: ZipFile): Map<String, Boolean> {
            val entry = zip.getEntry("META-INF/encryption.xml") ?: return emptyMap()
            return runCatching {
                val doc = zip.getInputStream(entry).use { parseXml(it) }
                val out = LinkedHashMap<String, Boolean>()
                val nodes = doc.getElementsByTagName("*")
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as? Element ?: continue
                    if (el.localNameOrTag() != "encrypteddata") continue
                    var isAes256 = false
                    var uri = ""
                    var deflated = false
                    val descendants = el.getElementsByTagName("*")
                    for (j in 0 until descendants.length) {
                        val d = descendants.item(j) as? Element ?: continue
                        when (d.localNameOrTag()) {
                            "encryptionmethod" -> if (d.getAttribute("Algorithm").equals("http://www.w3.org/2001/04/xmlenc#aes256-cbc", true)) {
                                isAes256 = true
                            }
                            "cipherreference" -> {
                                val u = d.getAttribute("URI").trim()
                                if (u.isNotEmpty()) uri = normalizeZipPath(runCatching { URLDecoder.decode(u, "UTF-8") }.getOrDefault(u))
                            }
                            "compression" -> if (d.getAttribute("Method").trim() == "8") deflated = true
                        }
                    }
                    if (isAes256 && uri.isNotEmpty()) out[uri] = deflated
                }
                out
            }.getOrDefault(emptyMap())
        }

        private fun findOpfPath(zip: ZipFile): String {
            val container = zip.getEntry("META-INF/container.xml")
            if (container != null) {
                val doc = zip.getInputStream(container).use { parseXml(it) }
                val nodes = doc.getElementsByTagName("*")
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as? Element ?: continue
                    if (el.localNameOrTag() == "rootfile") {
                        val fullPath = el.getAttribute("full-path").trim()
                        if (fullPath.isNotEmpty()) return normalizeZipPath(fullPath)
                    }
                }
            }
            // Fallback: find the first .opf entry in the archive.
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.name.endsWith(".opf", ignoreCase = true)) return normalizeZipPath(e.name)
            }
            error("EPUB contains no OPF package document")
        }

        private fun parseToc(
            zip: ZipFile,
            navPath: String?,
            ncxPath: String?,
            spine: List<SpineItem>,
        ): List<TocEntry> {
            val spineByPath = spine.associateBy { it.zipPath.lowercase() }
            if (navPath != null) {
                val parsed = runCatching { parseNav(zip, navPath, spineByPath) }.getOrNull()
                if (!parsed.isNullOrEmpty()) return parsed
            }
            if (ncxPath != null) {
                val parsed = runCatching { parseNcx(zip, ncxPath, spineByPath) }.getOrNull()
                if (!parsed.isNullOrEmpty()) return parsed
            }
            return spine.map { TocEntry("Chapter ${it.index + 1}", it.index) }
        }

        private fun parseNav(
            zip: ZipFile,
            navPath: String,
            spineByPath: Map<String, SpineItem>,
        ): List<TocEntry> {
            val entry = zip.getEntry(navPath) ?: return emptyList()
            val dir = navPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            val doc = zip.getInputStream(entry).use { parseXml(it) }
            val navNodes = doc.getElementsByTagName("*")
            var tocNav: Element? = null
            for (i in 0 until navNodes.length) {
                val el = navNodes.item(i) as? Element ?: continue
                if (el.localNameOrTag() == "nav") {
                    val epubType = el.getAttribute("epub:type").ifBlank { el.getAttribute("type") }
                    if (epubType.contains("toc", ignoreCase = true) || tocNav == null) {
                        tocNav = el
                        if (epubType.contains("toc", ignoreCase = true)) break
                    }
                }
            }
            val root = tocNav ?: return emptyList()
            val out = mutableListOf<TocEntry>()
            fun walk(node: Node, depth: Int) {
                val children = node.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i)
                    if (child !is Element) continue
                    when (child.localNameOrTag()) {
                        "li" -> {
                            val link = child.childNodes.asSequence().filterIsInstance<Element>()
                                .firstOrNull { it.localNameOrTag() == "a" }
                            if (link != null) {
                                val label = link.textContent.orEmpty().replace(Regex("\\s+"), " ").trim()
                                val href = link.getAttribute("href").trim()
                                if (label.isNotEmpty() && href.isNotEmpty()) {
                                    val baseHref = href.substringBefore('#')
                                    val frag = href.substringAfter('#', "").ifBlank { null }
                                    val resolved = resolvePath(dir, baseHref).lowercase()
                                    val sp = spineByPath[resolved]
                                    if (sp != null) {
                                        out += TocEntry(label, sp.index, frag, depth)
                                    }
                                }
                            }
                            walk(child, depth + 1)
                        }
                        "ol", "ul" -> walk(child, depth)
                        else -> walk(child, depth)
                    }
                }
            }
            walk(root, 0)
            return out
        }

        private fun parseNcx(
            zip: ZipFile,
            ncxPath: String,
            spineByPath: Map<String, SpineItem>,
        ): List<TocEntry> {
            val entry = zip.getEntry(ncxPath) ?: return emptyList()
            val dir = ncxPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            val doc = zip.getInputStream(entry).use { parseXml(it) }
            val navMap = doc.getElementsByTagName("*").asSequence()
                .filterIsInstance<Element>()
                .firstOrNull { it.localNameOrTag() == "navMap" }
                ?: return emptyList()
            val out = mutableListOf<TocEntry>()
            fun walk(node: Node, depth: Int) {
                val children = node.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i) as? Element ?: continue
                    if (child.localNameOrTag() != "navPoint") continue
                    var label = ""
                    var src = ""
                    val sub = child.childNodes
                    for (j in 0 until sub.length) {
                        val s = sub.item(j) as? Element ?: continue
                        when (s.localNameOrTag()) {
                            "navLabel" -> label = s.textContent.orEmpty().replace(Regex("\\s+"), " ").trim()
                            "content" -> src = s.getAttribute("src").trim()
                        }
                    }
                    if (label.isNotEmpty() && src.isNotEmpty()) {
                        val baseHref = src.substringBefore('#')
                        val frag = src.substringAfter('#', "").ifBlank { null }
                        val resolved = resolvePath(dir, baseHref).lowercase()
                        val sp = spineByPath[resolved]
                        if (sp != null) {
                            out += TocEntry(label, sp.index, frag, depth)
                        }
                    }
                    walk(child, depth + 1)
                }
            }
            walk(navMap, 0)
            return out
        }

        private fun parseXml(stream: InputStream): org.w3c.dom.Document {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            return factory.newDocumentBuilder().parse(stream)
        }

        fun resolvePath(baseDir: String, relative: String): String {
            val cleaned = relative.substringBefore('#').substringBefore('?')
            val decoded = runCatching { URLDecoder.decode(cleaned, "UTF-8") }.getOrDefault(cleaned)
            val combined = if (decoded.startsWith("/")) decoded.trimStart('/') else baseDir + decoded
            return normalizeZipPath(combined)
        }

        fun normalizeZipPath(path: String): String {
            val parts = ArrayDeque<String>()
            for (seg in path.replace('\\', '/').split('/')) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.addLast(seg)
                }
            }
            return parts.joinToString("/")
        }

        fun mimeTypeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "xhtml", "html", "htm" -> "application/xhtml+xml"
            "css" -> "text/css"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "js" -> "application/javascript"
            else -> "application/octet-stream"
        }

        private fun Node.localNameOrTag(): String =
            (localName ?: nodeName).substringAfter(':').lowercase()

        private fun org.w3c.dom.NodeList.asSequence(): Sequence<Node> = sequence {
            for (i in 0 until length) yield(item(i))
        }
    }
}
