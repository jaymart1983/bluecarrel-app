package dev.bluecarrel.app.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Parsed BCE1 container header and chunk directory.
 */
data class BceChunkEntry(
    val fileOffset: Long,
    val cipherLen: Int,
    val plainLen: Int,
)

data class BceHeader(
    val headerLen: Int,
    val payloadType: Int,
    val flags: Int,
    val ephemeralPubKey: ByteArray,
    val bookNoncePrefix: ByteArray,
    val wrappedBookKey: ByteArray,
    val width: Int,
    val height: Int,
    val chunkCount: Int,
    val originalSize: Long,
    val title: String,
    val author: String,
    val chunks: List<BceChunkEntry>,
) {
    val isZlibCompressed: Boolean get() = (flags and BceEncryptor.FLAG_ZLIB) != 0
    val isComplete: Boolean get() = (flags and BceEncryptor.FLAG_COMPLETE) != 0
}

data class BceDecrypted(
    val header: BceHeader,
    val chunks: List<ByteArray>,
) {
    fun reassembledBytes(): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }
}

/**
 * Universal BCE1 device-bound container encryptor/decryptor.
 *
 * Matches the BCE1 binary specification shared with CarrelCast and Bluecarrel X4 Pro firmware:
 *  - ECDH on NIST P-256 (`secp256r1`) between an ephemeral keypair and the reader's `device_pubkey`
 *  - `wrapKey = SHA256("BCE1|WRAP|" || sharedX(32) || ephemeralPubKey(65) || recipientPubKey(65))`
 *  - `wrappedBookKey = AES-256-GCM(wrapKey, 12 zero bytes, aad="BCE1|KEY", bookKey(32))`
 *  - Chunks encrypted with `AES-256-GCM(bookKey, bookNoncePrefix(8) || uint32_le(i), aad="BCE1|CHUNK|" || uint32_le(i))`
 *  - Optional RFC 1950 zlib compression per chunk (`flags & 0x01`)
 */
object BceEncryptor {

    val MAGIC: ByteArray = byteArrayOf('B'.code.toByte(), 'C'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())

    const val PAYLOAD_PAGEBOOK: Int = 1
    const val PAYLOAD_EPUB: Int = 2

    const val FLAG_ZLIB: Int = 0x01
    const val FLAG_COMPLETE: Int = 0x02

    const val FIXED_HEADER_BYTES: Int = 149
    const val CHUNK_DIR_ENTRY_BYTES: Int = 16
    const val GCM_TAG_BYTES: Int = 16
    const val MAX_META_UTF8_BYTES: Int = 256
    const val DEFAULT_EPUB_CHUNK_BYTES: Int = 32 * 1024

    private val WRAP_PREFIX = "BCE1|WRAP|".toByteArray(Charsets.US_ASCII)
    private val KEY_AAD = "BCE1|KEY".toByteArray(Charsets.US_ASCII)
    private val CHUNK_AAD_PREFIX = "BCE1|CHUNK|".toByteArray(Charsets.US_ASCII)
    private val ZERO_NONCE_12 = ByteArray(12)
    private val secureRandom = SecureRandom()

    private val ecSpec: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    /** Generates a fresh NIST P-256 (`secp256r1`) keypair. */
    fun generateKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return kpg.generateKeyPair()
    }

    /**
     * Converts a non-negative [BigInteger] to an exact 32-byte unsigned big-endian array,
     * stripping Java's optional leading sign byte (`0x00` at length 33) and left-padding
     * values shorter than 32 bytes with zero bytes.
     */
    fun toFixed32Bytes(value: BigInteger): ByteArray {
        require(value.signum() >= 0) { "Expected non-negative BigInteger" }
        val raw = value.toByteArray()
        val srcOff: Int
        val srcLen: Int
        when {
            raw.size == 33 && raw[0] == 0.toByte() -> {
                srcOff = 1
                srcLen = 32
            }
            raw.size <= 32 -> {
                srcOff = 0
                srcLen = raw.size
            }
            else -> throw IllegalArgumentException("BigInteger exceeds 32 bytes (${raw.size})")
        }
        val out = ByteArray(32)
        System.arraycopy(raw, srcOff, out, 32 - srcLen, srcLen)
        return out
    }

    /** Encodes a P-256 public key as 65 uncompressed bytes: `0x04 || X(32) || Y(32)`. */
    fun encodeUncompressedPublicKey(pub: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        val x = toFixed32Bytes(pub.w.affineX)
        val y = toFixed32Bytes(pub.w.affineY)
        System.arraycopy(x, 0, out, 1, 32)
        System.arraycopy(y, 0, out, 33, 32)
        return out
    }

    /** Encodes a P-256 public key as 130 lowercase hex chars (`04...`). */
    fun encodeUncompressedPublicKeyHex(pub: ECPublicKey): String =
        bytesToHex(encodeUncompressedPublicKey(pub))

    /** Decodes a 65-byte uncompressed P-256 point (`0x04 || X(32) || Y(32)`). */
    fun decodeUncompressedPublicKey(raw65: ByteArray): ECPublicKey {
        require(raw65.size == 65 && raw65[0] == 0x04.toByte()) {
            "Expected 65-byte uncompressed secp256r1 public key starting with 0x04"
        }
        val x = BigInteger(1, raw65.copyOfRange(1, 33))
        val y = BigInteger(1, raw65.copyOfRange(33, 65))
        val point = ECPoint(x, y)
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(ECPublicKeySpec(point, ecSpec)) as ECPublicKey
    }

    /** True when [hex] is a valid 130-hex-char uncompressed secp256r1 public key (`04...`). */
    fun isValidRecipientPubKeyHex(hex: String?): Boolean {
        val trimmed = hex?.trim().orEmpty()
        if (trimmed.length != 130) return false
        val bytes = hexToBytesOrNull(trimmed) ?: return false
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) return false
        return runCatching { decodeUncompressedPublicKey(bytes) }.isSuccess
    }

    /**
     * Encrypts a sequence of packed 1-bit page buffers into a complete BCE1 `pagebook` byte array.
     * Each page must be `((width + 7) / 8) * height` bytes (48,000 bytes for `480x800`),
     * row-major, MSB-first, `1 = white`, `0 = black`.
     */
    fun encryptPageBook(
        recipientPubKeyHex: String,
        pages: List<ByteArray>,
        width: Int = 480,
        height: Int = 800,
        title: String = "",
        author: String = "",
        compress: Boolean = true,
        complete: Boolean = true,
    ): ByteArray {
        require(width in 1..0xFFFF && height in 1..0xFFFF) { "Invalid pagebook dimensions ${width}x$height" }
        val expectedPageBytes = ((width + 7) / 8) * height
        for (i in pages.indices) {
            require(pages[i].size == expectedPageBytes) {
                "Page $i has ${pages[i].size} bytes, expected $expectedPageBytes for ${width}x$height"
            }
        }
        return encryptChunks(
            recipientPubKeyHex = recipientPubKeyHex,
            payloadType = PAYLOAD_PAGEBOOK,
            width = width,
            height = height,
            originalSize = 0L,
            title = title,
            author = author,
            chunks = pages,
            compress = compress,
            complete = complete,
        )
    }

    /** Encrypts a pagebook directly to [outputFile] atomically. */
    fun encryptPageBookToFile(
        outputFile: File,
        recipientPubKeyHex: String,
        pages: List<ByteArray>,
        width: Int = 480,
        height: Int = 800,
        title: String = "",
        author: String = "",
        compress: Boolean = true,
        complete: Boolean = true,
    ): File {
        val bytes = encryptPageBook(
            recipientPubKeyHex = recipientPubKeyHex,
            pages = pages,
            width = width,
            height = height,
            title = title,
            author = author,
            compress = compress,
            complete = complete,
        )
        writeAtomic(outputFile, bytes)
        return outputFile
    }

    /** Encrypts an in-memory EPUB into a complete BCE1 `epub` byte array. */
    fun encryptEpub(
        recipientPubKeyHex: String,
        epubBytes: ByteArray,
        title: String = "",
        author: String = "",
        compress: Boolean = true,
        chunkSize: Int = DEFAULT_EPUB_CHUNK_BYTES,
    ): ByteArray {
        require(chunkSize > 0) { "chunkSize must be > 0" }
        val chunks = mutableListOf<ByteArray>()
        var off = 0
        while (off < epubBytes.size) {
            val end = minOf(off + chunkSize, epubBytes.size)
            chunks += epubBytes.copyOfRange(off, end)
            off = end
        }
        return encryptChunks(
            recipientPubKeyHex = recipientPubKeyHex,
            payloadType = PAYLOAD_EPUB,
            width = 0,
            height = 0,
            originalSize = epubBytes.size.toLong(),
            title = title,
            author = author,
            chunks = chunks,
            compress = compress,
            complete = true,
        )
    }

    /**
     * Encrypts [inputEpub] on disk into [outputBce] as a BCE1 `epub` container.
     * Streams chunks in [chunkSize]-byte slices to avoid holding the entire plaintext EPUB in memory.
     */
    fun encryptEpubFile(
        recipientPubKeyHex: String,
        inputEpub: File,
        outputBce: File,
        title: String = "",
        author: String = "",
        compress: Boolean = true,
        chunkSize: Int = DEFAULT_EPUB_CHUNK_BYTES,
    ): File {
        require(inputEpub.isFile && inputEpub.length() >= 0L) { "Input EPUB does not exist: $inputEpub" }
        require(chunkSize > 0) { "chunkSize must be > 0" }
        val originalSize = inputEpub.length()
        val recipientPubBytes = parseRecipientPubKeyBytes(recipientPubKeyHex)
        val recipientPub = decodeUncompressedPublicKey(recipientPubBytes)

        val ephPair = generateKeyPair()
        val ephPubBytes = encodeUncompressedPublicKey(ephPair.public as ECPublicKey)
        val sharedX = ecdhSharedX(ephPair.private as ECPrivateKey, recipientPub)
        val wrapKey = deriveWrapKey(sharedX, ephPubBytes, recipientPubBytes)

        val bookKey = ByteArray(32).also { secureRandom.nextBytes(it) }
        val bookNoncePrefix = ByteArray(8).also { secureRandom.nextBytes(it) }
        val wrappedBookKey = wrapBookKey(bookKey, wrapKey)

        val titleBytes = truncateUtf8(title, MAX_META_UTF8_BYTES)
        val authorBytes = truncateUtf8(author, MAX_META_UTF8_BYTES)
        val headerLen = FIXED_HEADER_BYTES + titleBytes.size + authorBytes.size
        val flags = (if (compress) FLAG_ZLIB else 0) or FLAG_COMPLETE

        val chunkCount = if (originalSize == 0L) 0 else ((originalSize + chunkSize - 1L) / chunkSize).toInt()
        val dirSize = chunkCount.toLong() * CHUNK_DIR_ENTRY_BYTES
        val payloadStart = headerLen.toLong() + dirSize

        val dirEntries = ArrayList<BceChunkEntry>(chunkCount)
        val payloadTemp = File(outputBce.parentFile ?: inputEpub.parentFile, ".${outputBce.name}.${System.nanoTime()}.payload")
        val finalTemp = File(outputBce.parentFile ?: inputEpub.parentFile, ".${outputBce.name}.${System.nanoTime()}.tmp")
        outputBce.parentFile?.mkdirs()

        try {
            var currentOffset = payloadStart
            var chunkIndex = 0
            inputEpub.inputStream().use { input ->
                FileOutputStream(payloadTemp).use { payloadOut ->
                    val buf = ByteArray(chunkSize)
                    while (true) {
                        val read = readFully(input, buf)
                        if (read <= 0) break
                        val raw = if (read == buf.size) buf else buf.copyOf(read)
                        val plain = if (compress) zlibCompress(raw) else raw
                        val cipherWithTag = encryptChunkPayload(bookKey, bookNoncePrefix, chunkIndex, plain)
                        val cipherLen = cipherWithTag.size - GCM_TAG_BYTES
                        dirEntries += BceChunkEntry(
                            fileOffset = currentOffset,
                            cipherLen = cipherLen,
                            plainLen = raw.size,
                        )
                        payloadOut.write(cipherWithTag)
                        currentOffset += cipherWithTag.size.toLong()
                        chunkIndex++
                    }
                }
            }
            require(chunkIndex == chunkCount) { "Chunk count mismatch: wrote $chunkIndex expected $chunkCount" }

            val headerBytes = buildHeaderBytes(
                payloadType = PAYLOAD_EPUB,
                flags = flags,
                ephemeralPubKey = ephPubBytes,
                bookNoncePrefix = bookNoncePrefix,
                wrappedBookKey = wrappedBookKey,
                width = 0,
                height = 0,
                chunkCount = chunkCount,
                originalSize = originalSize,
                titleBytes = titleBytes,
                authorBytes = authorBytes,
            )
            val dirBytes = buildChunkDirBytes(dirEntries)

            FileOutputStream(finalTemp).use { out ->
                out.write(headerBytes)
                out.write(dirBytes)
                payloadTemp.inputStream().use { pin ->
                    val copyBuf = ByteArray(32 * 1024)
                    while (true) {
                        val n = pin.read(copyBuf)
                        if (n <= 0) break
                        out.write(copyBuf, 0, n)
                    }
                }
            }
            if (!finalTemp.renameTo(outputBce)) {
                outputBce.delete()
                if (!finalTemp.renameTo(outputBce)) {
                    finalTemp.copyTo(outputBce, overwrite = true)
                    finalTemp.delete()
                }
            }
            return outputBce
        } finally {
            payloadTemp.delete()
            if (finalTemp.exists()) finalTemp.delete()
        }
    }

    /** Parses the BCE1 header and chunk directory without decrypting payloads. */
    fun parseHeader(data: ByteArray): BceHeader {
        require(data.size >= FIXED_HEADER_BYTES) { "BCE1 file too short (${data.size} bytes)" }
        for (i in 0..3) {
            require(data[i] == MAGIC[i]) { "Invalid BCE1 magic" }
        }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(4)
        val headerLen = bb.short.toInt() and 0xFFFF
        val payloadType = bb.get().toInt() and 0xFF
        val flags = bb.get().toInt() and 0xFF

        val ephPub = ByteArray(65).also { bb.get(it) }
        val noncePrefix = ByteArray(8).also { bb.get(it) }
        val wrappedKey = ByteArray(48).also { bb.get(it) }

        val width = bb.short.toInt() and 0xFFFF
        val height = bb.short.toInt() and 0xFFFF
        val chunkCount = bb.int
        require(chunkCount >= 0) { "Negative chunkCount" }
        val originalSize = bb.long
        val titleLen = bb.short.toInt() and 0xFFFF
        require(titleLen <= MAX_META_UTF8_BYTES) { "titleLen exceeds $MAX_META_UTF8_BYTES: $titleLen" }
        require(147 + titleLen + 2 <= data.size) { "BCE1 header truncated at title" }

        val titleBytes = ByteArray(titleLen).also { bb.get(it) }
        val authorLen = bb.short.toInt() and 0xFFFF
        require(authorLen <= MAX_META_UTF8_BYTES) { "authorLen exceeds $MAX_META_UTF8_BYTES: $authorLen" }
        val expectedHeaderLen = FIXED_HEADER_BYTES + titleLen + authorLen
        require(headerLen == expectedHeaderLen) {
            "headerLen mismatch: file=$headerLen expected=$expectedHeaderLen"
        }
        require(headerLen <= data.size) { "BCE1 header truncated at author" }
        val authorBytes = ByteArray(authorLen).also { bb.get(it) }

        val dirBytes = chunkCount.toLong() * CHUNK_DIR_ENTRY_BYTES
        require(headerLen.toLong() + dirBytes <= data.size.toLong()) {
            "BCE1 chunk directory truncated"
        }

        bb.position(headerLen)
        val chunks = ArrayList<BceChunkEntry>(chunkCount)
        for (i in 0 until chunkCount) {
            val offset = bb.long
            val cipherLen = bb.int
            val plainLen = bb.int
            require(offset >= headerLen.toLong() + dirBytes) { "Chunk $i offset inside header/dir: $offset" }
            require(cipherLen >= 0 && plainLen >= 0) { "Chunk $i has negative length" }
            chunks += BceChunkEntry(fileOffset = offset, cipherLen = cipherLen, plainLen = plainLen)
        }

        return BceHeader(
            headerLen = headerLen,
            payloadType = payloadType,
            flags = flags,
            ephemeralPubKey = ephPub,
            bookNoncePrefix = noncePrefix,
            wrappedBookKey = wrappedKey,
            width = width,
            height = height,
            chunkCount = chunkCount,
            originalSize = originalSize,
            title = String(titleBytes, Charsets.UTF_8),
            author = String(authorBytes, Charsets.UTF_8),
            chunks = chunks,
        )
    }

    /**
     * Decrypts a complete BCE1 byte array using the recipient's P-256 [KeyPair].
     * Throws [GeneralSecurityException] on any GCM authentication failure (tampering or wrong key).
     */
    fun decrypt(data: ByteArray, recipientKeyPair: KeyPair): BceDecrypted =
        decrypt(
            data = data,
            recipientPrivateKey = recipientKeyPair.private as ECPrivateKey,
            recipientPubKey65 = encodeUncompressedPublicKey(recipientKeyPair.public as ECPublicKey),
        )

    /** Decrypts a complete BCE1 byte array using the recipient's private key and 65-byte public key. */
    fun decrypt(
        data: ByteArray,
        recipientPrivateKey: ECPrivateKey,
        recipientPubKey65: ByteArray,
    ): BceDecrypted {
        val header = parseHeader(data)
        val ephPub = decodeUncompressedPublicKey(header.ephemeralPubKey)
        val sharedX = ecdhSharedX(recipientPrivateKey, ephPub)
        val wrapKey = deriveWrapKey(sharedX, header.ephemeralPubKey, recipientPubKey65)
        val bookKey = unwrapBookKey(header.wrappedBookKey, wrapKey)

        val outChunks = ArrayList<ByteArray>(header.chunkCount)
        for (i in header.chunks.indices) {
            val entry = header.chunks[i]
            val end = entry.fileOffset + entry.cipherLen.toLong() + GCM_TAG_BYTES
            require(entry.fileOffset >= 0 && end <= data.size.toLong()) {
                "Chunk $i payload out of bounds ($entry)"
            }
            val cipherWithTag = data.copyOfRange(entry.fileOffset.toInt(), end.toInt())
            val plain = decryptChunkPayload(bookKey, header.bookNoncePrefix, i, cipherWithTag)
            require(plain.size == entry.cipherLen) { "Chunk $i cipherLen mismatch" }
            val raw = if (header.isZlibCompressed) {
                zlibDecompress(plain, entry.plainLen)
            } else {
                plain
            }
            require(raw.size == entry.plainLen) {
                "Chunk $i plainLen mismatch: got=${raw.size} expected=${entry.plainLen}"
            }
            outChunks += raw
        }

        if (header.payloadType == PAYLOAD_EPUB) {
            val total = outChunks.sumOf { it.size.toLong() }
            require(total == header.originalSize) {
                "EPUB originalSize mismatch: got=$total expected=${header.originalSize}"
            }
        }
        return BceDecrypted(header = header, chunks = outChunks)
    }

    /** Builds a BLE-safe `.bce` filename (`^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$`). */
    fun safeBceFilename(title: String, fallback: String = "book"): String {
        val cleaned = title.trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '.', '-')
            .take(86)
        val stem = if (cleaned.isNotEmpty() && cleaned[0].isLetterOrDigit()) cleaned else fallback
        return "$stem.bce"
    }

    // ---------------------------------------------------------------- internals

    private fun encryptChunks(
        recipientPubKeyHex: String,
        payloadType: Int,
        width: Int,
        height: Int,
        originalSize: Long,
        title: String,
        author: String,
        chunks: List<ByteArray>,
        compress: Boolean,
        complete: Boolean,
    ): ByteArray {
        val recipientPubBytes = parseRecipientPubKeyBytes(recipientPubKeyHex)
        val recipientPub = decodeUncompressedPublicKey(recipientPubBytes)

        val ephPair = generateKeyPair()
        val ephPubBytes = encodeUncompressedPublicKey(ephPair.public as ECPublicKey)
        val sharedX = ecdhSharedX(ephPair.private as ECPrivateKey, recipientPub)
        val wrapKey = deriveWrapKey(sharedX, ephPubBytes, recipientPubBytes)

        val bookKey = ByteArray(32).also { secureRandom.nextBytes(it) }
        val bookNoncePrefix = ByteArray(8).also { secureRandom.nextBytes(it) }
        val wrappedBookKey = wrapBookKey(bookKey, wrapKey)

        val titleBytes = truncateUtf8(title, MAX_META_UTF8_BYTES)
        val authorBytes = truncateUtf8(author, MAX_META_UTF8_BYTES)
        val headerLen = FIXED_HEADER_BYTES + titleBytes.size + authorBytes.size
        val flags = (if (compress) FLAG_ZLIB else 0) or (if (complete) FLAG_COMPLETE else 0)

        val dirBytesLen = chunks.size * CHUNK_DIR_ENTRY_BYTES
        val encryptedPayloads = ArrayList<ByteArray>(chunks.size)
        val dirEntries = ArrayList<BceChunkEntry>(chunks.size)
        var currentOffset = headerLen.toLong() + dirBytesLen.toLong()

        for (i in chunks.indices) {
            val raw = chunks[i]
            val plain = if (compress) zlibCompress(raw) else raw
            val cipherWithTag = encryptChunkPayload(bookKey, bookNoncePrefix, i, plain)
            val cipherLen = cipherWithTag.size - GCM_TAG_BYTES
            dirEntries += BceChunkEntry(
                fileOffset = currentOffset,
                cipherLen = cipherLen,
                plainLen = raw.size,
            )
            encryptedPayloads += cipherWithTag
            currentOffset += cipherWithTag.size.toLong()
        }

        val headerBytes = buildHeaderBytes(
            payloadType = payloadType,
            flags = flags,
            ephemeralPubKey = ephPubBytes,
            bookNoncePrefix = bookNoncePrefix,
            wrappedBookKey = wrappedBookKey,
            width = width,
            height = height,
            chunkCount = chunks.size,
            originalSize = originalSize,
            titleBytes = titleBytes,
            authorBytes = authorBytes,
        )
        val dirBytes = buildChunkDirBytes(dirEntries)

        val out = ByteArray(currentOffset.toInt())
        var pos = 0
        System.arraycopy(headerBytes, 0, out, pos, headerBytes.size)
        pos += headerBytes.size
        System.arraycopy(dirBytes, 0, out, pos, dirBytes.size)
        pos += dirBytes.size
        for (p in encryptedPayloads) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun buildHeaderBytes(
        payloadType: Int,
        flags: Int,
        ephemeralPubKey: ByteArray,
        bookNoncePrefix: ByteArray,
        wrappedBookKey: ByteArray,
        width: Int,
        height: Int,
        chunkCount: Int,
        originalSize: Long,
        titleBytes: ByteArray,
        authorBytes: ByteArray,
    ): ByteArray {
        val headerLen = FIXED_HEADER_BYTES + titleBytes.size + authorBytes.size
        val bb = ByteBuffer.allocate(headerLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(MAGIC)
        bb.putShort(headerLen.toShort())
        bb.put(payloadType.toByte())
        bb.put(flags.toByte())
        bb.put(ephemeralPubKey)
        bb.put(bookNoncePrefix)
        bb.put(wrappedBookKey)
        bb.putShort(width.toShort())
        bb.putShort(height.toShort())
        bb.putInt(chunkCount)
        bb.putLong(originalSize)
        bb.putShort(titleBytes.size.toShort())
        bb.put(titleBytes)
        bb.putShort(authorBytes.size.toShort())
        bb.put(authorBytes)
        return bb.array()
    }

    private fun buildChunkDirBytes(entries: List<BceChunkEntry>): ByteArray {
        val bb = ByteBuffer.allocate(entries.size * CHUNK_DIR_ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (e in entries) {
            bb.putLong(e.fileOffset)
            bb.putInt(e.cipherLen)
            bb.putInt(e.plainLen)
        }
        return bb.array()
    }

    private fun ecdhSharedX(privateKey: ECPrivateKey, peerPublicKey: ECPublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublicKey, true)
        val raw = ka.generateSecret()
        return toFixed32Bytes(BigInteger(1, raw))
    }

    internal fun deriveWrapKey(
        sharedX32: ByteArray,
        ephemeralPub65: ByteArray,
        recipientPub65: ByteArray,
    ): ByteArray {
        require(sharedX32.size == 32 && ephemeralPub65.size == 65 && recipientPub65.size == 65)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(WRAP_PREFIX)
        md.update(sharedX32)
        md.update(ephemeralPub65)
        md.update(recipientPub65)
        return md.digest()
    }

    private fun wrapBookKey(bookKey32: ByteArray, wrapKey32: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrapKey32, "AES"), GCMParameterSpec(128, ZERO_NONCE_12))
        cipher.updateAAD(KEY_AAD)
        val wrapped = cipher.doFinal(bookKey32)
        require(wrapped.size == 48) { "Expected 48-byte wrappedBookKey, got ${wrapped.size}" }
        return wrapped
    }

    private fun unwrapBookKey(wrapped48: ByteArray, wrapKey32: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(wrapKey32, "AES"), GCMParameterSpec(128, ZERO_NONCE_12))
        cipher.updateAAD(KEY_AAD)
        val key = cipher.doFinal(wrapped48)
        require(key.size == 32) { "Expected 32-byte bookKey, got ${key.size}" }
        return key
    }

    private fun chunkNonce(bookNoncePrefix8: ByteArray, index: Int): ByteArray {
        val out = ByteArray(12)
        System.arraycopy(bookNoncePrefix8, 0, out, 0, 8)
        putLe32(out, 8, index)
        return out
    }

    private fun chunkAad(index: Int): ByteArray {
        val out = ByteArray(15)
        System.arraycopy(CHUNK_AAD_PREFIX, 0, out, 0, 11)
        putLe32(out, 11, index)
        return out
    }

    private fun encryptChunkPayload(
        bookKey32: ByteArray,
        bookNoncePrefix8: ByteArray,
        index: Int,
        plaintext: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(bookKey32, "AES"),
            GCMParameterSpec(128, chunkNonce(bookNoncePrefix8, index)),
        )
        cipher.updateAAD(chunkAad(index))
        return cipher.doFinal(plaintext)
    }

    private fun decryptChunkPayload(
        bookKey32: ByteArray,
        bookNoncePrefix8: ByteArray,
        index: Int,
        cipherWithTag: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(bookKey32, "AES"),
            GCMParameterSpec(128, chunkNonce(bookNoncePrefix8, index)),
        )
        cipher.updateAAD(chunkAad(index))
        return cipher.doFinal(cipherWithTag)
    }

    internal fun zlibCompress(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, false)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(raw.size.coerceAtLeast(64))
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
                else if (deflater.needsInput()) break
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun zlibDecompress(compressed: ByteArray, expectedLen: Int): ByteArray {
        val inflater = Inflater(false)
        try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(expectedLen.coerceAtLeast(64))
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val full = text.toByteArray(Charsets.UTF_8)
        if (full.size <= maxBytes) return full
        var len = maxBytes
        // Do not slice in the middle of a multi-byte UTF-8 continuation sequence (10xxxxxx).
        while (len > 0 && (full[len].toInt() and 0xC0) == 0x80) {
            len--
        }
        return full.copyOf(len)
    }

    private fun parseRecipientPubKeyBytes(hex: String): ByteArray {
        val trimmed = hex.trim()
        val bytes = hexToBytesOrNull(trimmed)
            ?: throw IllegalArgumentException("Recipient public key must be valid hex")
        require(bytes.size == 65 && bytes[0] == 0x04.toByte()) {
            "Recipient public key must be 130 hex chars (65 bytes starting with 0x04)"
        }
        return bytes
    }

    private fun hexToBytesOrNull(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun putLe32(out: ByteArray, at: Int, value: Int) {
        out[at] = (value and 0xFF).toByte()
        out[at + 1] = ((value ushr 8) and 0xFF).toByte()
        out[at + 2] = ((value ushr 16) and 0xFF).toByte()
        out[at + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }
}
