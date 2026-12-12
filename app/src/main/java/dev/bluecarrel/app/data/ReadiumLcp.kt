package dev.bluecarrel.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Readium LCP (ISO/IEC 23078-2) client for Android + BLE handoff to X4 Pro.
 *
 * Implements the standard LCP crypto flow using Android's built-in JCA:
 *   1. Parse `.lcpl` license JSON (`id`, `encryption`, `rights`, `links`)
 *   2. Derive `user_key = SHA-256(passphrase)`
 *   3. Verify `encryption.user_key.key_check` decrypts to `license.id`
 *   4. Decrypt 32-byte `content_key` from `encryption.content_key.encrypted_value`
 *   5. Check License Status Document (`status` link) for active/revoked/expired
 *   6. Hand `content_key` + `rights_start`/`rights_end` to X4 Pro over Security v2 BLE
 *
 * Prototype / EDRLab test-environment compatible out of the box (no account required
 * to test against EDRLab's public test server). Commercial production bookstores
 * require EDRLab client certification.
 */
object ReadiumLcp {

    data class LicenseDocument(
        val id: String,
        val provider: String,
        val profile: String,
        val encryptedContentKeyB64: String,
        val keyCheckB64: String,
        val passphraseHint: String,
        val rightsStartEpoch: Long = 0L,
        val rightsEndEpoch: Long = 0L,
        val publicationHref: String? = null,
        val statusHref: String? = null,
        val rawJson: String = "",
    )

    data class UnlockedLicense(
        val bookFilename: String,
        val licenseId: String,
        val provider: String,
        val contentKeyHex: String,
        val rightsStartEpoch: Long = 0L,
        val rightsEndEpoch: Long = 0L,
        val status: String = "active",
    ) {
        fun contentKeyBytes(): ByteArray = hexToBytes(contentKeyHex)
        fun isExpired(nowEpoch: Long = System.currentTimeMillis() / 1000L): Boolean =
            (rightsStartEpoch > 0L && nowEpoch < rightsStartEpoch) ||
                (rightsEndEpoch > 0L && nowEpoch > rightsEndEpoch)
    }

    fun parseLicense(jsonText: String): LicenseDocument {
        val root = JSONObject(jsonText)
        val id = root.optString("id").trim().ifBlank { error("LCP license missing id") }
        val provider = root.optString("provider").trim()
        val enc = root.optJSONObject("encryption") ?: error("LCP license missing encryption block")
        val profile = enc.optString("profile").trim()
        val contentKeyB64 = enc.optJSONObject("content_key")?.optString("encrypted_value").orEmpty().trim()
        val userKeyObj = enc.optJSONObject("user_key") ?: error("LCP license missing user_key block")
        val keyCheckB64 = userKeyObj.optString("key_check").trim()
        val hint = userKeyObj.optString("text_hint").trim()
        if (contentKeyB64.isEmpty() || keyCheckB64.isEmpty()) error("Incomplete LCP encryption keys")

        val rights = root.optJSONObject("rights")
        val start = parseIsoEpoch(rights?.optString("start"))
        val end = parseIsoEpoch(rights?.optString("end"))

        var pubHref: String? = null
        var statusHref: String? = null
        root.optJSONArray("links")?.let { links ->
            for (i in 0 until links.length()) {
                val l = links.optJSONObject(i) ?: continue
                val rel = l.optString("rel").lowercase()
                val href = l.optString("href").trim().takeIf { it.isNotEmpty() } ?: continue
                when (rel) {
                    "publication" -> pubHref = href
                    "status" -> statusHref = href
                }
            }
        }

        return LicenseDocument(
            id = id,
            provider = provider,
            profile = profile,
            encryptedContentKeyB64 = contentKeyB64,
            keyCheckB64 = keyCheckB64,
            passphraseHint = hint,
            rightsStartEpoch = start,
            rightsEndEpoch = end,
            publicationHref = pubHref,
            statusHref = statusHref,
            rawJson = jsonText,
        )
    }

    /** Extracts embedded `META-INF/license.lcpl` from an LCP-protected EPUB, or null if unencrypted. */
    fun readEmbeddedLicense(epubFile: File): LicenseDocument? = runCatching {
        ZipFile(epubFile).use { zip ->
            val entry = zip.getEntry("META-INF/license.lcpl") ?: return null
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseLicense(text)
        }
    }.getOrNull()

    /**
     * Unlocks a Readium LCP license with a plaintext [passphrase].
     * Verifies `key_check` equals `license.id`, then decrypts the 32-byte AES-256 content key.
     */
    fun unlock(license: LicenseDocument, passphrase: String, bookFilename: String): UnlockedLicense {
        val userKey = MessageDigest.getInstance("SHA-256")
            .digest(passphrase.toByteArray(Charsets.UTF_8))
        return unlockWithUserKey(license, userKey, bookFilename)
    }

    /**
     * Unlocks a Readium LCP license with an OPDS-supplied `lcp_hashed_passphrase`
     * (either 32-byte Base64 from OPDS 2.0 or 64-char hex from OPDS 1.2).
     */
    fun unlockWithHashedPassphrase(
        license: LicenseDocument,
        hashedPassphrase: String,
        bookFilename: String,
    ): UnlockedLicense {
        val trimmed = hashedPassphrase.trim()
        val userKey = when {
            trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ->
                hexToBytes(trimmed)
            else -> runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull()
                ?: runCatching { Base64.getUrlDecoder().decode(trimmed) }.getOrNull()
                ?: error("Invalid LCP hashed passphrase encoding")
        }
        if (userKey.size != 32) error("Unexpected LCP hashed passphrase length (${userKey.size})")
        return unlockWithUserKey(license, userKey, bookFilename)
    }

    fun unlockWithUserKey(
        license: LicenseDocument,
        userKey: ByteArray,
        bookFilename: String,
    ): UnlockedLicense {
        val keyCheckCipher = Base64.getDecoder().decode(license.keyCheckB64)
        val keyCheckPlain = decryptAes256CbcXmlEnc(userKey, keyCheckCipher)
            ?: error("Incorrect passphrase")
        val decryptedId = String(keyCheckPlain, Charsets.UTF_8)
        if (decryptedId != license.id) error("Incorrect passphrase")

        val contentKeyCipher = Base64.getDecoder().decode(license.encryptedContentKeyB64)
        val contentKey = decryptAes256CbcXmlEnc(userKey, contentKeyCipher)
            ?: error("Could not decrypt LCP content key")
        if (contentKey.size != 32) error("Unexpected LCP content key size (${contentKey.size})")

        return UnlockedLicense(
            bookFilename = bookFilename,
            licenseId = license.id,
            provider = license.provider,
            contentKeyHex = bytesToHex(contentKey),
            rightsStartEpoch = license.rightsStartEpoch,
            rightsEndEpoch = license.rightsEndEpoch,
            status = "active",
        )
    }

    /** Checks the LCP License Status Document online (`active`/`ready` vs `revoked`/`expired`/`cancelled`). */
    suspend fun checkLicenseStatus(http: OkHttpClient, statusUrl: String): String = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(statusUrl)) return@withContext "unknown"
        runCatching {
            val req = Request.Builder().url(statusUrl).header("Accept", "application/vnd.readium.license.status.v1.0+json").get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use "unknown"
                val obj = JSONObject(HttpGuard.string(resp, 128 * 1024, "LCP status"))
                obj.optString("status").lowercase().ifBlank { "unknown" }
            }
        }.getOrDefault("unknown")
    }

    /**
     * Decrypts a single LCP AES-256-CBC ciphertext buffer (16-byte IV prefix + W3C XML-Enc padding)
     * and optionally inflates raw DEFLATE when `deflateCompressed == true`.
     */
    fun decryptResource(contentKey: ByteArray, cipherBytes: ByteArray, deflateCompressed: Boolean): ByteArray? {
        val plain = decryptAes256CbcXmlEnc(contentKey, cipherBytes) ?: return null
        if (!deflateCompressed) return plain
        return runCatching {
            InflaterInputStream(ByteArrayInputStream(plain), Inflater(true)).use { it.readBytes() }
        }.getOrNull()
    }

    internal fun decryptAes256CbcXmlEnc(key: ByteArray, data: ByteArray): ByteArray? {
        if (key.size != 32 || data.size < 32 || ((data.size - 16) % 16) != 0) return null
        return runCatching {
            val iv = data.copyOfRange(0, 16)
            val body = data.copyOfRange(16, data.size)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val plain = cipher.doFinal(body)
            val pad = plain[plain.lastIndex].toInt() and 0xFF
            if (pad !in 1..16 || pad > plain.size) return null
            plain.copyOfRange(0, plain.size - pad)
        }.getOrNull()
    }

    /** Encrypts with AES-256-CBC + W3C XML-Enc padding (used by unit tests). */
    internal fun encryptAes256CbcXmlEnc(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val padLen = 16 - (plaintext.size % 16)
        val padded = ByteArray(plaintext.size + padLen)
        System.arraycopy(plaintext, 0, padded, 0, plaintext.size)
        padded[padded.lastIndex] = padLen.toByte()
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return iv + cipher.doFinal(padded)
    }

    private fun parseIsoEpoch(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(iso.trim()).epochSecond }.getOrDefault(0L)
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}

/** Local store of unlocked Readium LCP licenses on-phone for BLE handoff and in-app reading. */
class LcpLicenseStore(private val file: File) {

    @Synchronized
    fun all(): Map<String, ReadiumLcp.UnlockedLicense> {
        if (!file.exists() || file.length() == 0L) return emptyMap()
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return emptyMap()
        val entries = root.optJSONObject("licenses") ?: return emptyMap()
        val out = LinkedHashMap<String, ReadiumLcp.UnlockedLicense>()
        val keys = entries.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val o = entries.optJSONObject(name) ?: continue
            out[name] = ReadiumLcp.UnlockedLicense(
                bookFilename = name,
                licenseId = o.optString("license_id"),
                provider = o.optString("provider"),
                contentKeyHex = o.optString("content_key_hex"),
                rightsStartEpoch = o.optLong("rights_start", 0L),
                rightsEndEpoch = o.optLong("rights_end", 0L),
                status = o.optString("status", "active"),
            )
        }
        return out
    }

    @Synchronized
    fun get(bookFilename: String): ReadiumLcp.UnlockedLicense? = all()[bookFilename]

    @Synchronized
    fun put(license: ReadiumLcp.UnlockedLicense) {
        val map = all().toMutableMap()
        map[license.bookFilename] = license
        save(map)
    }

    @Synchronized
    fun remove(bookFilename: String) {
        val map = all().toMutableMap()
        if (map.remove(bookFilename) != null) save(map)
    }

    private fun save(map: Map<String, ReadiumLcp.UnlockedLicense>) {
        runCatching {
            file.parentFile?.mkdirs()
            val obj = JSONObject()
            for ((name, l) in map) {
                obj.put(
                    name,
                    JSONObject()
                        .put("license_id", l.licenseId)
                        .put("provider", l.provider)
                        .put("content_key_hex", l.contentKeyHex)
                        .put("rights_start", l.rightsStartEpoch)
                        .put("rights_end", l.rightsEndEpoch)
                        .put("status", l.status),
                )
            }
            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            tmp.writeText(JSONObject().put("version", 1).put("licenses", obj).toString(2))
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }
}
