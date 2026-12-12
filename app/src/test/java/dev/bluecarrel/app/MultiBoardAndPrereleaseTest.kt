package dev.bluecarrel.app

import dev.bluecarrel.app.cast.PhoneCastFrameProcessor
import dev.bluecarrel.app.data.BleClient
import dev.bluecarrel.app.data.BoardCatalog
import dev.bluecarrel.app.data.Config
import dev.bluecarrel.app.data.DeviceThumb
import dev.bluecarrel.app.data.FirmwareManifest
import dev.bluecarrel.app.data.FirmwareReleaseSource
import dev.bluecarrel.app.data.ReaderHardwareInfo
import dev.bluecarrel.app.data.RemoteDisplayProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MultiBoardAndPrereleaseTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "c".repeat(64)
    private val fullShaA = "1".repeat(64)
    private val fullShaB = "2".repeat(64)
    private val sigA = "3045" + "d".repeat(136)
    private val sigB = "3045" + "e".repeat(136)

    // --- 1. Multi-board firmware.json parsing ------------------------------------

    @Test
    fun firmwareManifest_parsesMultiBoardWithAliasesAndLegacyFallback() {
        val multiJson = """
            {
              "version": "20261213.0900",
              "file": "bluecarrel-x4pro-20261213.0900.bin",
              "size": 4773472,
              "sha256": "$shaA",
              "signature": "$sigA",
              "full_file": "bluecarrel-x4pro-20261213.0900-full.bin",
              "full_sha256": "$fullShaA",
              "aliases": {
                "x3": "x4_x3"
              },
              "boards": {
                "x4pro": {
                  "name": "Xteink X4 Pro",
                  "mcu": "esp32s3",
                  "file": "bluecarrel-x4pro-20261213.0900.bin",
                  "size": 4773472,
                  "sha256": "$shaA",
                  "signature": "$sigA",
                  "full_file": "bluecarrel-x4pro-20261213.0900-full.bin",
                  "full_sha256": "$fullShaA",
                  "screen_width": 480,
                  "screen_height": 800
                },
                "x4_x3": {
                  "name": "Xteink X4 / X3 (ESP32-C3)",
                  "mcu": "esp32c3",
                  "aliases": ["x4", "x3"],
                  "file": "bluecarrel-x4_x3-20261213.0900.bin",
                  "size": 1950000,
                  "sha256": "$shaB",
                  "signature": "$sigB",
                  "full_file": "bluecarrel-x4_x3-20261213.0900-full.bin",
                  "full_sha256": "$fullShaB",
                  "screen_width": 480,
                  "screen_height": 800
                },
                "papers3": {
                  "name": "M5Stack PaperS3",
                  "mcu": "esp32s3",
                  "file": "bluecarrel-papers3-20261213.0900.bin",
                  "size": 4500000,
                  "sha256": "$shaC",
                  "signature": "$sigA",
                  "screen_width": 540,
                  "screen_height": 960
                }
              }
            }
        """.trimIndent()

        val root = FirmwareManifest.parse(multiJson)
        assertEquals(3, root.boards.size)
        assertEquals("x4pro", root.board)
        assertEquals("bluecarrel-x4pro-20261213.0900.bin", root.file)

        // Exact match
        val papers3 = root.resolveForBoard("papers3")
        assertNotNull(papers3)
        assertEquals("papers3", papers3!!.board)
        assertEquals("bluecarrel-papers3-20261213.0900.bin", papers3.file)
        assertEquals(shaC, papers3.sha256)

        // Alias matching: "x4" and "x3" both resolve to "x4_x3"
        val viaX4 = root.resolveForBoard("x4")
        val viaX3 = root.resolveForBoard("x3")
        assertNotNull(viaX4)
        assertNotNull(viaX3)
        assertEquals("x4_x3", viaX4!!.board)
        assertEquals("x4_x3", viaX3!!.board)
        assertEquals("bluecarrel-x4_x3-20261213.0900.bin", viaX4.file)
        assertEquals("bluecarrel-x4_x3-20261213.0900-full.bin", viaX4.fullFile)
        assertEquals(fullShaB, viaX4.fullSha256)

        // Board not in multi-board manifest returns null (never silently substitutes x4pro)
        assertNull(root.resolveForBoard("sticky"))

        // Dynamic BoardCatalog enrichment marks available boards and keeps defaults
        val options = BoardCatalog.optionsFromManifest(root)
        assertTrue(options.size >= 7)
        assertTrue(options.first { it.id == "x4pro" }.firmwareAvailable)
        assertTrue(options.first { it.id == "x4_x3" }.firmwareAvailable)
        assertTrue(options.first { it.id == "papers3" }.firmwareAvailable)
        assertFalse(options.first { it.id == "sticky" }.firmwareAvailable)
        assertEquals(540, options.first { it.id == "papers3" }.defaultWidth)
        assertEquals(960, options.first { it.id == "papers3" }.defaultHeight)
    }

    @Test
    fun firmwareManifest_legacyTopLevelManifestFallsBackForX4ProAndRejectsOtherBoards() {
        val legacyJson = """
            {
              "version": "20261212.2134",
              "file": "bluecarrel-x4pro-20261212.2134.bin",
              "size": 4773472,
              "sha256": "$shaA",
              "signature": "$sigA"
            }
        """.trimIndent()

        val legacy = FirmwareManifest.parse(legacyJson)
        assertTrue(legacy.boards.isEmpty())
        assertEquals("bluecarrel-x4pro-20261212.2134.bin", legacy.resolveForBoard(null)?.file)
        assertEquals("bluecarrel-x4pro-20261212.2134.bin", legacy.resolveForBoard("x4pro")?.file)
        assertNull(legacy.resolveForBoard("x4_x3"))
        assertNull(legacy.resolveForBoard("papers3"))
    }

    // --- 2. GitHub Releases pre-release resolution -------------------------------

    @Test
    fun firmwareReleaseSource_picksNewestPrereleaseWithFirmwareJsonAndSkipsDrafts() {
        val releasesJson = """
            [
              {
                "tag_name": "x4pro-20261213.0100-draft",
                "draft": true,
                "prerelease": true,
                "published_at": "2026-12-13T01:00:00Z",
                "assets": [
                  {
                    "name": "firmware.json",
                    "browser_download_url": "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261213.0100-draft/firmware.json"
                  }
                ]
              },
              {
                "tag_name": "x4pro-20261212.2200-no-manifest",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-12T22:00:00Z",
                "assets": [
                  {
                    "name": "notes.txt",
                    "browser_download_url": "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.2200-no-manifest/notes.txt"
                  }
                ]
              },
              {
                "tag_name": "x4pro-20261212.1657",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-12-12T17:04:11Z",
                "assets": [
                  {
                    "name": "firmware.json",
                    "browser_download_url": "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.1657/firmware.json"
                  }
                ]
              },
              {
                "tag_name": "x4pro-20261212.2134-test",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-12T21:42:22Z",
                "assets": [
                  {
                    "name": "bluecarrel-x4pro-20261212.2134.bin",
                    "browser_download_url": "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.2134-test/bluecarrel-x4pro-20261212.2134.bin"
                  },
                  {
                    "name": "firmware.json",
                    "browser_download_url": "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.2134-test/firmware.json"
                  }
                ]
              }
            ]
        """.trimIndent()

        // With pre-releases enabled, picks x4pro-20261212.2134-test even though it appeared after stable in JSON
        val testRel = FirmwareReleaseSource.newestFromReleasesJson(releasesJson, includePrereleases = true)
        assertEquals("x4pro-20261212.2134-test", testRel.tag)
        assertTrue(testRel.isPrerelease)
        assertEquals(
            "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.2134-test/firmware.json",
            testRel.manifestUrl,
        )
        assertEquals(
            "https://github.com/jaymart1983/bluecarrel-firmware/releases/download/x4pro-20261212.2134-test",
            testRel.downloadBaseUrl,
        )

        // With pre-releases disabled, skips the -test build and returns stable
        val stableRel = FirmwareReleaseSource.newestFromReleasesJson(releasesJson, includePrereleases = false)
        assertEquals("x4pro-20261212.1657", stableRel.tag)
        assertFalse(stableRel.isPrerelease)

        // Empty releases throws IllegalArgumentException
        try {
            FirmwareReleaseSource.newestFromReleasesJson("[]")
            fail("Expected empty releases list to throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("No published firmware releases"))
        }

        // Config helper activates GitHub pre-release API only when updatesUrl is blank
        assertTrue(Config(updatesUrl = "", includeTestFirmware = true).usesGitHubPrereleaseFirmware)
        assertFalse(Config(updatesUrl = "", includeTestFirmware = false).usesGitHubPrereleaseFirmware)
        assertFalse(Config(updatesUrl = "https://example.com/fw/", includeTestFirmware = true).usesGitHubPrereleaseFirmware)
    }

    // --- 3. BLE about hardware & screen geometry parsing -------------------------

    @Test
    fun bleAbout_parsesBoardScreenGeometryAndMcuAndDrivesPairedReaderProfile() {
        val about = JSONObject(
            """
            {
              "firmware_version": "20261213.0900",
              "board": "PaperS3",
              "screen_width": 540,
              "screen_height": 960,
              "mcu": "ESP32S3",
              "features": ["bce_v1", "pagebook"]
            }
            """.trimIndent()
        )
        val hw = BleClient.parseAboutHardware(about)
        assertEquals("papers3", hw.board)
        assertEquals("papers3", hw.canonicalBoard)
        assertEquals("M5Stack PaperS3", hw.boardDisplayName)
        assertEquals(540, hw.screenWidth)
        assertEquals(960, hw.screenHeight)
        assertEquals(540, hw.effectiveWidth)
        assertEquals(960, hw.effectiveHeight)
        assertEquals("esp32s3", hw.mcu)
        assertTrue(hw.hasGeometry)

        // CarrelCast presets include dynamic "Paired Reader (540×960)" first
        val presets = RemoteDisplayProfile.presetsFor(hw)
        assertEquals("paired", presets.first().id)
        assertEquals("Paired Reader (540×960)", presets.first().label)
        assertEquals(540, presets.first().width)
        assertEquals(960, presets.first().height)
        assertEquals(240, presets.first().dpi)
        assertTrue(presets.any { it.id == "x4pro" })
        assertTrue(presets.any { it.id == "reader6" })

        // Missing fields fall back to 480×800
        val emptyHw = BleClient.parseAboutHardware(JSONObject("""{"firmware_version":"20261209.1934"}"""))
        assertFalse(emptyHw.isPopulated)
        assertFalse(emptyHw.hasGeometry)
        assertEquals(480, emptyHw.effectiveWidth)
        assertEquals(800, emptyHw.effectiveHeight)

        // Alias board canonicalization: "x4" -> "x4_x3"
        val c3Hw = BleClient.parseAboutHardware(
            JSONObject("""{"board":"x4","screen_width":480,"screen_height":800,"mcu":"esp32c3"}""")
        )
        assertEquals("x4_x3", c3Hw.canonicalBoard)
        assertEquals("Xteink X4 / X3 (ESP32-C3)", c3Hw.boardDisplayName)
        assertEquals("esp32c3", c3Hw.mcu)
    }

    // --- 4. PhoneCastFrameProcessor dynamic non-480x800 resolution ---------------

    @Test
    fun phoneCastFrameProcessor_renders540x960AndNon32AlignedBmpCleanly() {
        val targetW = 540
        val targetH = 960
        // Simulate a 1080×2400 phone screenshot with 100px status bar and 120px nav bar.
        val srcW = 1080
        val srcH = 2400
        val layout = PhoneCastFrameProcessor.computeAspectFit(
            srcWidth = srcW,
            srcHeight = srcH,
            topInsetPx = 100,
            bottomInsetPx = 120,
            targetWidth = targetW,
            targetHeight = targetH,
        )
        assertEquals(targetW, layout.targetWidth)
        assertEquals(targetH, layout.targetHeight)
        assertEquals(targetH, layout.dstHeight)
        assertTrue("Expected centered horizontal margins on 540×960", layout.dstLeft > 0)
        assertTrue(layout.dstWidth < targetW)

        // Render a black source frame on pure white canvas at 540×960
        val srcArgb = IntArray(srcW * srcH) { 0xFF000000.toInt() }
        val packed = PhoneCastFrameProcessor.cropAspectFitAndThresholdArgb(
            srcArgb = srcArgb,
            srcWidth = srcW,
            srcHeight = srcH,
            topInsetPx = 100,
            bottomInsetPx = 120,
            targetWidth = targetW,
            targetHeight = targetH,
        )
        // Stride for 540 px is (540 + 7) / 8 = 68 bytes -> 68 * 960 = 65,280 bytes
        assertEquals(68 * 960, packed.size)
        assertEquals(PhoneCastFrameProcessor.packedByteCount(targetW, targetH), packed.size)

        // Leftmost pixel (x=0, white side margin) must be bit 1 (white)
        assertTrue((packed[0].toInt() and 0x80) != 0)
        // Center pixel inside black content must be bit 0 (black)
        val centerIdx = (targetH / 2) * 68 + ((targetW / 2) shr 3)
        val centerMask = 0x80 ushr ((targetW / 2) and 7)
        assertEquals(0, packed[centerIdx].toInt() and centerMask)

        // BMP encoding works for 540×960 AND for widths whose packed stride isn't 4-byte aligned (e.g. 400×600)
        val bmp540 = PhoneCastFrameProcessor.packed1BitToBmpBytes(packed, targetW, targetH)
        assertEquals('B'.code.toByte(), bmp540[0])
        assertEquals('M'.code.toByte(), bmp540[1])
        assertEquals(DeviceThumb.bmpBytes(targetW, targetH), bmp540.size)

        val w400 = 400 // packed stride = 50, BMP 4-byte stride = 52
        val h600 = 600
        val packed400 = ByteArray(PhoneCastFrameProcessor.packedByteCount(w400, h600)) { 0xFF.toByte() }
        val bmp400 = PhoneCastFrameProcessor.packed1BitToBmpBytes(packed400, w400, h600)
        assertEquals(DeviceThumb.bmpBytes(w400, h600), bmp400.size)
    }
}
