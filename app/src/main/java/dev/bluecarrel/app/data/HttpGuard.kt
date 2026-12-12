package dev.bluecarrel.app.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The network rules every HTTP client in the app follows (security v2, section 4):
 * HTTPS only, credentials only to the configured server, and a size cap on every
 * response.
 */
object HttpGuard {
    const val OPDS_FEED_MAX = 5L * 1024 * 1024
    const val COVER_MAX = 2L * 1024 * 1024
    const val KOSYNC_MAX = 256L * 1024
    const val BOOK_MAX = 300L * 1024 * 1024
    const val MANIFEST_MAX = 64L * 1024
    const val FIRMWARE_MAX = 8L * 1024 * 1024

    // This app's own update. The APK is about 21 MB; the cap leaves room to grow
    // without letting a wrong URL feed the phone a gigabyte. The releases list is
    // asked for ten at a time, which is about 60 KB.
    const val APK_MAX = 48L * 1024 * 1024
    const val RELEASES_MAX = 512L * 1024
    const val SUMS_MAX = 64L * 1024

    // Remote Reader bridge payloads: JSON status/manifests, live preview frames, and 1-bit pages.
    const val REMOTE_JSON_MAX = 2L * 1024 * 1024
    const val REMOTE_FRAME_MAX = 8L * 1024 * 1024
    const val REMOTE_PAGE_MAX = 4L * 1024 * 1024

    /** An absolute https:// URL that parses. */
    fun isHttps(url: String): Boolean {
        val v = url.trim()
        return v.startsWith("https://", ignoreCase = true) && v.toHttpUrlOrNull() != null
    }

    /**
     * Validates the Remote Reader bridge URL: allows any valid `https://` URL, or
     * `http://` strictly for Tailscale (`*.ts.net`, `100.64.0.0/10`) and private LAN/local hosts.
     * Public internet `http://` URLs are rejected.
     */
    fun isRemoteReaderUrl(url: String): Boolean {
        val v = url.trim()
        val parsed = v.toHttpUrlOrNull() ?: return false
        if (parsed.isHttps) return true
        if (!parsed.scheme.equals("http", ignoreCase = true)) return false
        return isLocalOrTailscaleHost(parsed.host)
    }

    /** True for Tailscale MagicDNS/CGNAT hosts, mDNS/LAN suffixes, loopback, and RFC1918 IPv4. */
    fun isLocalOrTailscaleHost(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost" || h == "::1") return true
        if (h.endsWith(".ts.net") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) {
            return true
        }
        val parts = h.split('.')
        if (parts.size == 4) {
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val (a, b, _, _) = octets
            return a == 127 ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        }
        return false
    }

    /**
     * True when [url] may carry the account's credentials: https, and the same
     * scheme, host and port as [configured]. Anything else (a cover on a CDN, a
     * feed link to another server, plain http) is fetched without them.
     */
    fun sameOrigin(url: HttpUrl, configured: String): Boolean {
        val base = configured.trim().toHttpUrlOrNull() ?: return false
        return url.isHttps && base.isHttps &&
            url.scheme == base.scheme && url.host == base.host && url.port == base.port
    }

    fun sameOrigin(url: String, configured: String): Boolean =
        url.toHttpUrlOrNull()?.let { sameOrigin(it, configured) } ?: false

    /**
     * True when [url] and [configured] are both HTTPS and share the same registrable site
     * (e.g. `gateway.ebooks.com` and `download.ebooks.com`). Used for OPDS OAuth Bearer tokens
     * where catalog and download endpoints live on sibling subdomains of the same store.
     */
    fun sameSite(url: HttpUrl, configured: String): Boolean {
        val base = configured.trim().toHttpUrlOrNull() ?: return false
        if (!url.isHttps || !base.isHttps) return false
        if (url.host.equals(base.host, ignoreCase = true) && url.port == base.port) return true
        val a = registrableDomain(url.host) ?: return false
        val b = registrableDomain(base.host) ?: return false
        return a.equals(b, ignoreCase = true)
    }

    fun sameSite(url: String, configured: String): Boolean =
        url.toHttpUrlOrNull()?.let { sameSite(it, configured) } ?: false

    private fun registrableDomain(host: String): String? {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty() || h == "localhost" || h.all { it.isDigit() || it == '.' } || h.contains(':')) return null
        val parts = h.split('.')
        if (parts.size < 2) return null
        val twoPartTlds = setOf("co.uk", "org.uk", "ac.uk", "com.au", "net.au", "org.au", "co.nz", "co.jp", "com.br", "co.in")
        val tail2 = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (tail2 in twoPartTlds) {
            if (parts.size >= 3) "${parts[parts.size - 3]}.$tail2" else null
        } else {
            tail2
        }
    }

    class TooLarge(what: String) : IOException("$what is too large")

    /** Refuses a body whose Content-Length is over [max]. */
    fun checkDeclared(resp: Response, max: Long, what: String) {
        val declared = resp.body?.contentLength() ?: -1L
        if (declared > max) throw TooLarge(what)
    }

    /** The whole body, capped at [max] bytes by Content-Length and by count. */
    fun bytes(resp: Response, max: Long, what: String = "Response"): ByteArray {
        checkDeclared(resp, max, what)
        val body = resp.body ?: return ByteArray(0)
        CappedInputStream(body.byteStream(), max, what).use { input ->
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            return out.toByteArray()
        }
    }

    fun string(resp: Response, max: Long, what: String = "Response"): String =
        String(bytes(resp, max, what), Charsets.UTF_8)

    /** Throws [TooLarge] once more than [max] bytes have been read. */
    class CappedInputStream(
        input: InputStream,
        private val max: Long,
        private val what: String,
    ) : FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bump(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bump(n.toLong())
            return n
        }

        override fun skip(n: Long): Long {
            val s = super.skip(n)
            if (s > 0) bump(s)
            return s
        }

        private fun bump(n: Long) {
            count += n
            if (count > max) throw TooLarge(what)
        }
    }
}
