package dev.bluecarrel.app

import dev.bluecarrel.app.data.BceEncryptor
import dev.bluecarrel.app.data.BleClient
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.interfaces.ECPublicKey
import java.util.Random

class BceEncryptorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun toFixed32Bytes_handlesLeadingSignByteAndShortValues() {
        // 256-bit value with MSB=1 produces 33 bytes in BigInteger.toByteArray() (leading 0x00).
        val highBit = BigInteger("ff" + "11".repeat(31), 16)
        assertEquals(33, highBit.toByteArray().size)
        val fixedHigh = BceEncryptor.toFixed32Bytes(highBit)
        assertEquals(32, fixedHigh.size)
        assertEquals(0xFF.toByte(), fixedHigh[0])
        assertEquals(0x11.toByte(), fixedHigh[31])

        // Short value is left-padded with zeros to 32 bytes.
        val small = BigInteger("0102", 16)
        val fixedSmall = BceEncryptor.toFixed32Bytes(small)
        assertEquals(32, fixedSmall.size)
        for (i in 0 until 30) assertEquals(0.toByte(), fixedSmall[i])
        assertEquals(0x01.toByte(), fixedSmall[30])
        assertEquals(0x02.toByte(), fixedSmall[31])

        // Zero produces 32 zero bytes.
        val zero = BceEncryptor.toFixed32Bytes(BigInteger.ZERO)
        assertArrayEquals(ByteArray(32), zero)
    }

    @Test
    fun pagebook_roundtripHeaderLayoutAndDecrypt() {
        val recipient = BceEncryptor.generateKeyPair()
        val recipientPubHex = BceEncryptor.encodeUncompressedPublicKeyHex(recipient.public as ECPublicKey)
        assertEquals(130, recipientPubHex.length)
        assertTrue(recipientPubHex.startsWith("04"))
        assertTrue(BceEncryptor.isValidRecipientPubKeyHex(recipientPubHex))

        val page0 = ByteArray(48_000) { idx -> if (idx % 60 < 5) 0xFF.toByte() else 0xAA.toByte() }
        val page1 = ByteArray(48_000) { idx -> ((idx * 31) and 0xFF).toByte() }
        val title = "Dune — Arrakis"
        val author = "Frank Herbert"

        val bce = BceEncryptor.encryptPageBook(
            recipientPubKeyHex = recipientPubHex,
            pages = listOf(page0, page1),
            width = 480,
            height = 800,
            title = title,
            author = author,
            compress = true,
            complete = true,
        )

        // Verify exact binary header offsets per BCE1 spec.
        val bb = ByteBuffer.wrap(bce).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals('B'.code.toByte(), bce[0])
        assertEquals('C'.code.toByte(), bce[1])
        assertEquals('E'.code.toByte(), bce[2])
        assertEquals('1'.code.toByte(), bce[3])

        val titleUtf8 = title.toByteArray(Charsets.UTF_8)
        val authorUtf8 = author.toByteArray(Charsets.UTF_8)
        val expectedHeaderLen = 149 + titleUtf8.size + authorUtf8.size

        assertEquals(expectedHeaderLen, bb.getShort(4).toInt() and 0xFFFF)
        assertEquals(BceEncryptor.PAYLOAD_PAGEBOOK, bce[6].toInt() and 0xFF)
        assertEquals(BceEncryptor.FLAG_ZLIB or BceEncryptor.FLAG_COMPLETE, bce[7].toInt() and 0xFF)
        assertEquals(0x04.toByte(), bce[8]) // uncompressed P-256 ephemeral pubkey
        assertEquals(480, bb.getShort(129).toInt() and 0xFFFF)
        assertEquals(800, bb.getShort(131).toInt() and 0xFFFF)
        assertEquals(2, bb.getInt(133))
        assertEquals(0L, bb.getLong(137))
        assertEquals(titleUtf8.size, bb.getShort(145).toInt() and 0xFFFF)
        assertArrayEquals(titleUtf8, bce.copyOfRange(147, 147 + titleUtf8.size))
        val authorLenOff = 147 + titleUtf8.size
        assertEquals(authorUtf8.size, bb.getShort(authorLenOff).toInt() and 0xFFFF)
        assertArrayEquals(authorUtf8, bce.copyOfRange(authorLenOff + 2, authorLenOff + 2 + authorUtf8.size))

        // Chunk directory starts right at headerLen, 16 bytes per entry.
        val dirStart = expectedHeaderLen
        val firstOffset = bb.getLong(dirStart)
        val firstCipherLen = bb.getInt(dirStart + 8)
        val firstPlainLen = bb.getInt(dirStart + 12)
        assertEquals((dirStart + 2 * 16).toLong(), firstOffset)
        assertEquals(48_000, firstPlainLen)
        assertTrue(firstCipherLen in 1 until 48_000) // repetitive pattern compresses well

        // Roundtrip decrypt.
        val decrypted = BceEncryptor.decrypt(bce, recipient)
        assertEquals(BceEncryptor.PAYLOAD_PAGEBOOK, decrypted.header.payloadType)
        assertEquals(480, decrypted.header.width)
        assertEquals(800, decrypted.header.height)
        assertEquals(title, decrypted.header.title)
        assertEquals(author, decrypted.header.author)
        assertTrue(decrypted.header.isZlibCompressed)
        assertTrue(decrypted.header.isComplete)
        assertEquals(2, decrypted.chunks.size)
        assertArrayEquals(page0, decrypted.chunks[0])
        assertArrayEquals(page1, decrypted.chunks[1])

        // Also test uncompressed pagebook (flags = FLAG_COMPLETE only).
        val rawBce = BceEncryptor.encryptPageBook(
            recipientPubKeyHex = recipientPubHex,
            pages = listOf(page0),
            compress = false,
            complete = true,
        )
        val rawDecrypted = BceEncryptor.decrypt(rawBce, recipient)
        assertFalse(rawDecrypted.header.isZlibCompressed)
        assertArrayEquals(page0, rawDecrypted.chunks[0])
    }

    @Test
    fun epub_roundtripInMemoryAndFileStreaming() {
        val recipient = BceEncryptor.generateKeyPair()
        val pubHex = BceEncryptor.encodeUncompressedPublicKeyHex(recipient.public as ECPublicKey)

        // Synthetic 100 KB EPUB-like payload spanning multiple 32 KB chunks.
        val rng = Random(12345L)
        val epubBytes = ByteArray(100_123).also { rng.nextBytes(it) }
        epubBytes[0] = 'P'.code.toByte()
        epubBytes[1] = 'K'.code.toByte()

        val memBce = BceEncryptor.encryptEpub(
            recipientPubKeyHex = pubHex,
            epubBytes = epubBytes,
            title = "Foundation",
            author = "Isaac Asimov",
            compress = true,
            chunkSize = 32 * 1024,
        )
        val memDec = BceEncryptor.decrypt(memBce, recipient)
        assertEquals(BceEncryptor.PAYLOAD_EPUB, memDec.header.payloadType)
        assertEquals(0, memDec.header.width)
        assertEquals(0, memDec.header.height)
        assertEquals(epubBytes.size.toLong(), memDec.header.originalSize)
        assertEquals(4, memDec.header.chunkCount)
        assertArrayEquals(epubBytes, memDec.reassembledBytes())

        // File-streaming encryption path used during BLE EPUB upload.
        val inFile = File(tmp.root, "foundation.epub").apply { writeBytes(epubBytes) }
        val outFile = File(tmp.root, "foundation.bce")
        BceEncryptor.encryptEpubFile(
            recipientPubKeyHex = pubHex,
            inputEpub = inFile,
            outputBce = outFile,
            title = "Foundation",
            author = "Isaac Asimov",
            compress = true,
            chunkSize = 32 * 1024,
        )
        val fileDec = BceEncryptor.decrypt(outFile.readBytes(), recipient)
        assertEquals(epubBytes.size.toLong(), fileDec.header.originalSize)
        assertEquals("Foundation", fileDec.header.title)
        assertEquals("Isaac Asimov", fileDec.header.author)
        assertArrayEquals(epubBytes, fileDec.reassembledBytes())
    }

    @Test
    fun tamperDetection_rejectsModifiedWrappedKeyChunkOrWrongRecipient() {
        val recipient = BceEncryptor.generateKeyPair()
        val otherRecipient = BceEncryptor.generateKeyPair()
        val pubHex = BceEncryptor.encodeUncompressedPublicKeyHex(recipient.public as ECPublicKey)
        val epubBytes = "Hello BCE1 authenticated encryption test!".repeat(200).toByteArray(Charsets.UTF_8)

        val bce = BceEncryptor.encryptEpub(pubHex, epubBytes, title = "Tamper Test")

        // 1. Wrong recipient private key fails GCM tag verification on wrappedBookKey.
        try {
            BceEncryptor.decrypt(bce, otherRecipient)
            fail("Expected GeneralSecurityException for wrong recipient")
        } catch (_: GeneralSecurityException) {
            // expected
        }

        // 2. Flipping a bit inside wrappedBookKey (offset 81..128) fails GCM verification.
        val tamperedKey = bce.copyOf()
        tamperedKey[90] = (tamperedKey[90].toInt() xor 0x01).toByte()
        try {
            BceEncryptor.decrypt(tamperedKey, recipient)
            fail("Expected GeneralSecurityException for tampered wrappedBookKey")
        } catch (_: GeneralSecurityException) {
            // expected
        }

        // 3. Flipping a bit inside chunk ciphertext or GCM tag fails chunk verification.
        val tamperedChunk = bce.copyOf()
        tamperedChunk[tamperedChunk.size - 1] = (tamperedChunk[tamperedChunk.size - 1].toInt() xor 0x80).toByte()
        try {
            BceEncryptor.decrypt(tamperedChunk, recipient)
            fail("Expected GeneralSecurityException for tampered chunk payload")
        } catch (_: GeneralSecurityException) {
            // expected
        }
    }

    @Test
    fun aboutJson_parsesDevicePubKeyAndBceFeatures_andSafeFilename() {
        val kp = BceEncryptor.generateKeyPair()
        val validHex = BceEncryptor.encodeUncompressedPublicKeyHex(kp.public as ECPublicKey)
        val about = JSONObject(
            """
            {
              "device_pubkey": "${validHex.uppercase()}",
              "features": ["l2cap_coc", "bce_v1", "pagebook"]
            }
            """.trimIndent()
        )
        assertEquals(validHex, BleClient.parseAboutDevicePubKey(about))
        val features = BleClient.parseAboutFeatures(about)
        assertTrue(BleClient.FEATURE_BCE_V1 in features)
        assertTrue(BleClient.FEATURE_PAGEBOOK in features)

        val invalidAbout = JSONObject("""{"device_pubkey": "02abcd"}""")
        assertNull(BleClient.parseAboutDevicePubKey(invalidAbout))

        val safe = BceEncryptor.safeBceFilename("The Left Hand of Darkness: 50th Ed.!")
        assertTrue(safe.endsWith(".bce"))
        assertTrue(BleClient.isSafeTransferName(safe))
        assertNotNull(safe)
    }
}
