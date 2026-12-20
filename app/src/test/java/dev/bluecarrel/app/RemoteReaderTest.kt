package dev.bluecarrel.app

import dev.bluecarrel.app.data.Config
import dev.bluecarrel.app.data.HTTPS_REQUIRED
import dev.bluecarrel.app.data.HttpGuard
import dev.bluecarrel.app.data.REMOTE_URL_REQUIRED
import dev.bluecarrel.app.data.ReaderPageDelivery
import dev.bluecarrel.app.data.RemoteCachedJobState
import dev.bluecarrel.app.data.RemoteCaptureJob
import dev.bluecarrel.app.data.RemoteCaptureManifest
import dev.bluecarrel.app.data.RemoteCapturePageEntry
import dev.bluecarrel.app.data.RemoteInput
import dev.bluecarrel.app.data.RemotePageCache
import dev.bluecarrel.app.data.RemotePageSource
import dev.bluecarrel.app.data.RemoteReaderProtocol
import dev.bluecarrel.app.data.X4ReaderTapAction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun urlGuard_allowsHttpsAndTailscaleLanHttp_withoutWeakeningCalibreHttps() {
        // Calibre HTTPS guard remains strict.
        assertFalse(HttpGuard.isHttps("http://reader-bridge.example.ts.net:8780"))
        assertTrue(HttpGuard.isHttps("https://calibre.example.com"))

        // Remote Reader accepts https:// plus Tailscale and private LAN http://.
        assertTrue(HttpGuard.isRemoteReaderUrl("https://bridge.example.com"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://reader-bridge.example.ts.net:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://ereader.local:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://192.168.1.50:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://10.0.0.12:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://172.20.0.5:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://100.88.12.34:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://localhost:8780"))

        // Public plain-http URLs are rejected.
        assertFalse(HttpGuard.isRemoteReaderUrl("http://example.com:8780"))
        assertFalse(HttpGuard.isRemoteReaderUrl("http://8.8.8.8:8780"))
        assertFalse(HttpGuard.isRemoteReaderUrl("ftp://reader-bridge.example.ts.net"))

        // Config validation surfaces the right message for each field.
        assertNull(Config(remoteReaderUrl = "http://reader-bridge.example.ts.net:8780").urlProblem)
        assertEquals(REMOTE_URL_REQUIRED, Config(remoteReaderUrl = "http://public.example.com:8780").urlProblem)
        assertEquals(HTTPS_REQUIRED, Config(serverUrl = "http://reader-bridge.example.ts.net:8083").urlProblem)
    }

    @Test
    fun protocol_parsesHealthStatusManifestAndJobs() {
        val healthJson = """
            {
              "ok": true,
              "adbConnected": true,
              "mode": "interactive",
              "display": {"width": 480, "height": 800, "dpi": 220, "fontScale": 1.15},
              "activeCapture": null
            }
        """.trimIndent()
        val health = RemoteReaderProtocol.parseHealth(healthJson)
        assertTrue(health.ok)
        assertTrue(health.adbConnected)
        assertEquals("interactive", health.mode)
        assertEquals(480, health.display.width)
        assertEquals(800, health.display.height)
        assertEquals(220, health.display.dpi)
        assertEquals(1.15f, health.display.fontScale, 0.001f)
        assertNull(health.activeCapture)

        val statusJson = """
            {
              "adbConnected": true,
              "mode": "capturing",
              "display": {"width": 1072, "height": 1448, "dpi": 300, "fontScale": 1.3},
              "apps": [
                {"id": "kindle", "label": "Kindle", "package": "com.amazon.kindle", "installed": true},
                {"id": "kobo", "label": "Kobo", "package": "com.kobobooks.android", "installed": false}
              ],
              "activeCapture": {
                "jobId": "job-42",
                "title": "Dune",
                "status": "capturing",
                "complete": false,
                "width": 1072,
                "height": 1448,
                "pagesCaptured": 17
              },
              "jobs": [
                {
                  "jobId": "job-42",
                  "title": "Dune",
                  "status": "capturing",
                  "complete": false,
                  "width": 1072,
                  "height": 1448,
                  "pagesCaptured": 17
                }
              ]
            }
        """.trimIndent()
        val status = RemoteReaderProtocol.parseStatus(statusJson)
        assertTrue(status.adbConnected)
        assertEquals("capturing", status.mode)
        assertEquals(2, status.apps.size)
        assertEquals("com.amazon.kindle", status.apps[0].packageName)
        assertTrue(status.apps[0].installed)
        assertFalse(status.apps[1].installed)
        assertEquals("job-42", status.activeCapture?.jobId)
        assertEquals(17, status.activeCapture?.pagesCaptured)
        assertEquals(1, status.jobs.size)

        val manifestJson = """
            {
              "jobId": "job-42",
              "title": "Dune",
              "status": "complete",
              "complete": true,
              "width": 480,
              "height": 800,
              "pagesCaptured": 2,
              "pages": [
                {"index": 1, "sha256": "bbbb", "bytes": 4321},
                {"index": 0, "sha256": "aaaa", "bytes": 4123}
              ]
            }
        """.trimIndent()
        val manifest = RemoteReaderProtocol.parseManifest(manifestJson)
        assertEquals("job-42", manifest.jobId)
        assertTrue(manifest.complete)
        assertEquals(2, manifest.pages.size)
        // Sorted by page index ascending.
        assertEquals(0, manifest.pages[0].index)
        assertEquals(1, manifest.pages[1].index)
        assertEquals("aaaa", manifest.pages[0].sha256)

        val jobsArray = RemoteReaderProtocol.parseJobsList("""[{"jobId":"j1","title":"One","status":"complete","complete":true,"width":480,"height":800,"pagesCaptured":5}]""")
        assertEquals(1, jobsArray.size)
        assertEquals("j1", jobsArray[0].jobId)

        val dispEnvelope = RemoteReaderProtocol.parseDisplayEnvelope("""{"display":{"width":480,"height":800,"dpi":240,"fontScale":1.4}}""")
        assertEquals(240, dispEnvelope.dpi)
        assertEquals(1.40f, dispEnvelope.fontScale, 0.001f)
    }

    @Test
    fun protocol_streamUrlAndInputJsonSerialization() {
        val ws = RemoteReaderProtocol.buildStreamUrl(
            baseUrl = "http://reader-bridge.example.ts.net:8780/",
            token = "secret tok",
            format = "jpeg",
            quality = 75,
            fps = 4,
            preview1bit = true,
        )
        assertTrue(ws.startsWith("ws://reader-bridge.example.ts.net:8780/api/stream?"))
        assertTrue("preview1bit=1" in ws)
        assertTrue("token=secret%20tok" in ws)

        val wss = RemoteReaderProtocol.buildStreamUrl(
            baseUrl = "https://remote.example.com",
            token = "",
            preview1bit = false,
        )
        assertTrue(wss.startsWith("wss://remote.example.com/api/stream?"))
        assertTrue("preview1bit=0" in wss)
        assertFalse("token=" in wss)

        val tap = RemoteInput.Tap(120, 340).toJson()
        assertEquals("tap", tap.getString("type"))
        assertEquals(120, tap.getInt("x"))
        assertEquals(340, tap.getInt("y"))

        val swipe = RemoteInput.Swipe(400, 400, 80, 400, 250).toJson()
        assertEquals("swipe", swipe.getString("type"))
        assertEquals(400, swipe.getInt("x1"))
        assertEquals(80, swipe.getInt("x2"))
        assertEquals(250, swipe.getInt("durationMs"))

        val key = RemoteInput.Key(RemoteReaderProtocol.KEYCODE_BACK).toJson()
        assertEquals("key", key.getString("type"))
        assertEquals(4, key.getInt("keycode"))

        val text = RemoteInput.Text("hello").toJson()
        assertEquals("text", text.getString("type"))
        assertEquals("hello", text.getString("text"))

        val launch = RemoteInput.Launch("com.amazon.kindle").toJson()
        assertEquals("launch", launch.getString("type"))
        assertEquals("com.amazon.kindle", launch.getString("package"))
    }

    @Test
    fun protocol_coordinateMappingAndTextSizeClamping() {
        // Exact aspect match (240x400 view -> 480x800 device).
        assertEquals(0 to 0, RemoteReaderProtocol.mapViewToDevice(0f, 0f, 240f, 400f, 480, 800))
        assertEquals(479 to 799, RemoteReaderProtocol.mapViewToDevice(240f, 400f, 240f, 400f, 480, 800))
        assertEquals(240 to 400, RemoteReaderProtocol.mapViewToDevice(120f, 200f, 240f, 400f, 480, 800))

        // Letterboxed view: 400x400 displaying 480x800 (rendered image is 240x400 centered at x=80..320).
        assertEquals(0 to 0, RemoteReaderProtocol.mapViewToDevice(10f, 0f, 400f, 400f, 480, 800))
        assertEquals(479 to 799, RemoteReaderProtocol.mapViewToDevice(390f, 400f, 400f, 400f, 480, 800))
        assertEquals(240 to 400, RemoteReaderProtocol.mapViewToDevice(200f, 200f, 400f, 400f, 480, 800))

        // Clamping fontScale & DPI.
        assertEquals(0.70f, RemoteReaderProtocol.clampFontScale(0.25f), 0.0001f)
        assertEquals(2.00f, RemoteReaderProtocol.clampFontScale(3.50f), 0.0001f)
        assertEquals(1.00f, RemoteReaderProtocol.clampFontScale(Float.NaN), 0.0001f)
        assertEquals(1.16f, RemoteReaderProtocol.clampFontScale(1.156f), 0.0001f)

        assertEquals(120, RemoteReaderProtocol.clampDpi(60))
        assertEquals(480, RemoteReaderProtocol.clampDpi(999))
        assertEquals(260, RemoteReaderProtocol.clampDpi(260))
    }

    @Test
    fun pageCache_persistsManifestPagesThumbnailAndReaderQueue() = runBlocking {
        val dir = tmp.newFolder("remote_pages")
        val cache = RemotePageCache(dir)

        val job = RemoteCaptureJob(
            jobId = "book_001",
            title = "The Left Hand of Darkness",
            status = "capturing",
            complete = false,
            width = 480,
            height = 800,
            pagesCaptured = 0,
        )
        cache.registerStartedJob(job)

        // Simulate incremental server capture across 2 manifest polls.
        var pollCount = 0
        val fakeSource = object : RemotePageSource {
            override suspend fun getManifest(jobId: String): RemoteCaptureManifest {
                pollCount++
                return if (pollCount == 1) {
                    RemoteCaptureManifest(
                        jobId = jobId,
                        title = job.title,
                        status = "capturing",
                        complete = false,
                        width = 480,
                        height = 800,
                        pagesCaptured = 2,
                        pages = listOf(
                            RemoteCapturePageEntry(0, "h0", 4),
                            RemoteCapturePageEntry(1, "h1", 4),
                        ),
                    )
                } else {
                    RemoteCaptureManifest(
                        jobId = jobId,
                        title = job.title,
                        status = "complete",
                        complete = true,
                        width = 480,
                        height = 800,
                        pagesCaptured = 3,
                        pages = listOf(
                            RemoteCapturePageEntry(0, "h0", 4),
                            RemoteCapturePageEntry(1, "h1", 4),
                            RemoteCapturePageEntry(2, "h2", 4),
                        ),
                    )
                }
            }

            override suspend fun downloadPage(jobId: String, index: Int, format: String): ByteArray {
                return if (format == RemoteReaderProtocol.FORMAT_PNG) {
                    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, index.toByte())
                } else {
                    byteArrayOf(0x78, 0x9C.toByte(), index.toByte(), 0x42)
                }
            }
        }

        val pullJob = cache.startPull(this, job.jobId, fakeSource, pollIntervalMs = 20L)
        pullJob.join()

        assertEquals(listOf(0, 1, 2), cache.cachedPageIndices(job.jobId))
        assertNotNull(cache.thumbnailFile(job.jobId))
        assertArrayEquals(byteArrayOf(0x78, 0x9C.toByte(), 2, 0x42), cache.pageFile(job.jobId, 2).readBytes())

        val afterPull = cache.jobs.value.first { it.jobId == job.jobId }
        assertTrue(afterPull.complete)
        assertEquals(3, afterPull.phoneCachedPages)
        assertEquals(0, afterPull.readerSentPages)
        assertTrue(afterPull.hasThumbnail)

        // Firmware-pending delivery leaves readerSentPages at 0 and sets a clear status note.
        val pendingDelivery = object : ReaderPageDelivery {
            override fun isReaderReady() = true
            override fun supportsPagePack() = false
            override suspend fun sendPage(job: RemoteCachedJobState, pageIndex: Int, pageFile: File) =
                ReaderPageDelivery.DeliveryResult.FirmwarePending("pending")
        }
        assertEquals(0, cache.flushReaderQueue(pendingDelivery))
        assertEquals(listOf(0, 1, 2), cache.pendingReaderPageIndices(job.jobId))

        // Capable delivery marks pages as sent persistently.
        val sentPages = mutableListOf<Int>()
        val capableDelivery = object : ReaderPageDelivery {
            override fun isReaderReady() = true
            override fun supportsPagePack() = true
            override suspend fun sendPage(job: RemoteCachedJobState, pageIndex: Int, pageFile: File): ReaderPageDelivery.DeliveryResult {
                sentPages.add(pageIndex)
                return ReaderPageDelivery.DeliveryResult.Sent(pageIndex)
            }
        }
        assertEquals(3, cache.flushReaderQueue(capableDelivery))
        assertEquals(listOf(0, 1, 2), sentPages)
        assertTrue(cache.pendingReaderPageIndices(job.jobId).isEmpty())

        // Reload in a brand new cache instance to verify disk persistence.
        val reloaded = RemotePageCache(dir)
        val items = reloaded.reloadFromDisk()
        assertEquals(1, items.size)
        assertEquals("The Left Hand of Darkness", items[0].title)
        assertEquals(3, items[0].phoneCachedPages)
        assertEquals(3, items[0].readerSentPages)
        assertTrue(items[0].complete)
        assertTrue(items[0].hasThumbnail)

        // Delete removes directory and memory entry.
        reloaded.deleteLocalJob(job.jobId)
        assertTrue(reloaded.jobs.value.isEmpty())
        assertFalse(reloaded.jobDir(job.jobId).exists())
    }

    @Test
    fun carrelCast_bookSourceSerializationAndStartCapturePayload() {
        val src = dev.bluecarrel.app.data.BookSourceConfig(
            id = "carrelcast-home",
            name = "Home CarrelCast",
            type = dev.bluecarrel.app.data.BookSourceType.CARRELCAST,
            url = "http://reader-bridge.example.ts.net:8780",
            auth = dev.bluecarrel.app.data.BookSourceAuth.BEARER,
            secret = "my-secret-token",
        )
        val json = dev.bluecarrel.app.data.BookSourceStore.serialize(listOf(src))
        val parsed = dev.bluecarrel.app.data.BookSourceStore.parse(json)
        assertEquals(1, parsed.size)
        assertEquals(dev.bluecarrel.app.data.BookSourceType.CARRELCAST, parsed[0].type)
        assertEquals("Home CarrelCast", parsed[0].name)
        assertEquals("http://reader-bridge.example.ts.net:8780", parsed[0].url)
        assertEquals(dev.bluecarrel.app.data.BookSourceAuth.BEARER, parsed[0].auth)
        assertEquals("my-secret-token", parsed[0].secret)

        // Start capture payload includes valid recipientPubKey, author, and renderMode.
        val kp = dev.bluecarrel.app.data.BceEncryptor.generateKeyPair()
        val pubHex = dev.bluecarrel.app.data.BceEncryptor.encodeUncompressedPublicKeyHex(
            kp.public as java.security.interfaces.ECPublicKey
        )
        val payload = RemoteReaderProtocol.buildStartCapturePayload(
            title = "Hyperion",
            author = "Dan Simmons",
            paceMs = 1100,
            maxPages = 350,
            turnMethod = RemoteReaderProtocol.TURN_TAP_RIGHT,
            recipientPubKey = pubHex,
            renderMode = RemoteReaderProtocol.RENDER_MODE_TEXT,
        )
        assertEquals("Hyperion", payload.getString("title"))
        assertEquals("Dan Simmons", payload.getString("author"))
        assertEquals(pubHex, payload.getString("recipientPubKey"))
        assertEquals("text", payload.getString("renderMode"))

        // Invalid recipient key is omitted cleanly.
        val noKeyPayload = RemoteReaderProtocol.buildStartCapturePayload(
            title = "NoKey",
            recipientPubKey = "badhex",
            renderMode = "invalid_mode",
        )
        assertFalse(noKeyPayload.has("recipientPubKey"))
        assertFalse(noKeyPayload.has("renderMode"))
    }

    @Test
    fun pageCache_pullsAndAutoDeliversBceBookToCapableReader() = runBlocking {
        val dir = tmp.newFolder("remote_bce")
        val cache = RemotePageCache(dir)
        val kp = dev.bluecarrel.app.data.BceEncryptor.generateKeyPair()
        val pubHex = dev.bluecarrel.app.data.BceEncryptor.encodeUncompressedPublicKeyHex(
            kp.public as java.security.interfaces.ECPublicKey
        )
        val fakePage = ByteArray(48_000) { 0xFF.toByte() }
        val bceBytes = dev.bluecarrel.app.data.BceEncryptor.encryptPageBook(
            recipientPubKeyHex = pubHex,
            pages = listOf(fakePage),
            title = "Encrypted Book",
        )

        val job = RemoteCaptureJob(
            jobId = "bce_job_1",
            title = "Encrypted Book",
            status = "complete",
            complete = true,
            width = 480,
            height = 800,
            pagesCaptured = 1,
        )
        cache.registerStartedJob(job)

        val source = object : RemotePageSource {
            override suspend fun getManifest(jobId: String) = RemoteCaptureManifest(
                jobId = jobId,
                title = job.title,
                status = "complete",
                complete = true,
                width = 480,
                height = 800,
                pagesCaptured = 1,
                pages = emptyList(),
            )

            override suspend fun downloadPage(jobId: String, index: Int, format: String) = ByteArray(0)
            override suspend fun downloadBceBook(jobId: String): ByteArray = bceBytes
        }

        cache.startPull(this, job.jobId, source, pollIntervalMs = 20L).join()

        val stateAfterPull = cache.jobs.value.first { it.jobId == job.jobId }
        assertTrue(stateAfterPull.hasBceBook)
        assertFalse(stateAfterPull.bceSentToReader)
        assertArrayEquals(bceBytes, cache.bceFile(job.jobId).readBytes())

        var uploadedName: String? = null
        var uploadedLen = 0L
        val bceDelivery = object : ReaderPageDelivery {
            override fun isReaderReady() = true
            override fun supportsPagePack() = false
            override fun supportsBceBook() = true
            override suspend fun sendPage(job: RemoteCachedJobState, pageIndex: Int, pageFile: File) =
                ReaderPageDelivery.DeliveryResult.FirmwarePending("unused")

            override suspend fun sendBceBook(
                job: RemoteCachedJobState,
                bceFile: File,
                remoteFilename: String,
            ): ReaderPageDelivery.DeliveryResult {
                uploadedName = remoteFilename
                uploadedLen = bceFile.length()
                return ReaderPageDelivery.DeliveryResult.Sent(0)
            }
        }

        assertEquals(1, cache.flushReaderQueue(bceDelivery))
        assertEquals("Encrypted_Book.bce", uploadedName)
        assertEquals(bceBytes.size.toLong(), uploadedLen)

        // Reload from disk and verify bceSentToReader persisted.
        val reloaded = RemotePageCache(dir)
        val loaded = reloaded.reloadFromDisk()
        assertEquals(1, loaded.size)
        assertTrue(loaded[0].hasBceBook)
        assertTrue(loaded[0].bceSentToReader)
    }

    @Test
    fun navigationAndMoreMenu_twoTabsOnly_andDynamicConfiguredSources() {
        // Main TabRow is strictly Library and Store (no CarrelCast tab).
        assertEquals(listOf(AppTab.LIBRARY, AppTab.STORE), AppTab.entries)

        // Default state: no sources configured -> More menu has zero dynamic source entries,
        // and Store has zero external sources.
        val defaultState = UiState()
        assertTrue(defaultState.moreMenuSources.isEmpty())
        assertTrue(defaultState.storeSources.isEmpty())
        assertNull(defaultState.activeStoreCarrelCastSource)

        // Adding OPDS + Kobo + CarrelCast populates BOTH Store sources and More menu entries.
        val opdsSrc = dev.bluecarrel.app.data.BookSourceConfig(
            id = "opds1",
            name = "Standard Ebooks",
            type = dev.bluecarrel.app.data.BookSourceType.OPDS,
            url = "https://standardebooks.org/feeds/opds",
        )
        val ccSrc = dev.bluecarrel.app.data.BookSourceConfig(
            id = "cc1",
            name = "Home CarrelCast",
            type = dev.bluecarrel.app.data.BookSourceType.CARRELCAST,
            url = "http://reader-bridge.example.ts.net:8780",
        )
        val multiSourceState = UiState(
            bookSources = listOf(opdsSrc, ccSrc),
            activeStoreSourceId = "cc1",
        )
        assertEquals(listOf("opds1", "cc1"), multiSourceState.storeSources.map { it.id })
        assertEquals(listOf("Standard Ebooks", "Home CarrelCast"), multiSourceState.moreMenuSources.map { it.label })
        assertEquals(dev.bluecarrel.app.data.BookSourceType.CARRELCAST, multiSourceState.moreMenuSources[1].type)
        assertEquals("cc1", multiSourceState.activeStoreCarrelCastSource?.id)
        assertTrue(multiSourceState.effectiveRemoteReaderConfigured)

        // Legacy Settings CarrelCast URL (without a BookSource entry) still surfaces in Store & More.
        val withLegacyUrl = UiState(
            config = Config(remoteReaderUrl = "http://reader-bridge.example.ts.net:8780"),
            activeStoreSourceId = UiState.LEGACY_CARRELCAST_SOURCE_ID,
        )
        assertEquals(1, withLegacyUrl.moreMenuSources.size)
        assertEquals("CarrelCast", withLegacyUrl.moreMenuSources[0].label)
        assertTrue(withLegacyUrl.moreMenuSources[0].isLegacyCarrelCast)
        assertEquals(UiState.LEGACY_CARRELCAST_SOURCE_ID, withLegacyUrl.activeStoreCarrelCastSource?.id)
        assertTrue(withLegacyUrl.effectiveRemoteReaderConfigured)
    }

    @Test
    fun catalogApi_parsesCatalogResponseAndBuildsPreparePayload() {
        val catalogJson = """
            {
              "lastSyncedAt": "2026-12-12T23:00:00Z",
              "currentSite": "Project Gutenberg",
              "books": [
                {
                  "id": "pg-1342",
                  "site": "gutenberg",
                  "title": "Pride and Prejudice",
                  "author": "Jane Austen",
                  "coverUrl": "/api/catalog/pg-1342/cover.jpg",
                  "openUrl": "https://www.gutenberg.org/ebooks/1342",
                  "status": "available",
                  "jobId": null,
                  "pagesCaptured": 0,
                  "complete": false,
                  "encrypted": false
                },
                {
                  "id": "lib-99",
                  "site": "libby",
                  "title": "Dune",
                  "author": "Frank Herbert",
                  "coverUrl": "https://covers.example.com/dune.jpg",
                  "openUrl": "https://libbyapp.com/open/99",
                  "status": "capturing",
                  "jobId": "job-99",
                  "pagesCaptured": 42,
                  "complete": false,
                  "encrypted": true
                }
              ]
            }
        """.trimIndent()
        val parsed = RemoteReaderProtocol.parseCatalog(catalogJson)
        assertEquals("2026-12-12T23:00:00Z", parsed.lastSyncedAt)
        assertEquals("Project Gutenberg", parsed.currentSite)
        assertEquals(2, parsed.books.size)

        val first = parsed.books[0]
        assertEquals("pg-1342", first.id)
        assertEquals("gutenberg", first.site)
        assertEquals("Pride and Prejudice", first.title)
        assertEquals("Jane Austen", first.author)
        assertEquals("/api/catalog/pg-1342/cover.jpg", first.coverUrl)
        assertEquals("available", first.status)
        assertNull(first.jobId)
        assertFalse(first.complete)
        assertFalse(first.encrypted)

        val second = parsed.books[1]
        assertEquals("job-99", second.jobId)
        assertEquals(42, second.pagesCaptured)
        assertTrue(second.encrypted)

        // Bare JSON array fallback also parses cleanly.
        val arrayCatalog = RemoteReaderProtocol.parseCatalog(
            """[{"id":"b1","site":"archive","title":"Moby Dick","status":"complete"}]"""
        )
        assertEquals(1, arrayCatalog.books.size)
        assertTrue(arrayCatalog.books[0].complete)

        // Prepare book payload includes paired reader pubkey, dimensions, renderMode, paceMs, maxPages=0.
        val kp = dev.bluecarrel.app.data.BceEncryptor.generateKeyPair()
        val pubHex = dev.bluecarrel.app.data.BceEncryptor.encodeUncompressedPublicKeyHex(
            kp.public as java.security.interfaces.ECPublicKey
        )
        val preparePayload = RemoteReaderProtocol.buildPrepareBookPayload(
            recipientPubKey = pubHex,
            paceMs = 1500,
            maxPages = 0,
            renderMode = RemoteReaderProtocol.RENDER_MODE_TEXT,
            width = 480,
            height = 800,
        )
        assertEquals(pubHex, preparePayload.getString("recipientPubKey"))
        assertEquals(1500, preparePayload.getInt("paceMs"))
        assertEquals(0, preparePayload.getInt("maxPages"))
        assertEquals("text", preparePayload.getString("renderMode"))
        assertEquals(480, preparePayload.getInt("width"))
        assertEquals(800, preparePayload.getInt("height"))

        // Invalid recipient key is omitted from prepare payload.
        val noKeyPrepare = RemoteReaderProtocol.buildPrepareBookPayload(
            recipientPubKey = "not-a-key",
            width = 1072,
            height = 1448,
        )
        assertFalse(noKeyPrepare.has("recipientPubKey"))
        assertEquals(1072, noKeyPrepare.getInt("width"))
        assertEquals(1448, noKeyPrepare.getInt("height"))
    }

    @Test
    fun protocol_parsesChromiumHealthStatusSitesFallbackAndNavInputs() {
        // Health with browserReady=true and no adbConnected is treated as ready seamlessly.
        val chromiumHealthJson = """
            {
              "ok": true,
              "browserReady": true,
              "backend": "chromium",
              "mode": "interactive",
              "display": {"width": 480, "height": 800, "dpi": 220, "fontScale": 1.0}
            }
        """.trimIndent()
        val chromiumHealth = RemoteReaderProtocol.parseHealth(chromiumHealthJson)
        assertTrue(chromiumHealth.ok)
        assertTrue(chromiumHealth.browserReady)
        assertTrue(chromiumHealth.adbConnected)
        assertTrue(chromiumHealth.isReady)
        assertEquals("chromium", chromiumHealth.backend)

        // Status with Chromium backend, sites list, currentUrl, and pageTitle.
        val chromiumStatusJson = """
            {
              "browserReady": true,
              "adbConnected": false,
              "backend": "chromium",
              "currentUrl": "https://www.gutenberg.org/cache/epub/1342/pg1342-images.html",
              "pageTitle": "Pride and Prejudice",
              "mode": "interactive",
              "display": {"width": 480, "height": 800, "dpi": 220, "fontScale": 1.1},
              "sites": [
                {"id": "cloud_reader", "label": "Cloud Reader", "url": "https://read.example.com", "turnMethod": "arrow_right"},
                {"id": "libby", "label": "Libby", "url": "https://libbyapp.com", "turnMethod": "tap_right"},
                {"id": "gutenberg", "label": "Project Gutenberg", "url": "https://www.gutenberg.org", "turnMethod": "arrow_right"},
                {"id": "archive", "label": "Internet Archive", "url": "https://archive.org", "turnMethod": "arrow_right"}
              ],
              "jobs": []
            }
        """.trimIndent()
        val chromiumStatus = RemoteReaderProtocol.parseStatus(chromiumStatusJson)
        assertTrue(chromiumStatus.browserReady)
        assertTrue(chromiumStatus.isReady)
        assertEquals("chromium", chromiumStatus.backend)
        assertEquals("https://www.gutenberg.org/cache/epub/1342/pg1342-images.html", chromiumStatus.currentUrl)
        assertEquals("Pride and Prejudice", chromiumStatus.pageTitle)
        assertEquals(4, chromiumStatus.sites.size)
        assertEquals("cloud_reader", chromiumStatus.sites[0].id)
        assertEquals("Cloud Reader", chromiumStatus.sites[0].label)
        assertEquals("https://read.example.com", chromiumStatus.sites[0].url)
        assertEquals("arrow_right", chromiumStatus.sites[0].turnMethod)
        assertEquals("cloud_reader", chromiumStatus.sites[0].launchTarget)
        assertEquals("tap_right", chromiumStatus.sites[1].turnMethod)

        // Active site matching & defaultTurnMethod.
        val matched = RemoteReaderProtocol.matchActiveSite(chromiumStatus.sites, chromiumStatus.currentUrl)
        assertEquals("gutenberg", matched?.id)
        assertEquals(
            RemoteReaderProtocol.TURN_ARROW_RIGHT,
            RemoteReaderProtocol.defaultTurnMethod(chromiumStatus.backend, matched),
        )
        assertEquals(
            RemoteReaderProtocol.TURN_TAP_RIGHT,
            RemoteReaderProtocol.defaultTurnMethod(chromiumStatus.backend, chromiumStatus.sites[1]),
        )
        assertEquals(
            RemoteReaderProtocol.TURN_ARROW_RIGHT,
            RemoteReaderProtocol.defaultTurnMethod("chromium", null),
        )
        assertEquals(
            RemoteReaderProtocol.TURN_TAP_RIGHT,
            RemoteReaderProtocol.defaultTurnMethod(null, null),
        )

        // Fallback to `apps` when `sites` is absent.
        val legacyStatusJson = """
            {
              "adbConnected": true,
              "mode": "idle",
              "display": {"width": 480, "height": 800, "dpi": 220, "fontScale": 1.0},
              "apps": [
                {"id": "reader_a", "label": "Reader A", "package": "org.example.readera", "installed": true}
              ],
              "jobs": []
            }
        """.trimIndent()
        val legacyStatus = RemoteReaderProtocol.parseStatus(legacyStatusJson)
        assertTrue(legacyStatus.isReady)
        assertFalse(legacyStatus.browserReady)
        assertNull(legacyStatus.backend)
        assertEquals(1, legacyStatus.sites.size)
        assertEquals("reader_a", legacyStatus.sites[0].id)
        assertEquals("Reader A", legacyStatus.sites[0].label)
        assertEquals("org.example.readera", legacyStatus.sites[0].launchTarget)
        assertEquals(RemoteReaderProtocol.TURN_TAP_RIGHT, legacyStatus.sites[0].turnMethod)

        // Browser navigation input serialization + Enter/Backspace keycodes.
        val nav = RemoteInput.Navigate("https://www.gutenberg.org").toJson()
        assertEquals("navigate", nav.getString("type"))
        assertEquals("https://www.gutenberg.org", nav.getString("url"))

        val reload = RemoteInput.Reload.toJson()
        assertEquals("reload", reload.getString("type"))

        val back = RemoteInput.Back.toJson()
        assertEquals("back", back.getString("type"))

        val forward = RemoteInput.Forward.toJson()
        assertEquals("forward", forward.getString("type"))

        val enter = RemoteInput.Key(RemoteReaderProtocol.KEY_ENTER).toJson()
        assertEquals("key", enter.getString("type"))
        assertEquals(66, enter.getInt("keycode"))

        val backspace = RemoteInput.Key(RemoteReaderProtocol.KEY_BACKSPACE).toJson()
        assertEquals("key", backspace.getString("type"))
        assertEquals(67, backspace.getInt("keycode"))

        // Start capture payload supports arrow_right turnMethod.
        val capturePayload = RemoteReaderProtocol.buildStartCapturePayload(
            title = "Pride and Prejudice",
            turnMethod = RemoteReaderProtocol.TURN_ARROW_RIGHT,
        )
        assertEquals("arrow_right", capturePayload.getString("turnMethod"))

        // URL normalization helper.
        assertEquals("https://www.gutenberg.org/", RemoteReaderProtocol.normalizeUserUrl("www.gutenberg.org"))
        assertEquals("http://localhost:8080/book", RemoteReaderProtocol.normalizeUserUrl("http://localhost:8080/book"))
        assertNull(RemoteReaderProtocol.normalizeUserUrl("   "))
        assertNull(RemoteReaderProtocol.normalizeUserUrl("javascript:alert(1)"))

        // UI state helpers reflect Chromium backend and active site turn method.
        val uiRemote = RemoteReaderUiState(
            browserReady = true,
            backend = "chromium",
            currentUrl = "https://libbyapp.com/shelf",
            sites = chromiumStatus.sites,
        )
        assertTrue(uiRemote.isBackendReady)
        assertTrue(uiRemote.isChromiumBackend)
        assertEquals("libby", uiRemote.activeSite?.id)
        assertEquals(RemoteReaderProtocol.TURN_TAP_RIGHT, uiRemote.defaultTurnMethod)
    }

    @Test
    fun protocol_parsesInputFocusEventsAndIgnoresOtherMessages() {
        val emailJson = """
            {
              "type": "input_focus",
              "focused": true,
              "inputType": "email",
              "placeholder": "Email or mobile phone number"
            }
        """.trimIndent()
        val emailFocus = RemoteReaderProtocol.parseInputFocus(emailJson)
        assertNotNull(emailFocus)
        assertTrue(emailFocus!!.focused)
        assertEquals("email", emailFocus.inputType)
        assertEquals("Email or mobile phone number", emailFocus.placeholder)

        val passwordJson = """
            {
              "type": "input_focus",
              "focused": true,
              "inputType": "PASSWORD",
              "placeholder": "Amazon password"
            }
        """.trimIndent()
        val passwordFocus = RemoteReaderProtocol.parseInputFocus(passwordJson)
        assertNotNull(passwordFocus)
        assertTrue(passwordFocus!!.focused)
        assertEquals("password", passwordFocus.inputType)
        assertEquals("Amazon password", passwordFocus.placeholder)

        val blurredJson = """{"type":"input_focus","focused":false,"inputType":"","placeholder":""}"""
        val blurredFocus = RemoteReaderProtocol.parseInputFocus(blurredJson)
        assertNotNull(blurredFocus)
        assertFalse(blurredFocus!!.focused)
        assertEquals("text", blurredFocus.inputType)
        assertEquals("", blurredFocus.placeholder)

        // Non-input_focus JSON messages and malformed strings return null.
        assertNull(RemoteReaderProtocol.parseInputFocus("""{"type":"status","mode":"interactive"}"""))
        assertNull(RemoteReaderProtocol.parseInputFocus("""{"ok":true}"""))
        assertNull(RemoteReaderProtocol.parseInputFocus("not-json"))
        assertNull(RemoteReaderProtocol.parseInputFocus(""))

        // HTTP POST /api/input fallback parses optional nested inputFocus object.
        val httpResp = """
            {
              "ok": true,
              "inputFocus": {
                "focused": true,
                "inputType": "tel",
                "placeholder": "Mobile number"
              }
            }
        """.trimIndent()
        val httpFocus = RemoteReaderProtocol.parseInputFocusFromResponse(httpResp)
        assertNotNull(httpFocus)
        assertTrue(httpFocus!!.focused)
        assertEquals("tel", httpFocus.inputType)
        assertEquals("Mobile number", httpFocus.placeholder)

        assertNull(RemoteReaderProtocol.parseInputFocusFromResponse("""{"ok":true}"""))
    }

    @Test
    fun mapX4ReaderTapZone_matchesX4Pro4x4Grid() {
        val w = 480f
        val h = 800f
        val colCenters = listOf(60f, 180f, 300f, 420f)
        val rowCenters = listOf(100f, 300f, 500f, 700f)

        val expectedNormal = listOf(
            listOf(X4ReaderTapAction.PREV_PAGE, X4ReaderTapAction.TOP_MENU, X4ReaderTapAction.TOP_MENU, X4ReaderTapAction.NEXT_PAGE),
            listOf(X4ReaderTapAction.PREV_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE),
            listOf(X4ReaderTapAction.PREV_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE),
            listOf(X4ReaderTapAction.PREV_PAGE, X4ReaderTapAction.READER_MENU, X4ReaderTapAction.READER_MENU, X4ReaderTapAction.NEXT_PAGE),
        )
        for (r in 0..3) {
            for (c in 0..3) {
                assertEquals(
                    "normal grid cell (row=$r, col=$c)",
                    expectedNormal[r][c],
                    RemoteReaderProtocol.mapX4ReaderTapZone(colCenters[c], rowCenters[r], w, h, invertedTap = false),
                )
            }
        }

        // Inverted mode swaps outer columns while keeping centre block as NEXT_PAGE and top/bottom centre menus unchanged.
        val expectedInverted = listOf(
            listOf(X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.TOP_MENU, X4ReaderTapAction.TOP_MENU, X4ReaderTapAction.PREV_PAGE),
            listOf(X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.PREV_PAGE),
            listOf(X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.PREV_PAGE),
            listOf(X4ReaderTapAction.NEXT_PAGE, X4ReaderTapAction.READER_MENU, X4ReaderTapAction.READER_MENU, X4ReaderTapAction.PREV_PAGE),
        )
        for (r in 0..3) {
            for (c in 0..3) {
                assertEquals(
                    "inverted grid cell (row=$r, col=$c)",
                    expectedInverted[r][c],
                    RemoteReaderProtocol.mapX4ReaderTapZone(colCenters[c], rowCenters[r], w, h, invertedTap = true),
                )
            }
        }

        // Degenerate zero-size viewport falls back safely without throwing.
        assertEquals(X4ReaderTapAction.NEXT_PAGE, RemoteReaderProtocol.mapX4ReaderTapZone(10f, 10f, 0f, 0f))
    }

    @Test
    fun startPull_encryptedJob_skipsPlaintextPagesDownloadsBceAndDeliversToReader() = runBlocking {
        val cache = RemotePageCache(tmp.newFolder("encrypted_pull_cache"))
        val fakeBce = ByteArray(160).apply {
            this[0] = 'B'.code.toByte()
            this[1] = 'C'.code.toByte()
            this[2] = 'E'.code.toByte()
            this[3] = '1'.code.toByte()
        }
        var plaintextCalls = 0
        var bceCalls = 0
        val source = object : RemotePageSource {
            override suspend fun getManifest(jobId: String): RemoteCaptureManifest {
                // Exact manifest JSON shape emitted by CarrelCast for BCE1-encrypted jobs.
                return RemoteReaderProtocol.parseManifest(
                    """
                    {
                      "jobId": "$jobId",
                      "title": "Encrypted Test Book",
                      "status": "completed",
                      "complete": true,
                      "encrypted": true,
                      "bceReady": true,
                      "width": 480,
                      "height": 800,
                      "pagesCaptured": 2,
                      "pages": [
                        {"index": 0, "bytes": 5166},
                        {"index": 1, "bytes": 4975}
                      ]
                    }
                    """.trimIndent()
                )
            }

            override suspend fun downloadPage(jobId: String, index: Int, format: String): ByteArray {
                plaintextCalls++
                throw java.io.IOException("Page $index download failed (HTTP 409): encrypted job")
            }

            override suspend fun downloadBceBook(jobId: String): ByteArray {
                bceCalls++
                return fakeBce
            }
        }

        var deliveredName: String? = null
        val delivery = object : ReaderPageDelivery {
            override fun isReaderReady(): Boolean = true
            override fun supportsPagePack(): Boolean = false
            override fun supportsBceBook(): Boolean = true
            override suspend fun sendPage(job: RemoteCachedJobState, pageIndex: Int, pageFile: File) =
                ReaderPageDelivery.DeliveryResult.FirmwarePending("pagepack unsupported")
            override suspend fun sendBceBook(job: RemoteCachedJobState, bceFile: File, remoteFilename: String): ReaderPageDelivery.DeliveryResult {
                deliveredName = remoteFilename
                assertTrue(bceFile.isFile && bceFile.length() == fakeBce.size.toLong())
                return ReaderPageDelivery.DeliveryResult.Sent(0)
            }
        }

        // Start pull directly from a catalog jobId without registerStartedJob() first.
        val job = cache.startPull(
            scope = this,
            jobId = "20261213-005519-07debd",
            source = source,
            pollIntervalMs = 20L,
            onPagesPulled = { cache.flushReaderQueue(delivery) },
        )
        job.join()

        assertEquals("Encrypted jobs must never hit plaintext /pages endpoints", 0, plaintextCalls)
        assertEquals(1, bceCalls)
        assertNotNull("Encrypted .bce should auto-deliver to connected bce_v1 reader", deliveredName)
        val finalJob = cache.jobs.value.firstOrNull { it.jobId == "20261213-005519-07debd" }
        assertNotNull(finalJob)
        assertTrue(finalJob!!.hasBceBook)
        assertTrue(finalJob.bceSentToReader)
        assertTrue(finalJob.encrypted)
        assertEquals(2, finalJob.phoneCachedPages)
        assertNull(finalJob.error)
    }
}
