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
        assertFalse(HttpGuard.isHttps("http://unraid.falcon-neon.ts.net:8780"))
        assertTrue(HttpGuard.isHttps("https://calibre.example.com"))

        // Remote Reader accepts https:// plus Tailscale and private LAN http://.
        assertTrue(HttpGuard.isRemoteReaderUrl("https://bridge.example.com"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://unraid.falcon-neon.ts.net:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://ereader.local:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://192.168.1.50:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://10.0.0.12:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://172.20.0.5:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://100.88.12.34:8780"))
        assertTrue(HttpGuard.isRemoteReaderUrl("http://localhost:8780"))

        // Public plain-http URLs are rejected.
        assertFalse(HttpGuard.isRemoteReaderUrl("http://example.com:8780"))
        assertFalse(HttpGuard.isRemoteReaderUrl("http://8.8.8.8:8780"))
        assertFalse(HttpGuard.isRemoteReaderUrl("ftp://unraid.falcon-neon.ts.net"))

        // Config validation surfaces the right message for each field.
        assertNull(Config(remoteReaderUrl = "http://unraid.falcon-neon.ts.net:8780").urlProblem)
        assertEquals(REMOTE_URL_REQUIRED, Config(remoteReaderUrl = "http://public.example.com:8780").urlProblem)
        assertEquals(HTTPS_REQUIRED, Config(serverUrl = "http://unraid.falcon-neon.ts.net:8083").urlProblem)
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
            baseUrl = "http://unraid.falcon-neon.ts.net:8780/",
            token = "secret tok",
            format = "jpeg",
            quality = 75,
            fps = 4,
            preview1bit = true,
        )
        assertTrue(ws.startsWith("ws://unraid.falcon-neon.ts.net:8780/api/stream?"))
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
            url = "http://unraid.falcon-neon.ts.net:8780",
            auth = dev.bluecarrel.app.data.BookSourceAuth.BEARER,
            secret = "my-secret-token",
        )
        val json = dev.bluecarrel.app.data.BookSourceStore.serialize(listOf(src))
        val parsed = dev.bluecarrel.app.data.BookSourceStore.parse(json)
        assertEquals(1, parsed.size)
        assertEquals(dev.bluecarrel.app.data.BookSourceType.CARRELCAST, parsed[0].type)
        assertEquals("Home CarrelCast", parsed[0].name)
        assertEquals("http://unraid.falcon-neon.ts.net:8780", parsed[0].url)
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
    fun phoneCastFrameProcessor_aspectFitCropAndSharpWhiteClip1Bit() {
        // 1080x2400 phone display with 110px status bar and 188px nav bar -> 1080x2102 cropped -> 411x800 centered in 480x800.
        val layout = dev.bluecarrel.app.cast.PhoneCastFrameProcessor.computeAspectFit(
            srcWidth = 1080,
            srcHeight = 2400,
            topInsetPx = 110,
            bottomInsetPx = 188,
            targetWidth = 480,
            targetHeight = 800,
        )
        assertEquals(110, layout.cropTop)
        assertEquals(2102, layout.cropHeight)
        assertEquals(411, layout.dstWidth)
        assertEquals(800, layout.dstHeight)
        assertEquals(34, layout.dstLeft)
        assertEquals(0, layout.dstTop)

        // Build a synthetic 108x240 screen (1:10 scale of 1080x2400):
        // top 11px status bar = pure black, bottom 19px nav bar = pure black,
        // middle content = dark text (rgb 100,100,100 -> luma 100 < 215 -> black) on near-white paper (rgb 220,220,220 -> luma 220 >= 215 -> white).
        val sw = 108
        val sh = 240
        val src = IntArray(sw * sh) { idx ->
            val y = idx / sw
            val x = idx % sw
            when {
                y < 11 || y >= sh - 19 -> 0xFF000000.toInt() // system bars (must be cropped out!)
                x in 40..68 && y in 100..140 -> 0xFF646464.toInt() // dark text box (luma 100 < 215 -> black)
                else -> 0xFFDCDCDC.toInt() // soft gray/white paper (luma 220 >= 215 -> white-clipped!)
            }
        }

        val packed = dev.bluecarrel.app.cast.PhoneCastFrameProcessor.cropAspectFitAndThresholdArgb(
            srcArgb = src,
            srcWidth = sw,
            srcHeight = sh,
            topInsetPx = 11,
            bottomInsetPx = 19,
        )
        assertEquals(48_000, packed.size)

        fun isWhiteBit(x: Int, y: Int): Boolean {
            val b = packed[y * 60 + (x shr 3)].toInt()
            return (b and (0x80 ushr (x and 7))) != 0
        }

        // Left & right white margins (outside 411px centered region) are crisp white (bit = 1).
        assertTrue(isWhiteBit(0, 0))
        assertTrue(isWhiteBit(10, 400))
        assertTrue(isWhiteBit(479, 400))

        // Top & bottom edges of cropped region must be white (black system bars were cropped out).
        assertTrue(isWhiteBit(240, 0))
        assertTrue(isWhiteBit(240, 799))

        // Center dark text box must be crisp black (bit = 0).
        assertFalse(isWhiteBit(240, 400))

        // Verify 1-bit BMP encoding matches expected 62 + 48000 bytes and BM header.
        val bmp = dev.bluecarrel.app.cast.PhoneCastFrameProcessor.packed1BitToBmpBytes(packed)
        assertEquals(62 + 48_000, bmp.size)
        assertEquals('B'.code.toByte(), bmp[0])
        assertEquals('M'.code.toByte(), bmp[1])
    }
}
