package dev.bluecarrel.app

import dev.bluecarrel.app.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MultiSourceAndLcpTest {

    @Test
    fun `BookIdentity prioritizes ASIN then ISBN then Calibre UUID then hash`() {
        assertEquals(
            "B08N5WRWNW",
            BookIdentity.canonicalKey(
                asin = "amazon:b08n5wrwnw",
                isbn = "978-0-14-312774-1",
                calibreUuid = "urn:uuid:12345678-1234-1234-1234-123456789abc",
                fallbackHash = "deadbeef",
            )
        )
        assertEquals(
            "9780143127741",
            BookIdentity.canonicalKey(
                asin = null,
                isbn = "urn:isbn:978-0-14-312774-1",
                calibreUuid = "urn:uuid:12345678-1234-1234-1234-123456789abc",
                fallbackHash = "deadbeef",
            )
        )
        assertEquals(
            "12345678-1234-1234-1234-123456789abc",
            BookIdentity.canonicalKey(
                calibreUuid = "urn:uuid:12345678-1234-1234-1234-123456789ABC",
                fallbackHash = "deadbeef",
            )
        )
        assertEquals("deadbeef", BookIdentity.canonicalKey(fallbackHash = "deadbeef"))
    }

    @Test
    fun `EpubMetadataIO writes enriched metadata and ASIN into EPUB keeping mimetype stored first`() {
        val epub = createMinimalEpub("Sparse Title", "")
        try {
            val before = EpubMetadataIO.read(epub, includeCoverBytes = false)
            assertNotNull(before)
            assertEquals("Sparse Title", before!!.title)
            assertEquals("", before.asin)

            val enriched = before.copy(
                author = "Frank Herbert",
                publisher = "Chilton",
                published = "1965",
                asin = "B00B7NPRY8",
                isbn = "9780441172719",
                tags = listOf("Sci-Fi", "Classic"),
                series = "Dune",
                seriesIndex = 1.0,
            )
            assertTrue(EpubMetadataIO.writeMetadata(epub, enriched))

            // Verify mimetype is still first and uncompressed (STORED)
            ZipFile(epub).use { zip ->
                val first = zip.entries().nextElement()
                assertEquals("mimetype", first.name)
                assertEquals(ZipEntry.STORED, first.method)
            }

            val after = EpubMetadataIO.read(epub, includeCoverBytes = false)!!
            assertEquals("Sparse Title", after.title)
            assertEquals("Frank Herbert", after.author)
            assertEquals("B00B7NPRY8", after.asin)
            assertEquals("9780441172719", after.isbn)
            assertEquals("Dune", after.series)
            assertEquals(1.0, after.seriesIndex, 0.001)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun `ZipRangeMetadata extracts OPF metadata from byte ranges without downloading full archive`() {
        val epub = createMinimalEpub("Range Test Book", "Ursula K. Le Guin", asin = "B000FC1K9W")
        try {
            val allBytes = epub.readBytes()
            val meta = ZipRangeMetadata.readOpfFromRange(allBytes.size.toLong()) { start, end ->
                allBytes.copyOfRange(start.toInt(), end.toInt() + 1)
            }
            assertNotNull(meta)
            assertEquals("Range Test Book", meta!!.title)
            assertEquals("Ursula K. Le Guin", meta.author)
            assertEquals("B000FC1K9W", meta.asin)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun `PublicMetadataLookup parses Open Library ASIN and Google Books fields`() {
        val olJson = """
            {"docs":[{"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,
              "publisher":["Ace"],"isbn":["9780441172719"],"id_amazon":["B00B7NPRY8"],
              "subject":["Science Fiction"],"cover_i":12345}]}
        """.trimIndent()
        val ol = PublicMetadataLookup.parseOpenLibraryJson(olJson)!!
        assertEquals("Dune", ol.metadata.title)
        assertEquals("B00B7NPRY8", ol.metadata.asin)
        assertEquals("9780441172719", ol.metadata.isbn)
        assertEquals("https://covers.openlibrary.org/b/id/12345-M.jpg", ol.coverUrl)

        val gbJson = """
            {"items":[{"volumeInfo":{"title":"Dune","authors":["Frank Herbert"],
              "description":"Desert planet epic.","publisher":"Ace","publishedDate":"1965-08-01",
              "industryIdentifiers":[{"type":"ISBN_13","identifier":"9780441172719"}]}}]}
        """.trimIndent()
        val gb = PublicMetadataLookup.parseGoogleBooksJson(gbJson)!!
        assertEquals("Desert planet epic.", gb.metadata.description)
        assertEquals("9780441172719", gb.metadata.isbn)
    }

    @Test
    fun `LocalProgressStore merges newest kosync timestamps across devices`() {
        val file = File.createTempFile("bluecarrel-prog-", ".json")
        try {
            val store = LocalProgressStore(file)
            store.put("B00B7NPRY8", 0.35f, "X4 Pro", """{"src":"reader","set_at":1700001000,"pct":0.35}""", 1700001000L)
            store.put("9780143127741", 0.80f, "Phone", """{"src":"app","set_at":1700002000,"pct":0.80}""", 1700002000L)

            val remoteJson = LocalProgressStore.serializeJson(
                mapOf(
                    "B00B7NPRY8" to Progress("B00B7NPRY8", 0.50f, "OtherPhone", 1700005000L, """{"src":"app","set_at":1700005000,"pct":0.50}"""),
                )
            )
            val (merged, remoteNeedsUpdate) = store.mergeRemoteJson(remoteJson)
            assertTrue(remoteNeedsUpdate)
            assertEquals(0.50f, merged["B00B7NPRY8"]!!.percentage, 0.001f)
            assertEquals(0.80f, merged["9780143127741"]!!.percentage, 0.001f)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `GenericOpdsClient parses OPDS 2_0 JSON with navigation, search template, and LCP links`() {
        val opds2 = """
            {
              "metadata": {"title": "Readino"},
              "links": [
                {"rel": ["search"], "href": "/api/v2/opds2/search{?query}", "templated": true},
                {"rel": "next", "href": "/api/v2/opds2/page/2"}
              ],
              "navigation": [{"title": "Bestsellers", "href": "/api/v2/opds2/bestsellers"}],
              "groups": [
                {
                  "metadata": {"title": "Genres"},
                  "navigation": [{"title": "Sci-Fi", "href": "/api/v2/opds2/genres/scifi"}]
                }
              ],
              "publications": [
                {
                  "metadata": {"title": "Project Hail Mary", "author": "Andy Weir", "identifier": "urn:isbn:9780593135204"},
                  "links": [
                    {"rel": ["http://opds-spec.org/acquisition"], "type": "application/vnd.readium.lcp.license.v1.0+json", "href": "/dl/phm.lcpl"}
                  ],
                  "images": [{"href": "/covers/phm.jpg"}]
                }
              ]
            }
        """.trimIndent()
        val page = GenericOpdsClient.parseOpds2Json(opds2, "https://readino.com/api/v2/opds2", "src-1")
        assertEquals("Readino", page.title)
        assertEquals("https://readino.com/api/v2/opds2/page/2", page.nextUrl)
        assertEquals(2, page.navigation.size)
        assertEquals("Sci-Fi", page.navigation[1].title)
        assertEquals(1, page.books.size)
        assertTrue(page.books[0].isLcp)
        assertEquals("9780593135204", page.books[0].isbn)
        assertEquals(
            "https://readino.com/api/v2/opds2/search?query=hail%20mary",
            GenericOpdsClient.expandSearchTemplate(page.searchUrlTemplate!!, "hail mary")
        )

        val readinoPreset = BookSourceStore.PRESETS.first { it.id == "preset-readino-lcp" }
        assertEquals("https://readino.com/api/v2/opds2", readinoPreset.url)
        val migrated = BookSourceStore.parse(
            """{"version":1,"sources":[{"id":"preset-readino-lcp","name":"Readino","type":"OPDS","url":"https://readino.com/opds/","lcp_enabled":true}]}"""
        )
        assertEquals("https://readino.com/api/v2/opds2", migrated.single().url)
    }

    @Test
    fun `ReadiumLcp unlocks passphrase, rejects wrong passphrase, and decrypts deflated chapter`() {
        val passphrase = "secret-reader-passphrase"
        val licenseId = "lic-1234-5678"
        val userKey = MessageDigest.getInstance("SHA-256").digest(passphrase.toByteArray(Charsets.UTF_8))
        val contentKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val iv1 = ByteArray(16) { (it + 1).toByte() }
        val iv2 = ByteArray(16) { (it + 17).toByte() }
        val iv3 = ByteArray(16) { (it + 33).toByte() }

        val keyCheckB64 = Base64.getEncoder().encodeToString(
            ReadiumLcp.encryptAes256CbcXmlEnc(userKey, iv1, licenseId.toByteArray(Charsets.UTF_8))
        )
        val encContentKeyB64 = Base64.getEncoder().encodeToString(
            ReadiumLcp.encryptAes256CbcXmlEnc(userKey, iv2, contentKey)
        )
        val lcplJson = JSONObject()
            .put("id", licenseId)
            .put("provider", "https://edrlab.org/test")
            .put(
                "encryption",
                JSONObject()
                    .put("profile", "http://readium.org/lcp/basic-profile")
                    .put("content_key", JSONObject().put("encrypted_value", encContentKeyB64))
                    .put("user_key", JSONObject().put("key_check", keyCheckB64).put("text_hint", "Test hint"))
            )
            .toString()

        val parsed = ReadiumLcp.parseLicense(lcplJson)
        val unlocked = ReadiumLcp.unlock(parsed, passphrase, "test.epub")
        assertEquals(licenseId, unlocked.licenseId)
        assertArrayEquals(contentKey, unlocked.contentKeyBytes())

        // Wrong passphrase must fail cleanly
        assertThrows(IllegalStateException::class.java) {
            ReadiumLcp.unlock(parsed, "wrong-pass", "test.epub")
        }

        // Deflate + encrypt a chapter, then decryptResource back to exact plaintext
        val chapterHtml = "<html><body><h1>Chapter 1</h1><p>Readium LCP on X4 Pro!</p></body></html>"
        val rawDeflated = ByteArrayOutputStream().apply {
            DeflaterOutputStream(this, Deflater(Deflater.DEFAULT_COMPRESSION, true)).use {
                it.write(chapterHtml.toByteArray(Charsets.UTF_8))
            }
        }.toByteArray()
        val encryptedChapter = ReadiumLcp.encryptAes256CbcXmlEnc(contentKey, iv3, rawDeflated)
        val decrypted = ReadiumLcp.decryptResource(unlocked.contentKeyBytes(), encryptedChapter, deflateCompressed = true)
        assertEquals(chapterHtml, String(decrypted!!, Charsets.UTF_8))
    }

    @Test
    fun `KoboClient parses DRM-free, LCP, KDRM badges, and reading states`() {
        val payload = """
            [
              {
                "NewEntitlement": {
                  "BookEntitlement": {"Id": "ent-free"},
                  "BookMetadata": {
                    "Title": "DRM Free Book",
                    "Isbn": "9780143127741",
                    "ContributorRoles": [{"Name": "Author One"}],
                    "DownloadUrls": [{"DrmType": "None", "Url": "https://cdn.kobo.com/book1.epub"}]
                  },
                  "ReadingState": {"CurrentBookmark": {"ProgressPercent": 42}}
                }
              },
              {
                "NewEntitlement": {
                  "BookEntitlement": {"Id": "ent-kdrm"},
                  "BookMetadata": {
                    "Title": "Locked Commercial Book",
                    "ContributorRoles": [{"Name": "Author Two"}],
                    "DownloadUrls": [{"DrmType": "KDRM", "Url": "https://cdn.kobo.com/book2.kepub"}]
                  }
                }
              }
            ]
        """.trimIndent()

        val res = KoboClient.parseSyncPayload(payload, "kobo-1", "tok-2")
        assertEquals("tok-2", res.nextSyncToken)
        assertEquals(2, res.books.size)
        assertEquals("", res.books[0].drmLabel)
        assertEquals("https://cdn.kobo.com/book1.epub", res.books[0].downloadUrl)
        assertEquals(0.42f, res.readingStates["ent-free"]!!, 0.001f)
        assertTrue(res.books[1].drmLabel.startsWith("Kobo DRM"))
        assertNull(res.books[1].downloadUrl)
    }

    private fun createMinimalEpub(title: String, author: String, asin: String = ""): File {
        val f = File.createTempFile("bluecarrel-test-", ".epub")
        ZipOutputStream(FileOutputStream(f)).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".toByteArray()
            )
            zos.closeEntry()

            val asinXml = if (asin.isNotBlank()) """<dc:identifier opf:scheme="AMAZON">$asin</dc:identifier>""" else ""
            val creatorXml = if (author.isNotBlank()) "<dc:creator>$author</dc:creator>" else ""
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" xmlns:opf="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    $creatorXml
                    $asinXml
                  </metadata>
                  <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="ch1"/></spine>
                </package>""".toByteArray()
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            zos.write("<html><body><p>Hello</p></body></html>".toByteArray())
            zos.closeEntry()
        }
        return f
    }

    @Test
    fun `OpdsAuth parses eBooks_com and PKCE authentication documents, Link headers, and callbacks`() {
        val ebooksAuthJson = """
            {
              "id": "https://auth.ebooks.com/opds-auth.json",
              "title": "eBooks.com Authentication Required",
              "description": "Sign in to view your bookshelf.",
              "authentication": [
                {
                  "type": "http://opds-spec.org/auth/oauth/implicit",
                  "links": [
                    {"rel": "authenticate", "href": "https://auth.ebooks.com/connect/authorize?scope=bookshelf%20download", "type": "text/html"}
                  ]
                },
                {
                  "type": "http://opds-spec.org/auth/oauth/code",
                  "links": [
                    {"rel": "authenticate", "href": "https://auth.ebooks.com/oauth/authorize"},
                    {"rel": "token", "href": "https://auth.ebooks.com/oauth/token"},
                    {"rel": "refresh", "href": "https://auth.ebooks.com/oauth/token"}
                  ]
                }
              ]
            }
        """.trimIndent()
        val doc = OpdsAuth.parseDocument(ebooksAuthJson, "https://gateway.ebooks.com/library/v1/library")
        assertNotNull(doc)
        assertEquals(2, doc!!.flows.size)
        // Prefers PKCE when both PKCE and Implicit are advertised.
        assertEquals(OpdsAuth.FlowType.OAUTH_PKCE, doc.preferredFlow()!!.type)

        val implicitFlow = doc.flows.first { it.type == OpdsAuth.FlowType.OAUTH_IMPLICIT }
        val implicitUrl = OpdsAuth.buildAuthorizationUrl(
            flow = implicitFlow,
            clientId = OpdsAuth.SHARED_CLIENT_ID,
            redirectUri = OpdsAuth.SHARED_CALLBACK_URI,
            state = "st-123",
        )
        assertTrue(implicitUrl.contains("scope=bookshelf"))
        assertTrue(implicitUrl.contains("response_type=token"))
        assertTrue(implicitUrl.contains("redirect_uri=opds%3A%2F%2Fauthorize%2F"))

        val pkceFlow = doc.flows.first { it.type == OpdsAuth.FlowType.OAUTH_PKCE }
        val pkceUrl = OpdsAuth.buildAuthorizationUrl(
            flow = pkceFlow,
            clientId = OpdsAuth.SHARED_CLIENT_ID,
            redirectUri = OpdsAuth.SHARED_CALLBACK_URI,
            state = "st-456",
            codeChallenge = "chal-abc",
        )
        assertTrue(pkceUrl.contains("response_type=code"))
        assertTrue(pkceUrl.contains("code_challenge=chal-abc"))
        assertTrue(pkceUrl.contains("code_challenge_method=S256"))

        // Link header discovery
        val linkHdr = """<https://auth.ebooks.com/auth.json>; rel="http://opds-spec.org/auth/document"; type="application/opds-authentication+json""""
        assertEquals("https://auth.ebooks.com/auth.json", OpdsAuth.parseAuthDocLinkHeader(linkHdr, "https://gateway.ebooks.com/"))

        // Query + URL fragment callback parsing
        val fragParams = OpdsAuth.parseCallbackParams(
            "opds://authorize/#access_token=tok_xyz&token_type=bearer&state=st-123"
        )
        assertEquals("tok_xyz", fragParams["access_token"])
        assertEquals("st-123", fragParams["state"])
        val queryParams = OpdsAuth.parseCallbackParams(
            "opds://authorize/?code=abc999&state=st-456"
        )
        assertEquals("abc999", queryParams["code"])
        assertEquals("st-456", queryParams["state"])
    }

    @Test
    fun `OPDS 2_0 parses lcp_hashed_passphrase, buy links, auth hints, and Automatic Key Retrieval unlocks license`() {
        val passphrase = "ebooks-reading-key"
        val userKeyBytes = MessageDigest.getInstance("SHA-256").digest(passphrase.toByteArray(Charsets.UTF_8))
        val hashedB64 = Base64.getEncoder().encodeToString(userKeyBytes)

        val feedJson = """
            {
              "metadata": {"title": "eBooks.com Bookshelf"},
              "links": [
                {"rel": "http://opds-spec.org/auth/document", "href": "https://auth.ebooks.com/opds-auth.json", "type": "application/opds-authentication+json"}
              ],
              "publications": [
                {
                  "metadata": {"title": "Owned LCP Book", "author": "Author A"},
                  "links": [
                    {
                      "rel": "http://opds-spec.org/acquisition",
                      "type": "application/vnd.readium.lcp.license.v1.0+json",
                      "href": "https://download.ebooks.com/v1/dl/book.lcpl",
                      "properties": {
                        "lcp_hashed_passphrase": "$hashedB64",
                        "indirectAcquisition": [{"type": "application/epub+zip"}]
                      }
                    }
                  ]
                },
                {
                  "metadata": {"title": "Unowned Store Book", "author": "Author B"},
                  "links": [
                    {
                      "rel": "http://opds-spec.org/acquisition/buy",
                      "type": "text/html",
                      "href": "https://readino.com/checkout/123",
                      "properties": {
                        "price": {"currency": "USD", "value": 12.99},
                        "indirectAcquisition": [{"type": "application/vnd.readium.lcp.license.v1.0+json"}]
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val page = GenericOpdsClient.parseOpds2Json(feedJson, "https://gateway.ebooks.com/library/v1/library", "preset-ebooks-com")
        assertEquals("https://auth.ebooks.com/opds-auth.json", page.authDocumentUrl)
        assertEquals(2, page.books.size)
        val owned = page.books[0]
        assertTrue(owned.isLcp)
        assertEquals(hashedB64, owned.lcpHashedPassphrase)
        assertNull(owned.buyUrl)

        val unowned = page.books[1]
        assertNull(unowned.downloadUrl)
        assertEquals("https://readino.com/checkout/123", unowned.buyUrl)
        assertEquals("USD 12.99", unowned.priceLabel)

        // Verify Automatic Key Retrieval unlocks an LCP license using the base64 hashed passphrase
        val licenseId = "lic-auto-key-1"
        val contentKey = ByteArray(32) { (it * 5 + 1).toByte() }
        val iv1 = ByteArray(16) { (it + 3).toByte() }
        val iv2 = ByteArray(16) { (it + 21).toByte() }
        val licJson = """
            {
              "id": "$licenseId",
              "provider": "https://ebooks.com",
              "encryption": {
                "profile": "http://readium.org/lcp/basic-profile",
                "content_key": {"encrypted_value": "${Base64.getEncoder().encodeToString(ReadiumLcp.encryptAes256CbcXmlEnc(userKeyBytes, iv2, contentKey))}"},
                "user_key": {"text_hint": "Reading Key", "key_check": "${Base64.getEncoder().encodeToString(ReadiumLcp.encryptAes256CbcXmlEnc(userKeyBytes, iv1, licenseId.toByteArray()))}"}
              }
            }
        """.trimIndent()
        val parsedLic = ReadiumLcp.parseLicense(licJson)
        val unlocked = ReadiumLcp.unlockWithHashedPassphrase(parsedLic, owned.lcpHashedPassphrase, "owned.epub")
        assertArrayEquals(contentKey, unlocked.contentKeyBytes())

        // Verify eBooks.com preset & HttpGuard.sameSite
        val ebooksPreset = BookSourceStore.PRESETS.first { it.id == "preset-ebooks-com" }
        assertEquals("https://gateway.ebooks.com/library/v1/library", ebooksPreset.url)
        assertEquals(BookSourceAuth.OPDS_OAUTH, ebooksPreset.auth)
        assertTrue(HttpGuard.sameSite("https://download.ebooks.com/v1/dl/book.lcpl", "https://gateway.ebooks.com/library/v1/library"))
        assertFalse(HttpGuard.sameSite("https://evil-ebooks.com/dl/book.lcpl", "https://gateway.ebooks.com/library/v1/library"))
        assertFalse(HttpGuard.sameSite("http://download.ebooks.com/v1/dl/book.lcpl", "https://gateway.ebooks.com/library/v1/library"))
    }
}

