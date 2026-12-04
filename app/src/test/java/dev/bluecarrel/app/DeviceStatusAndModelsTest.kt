package dev.bluecarrel.app

import dev.bluecarrel.app.data.Config
import dev.bluecarrel.app.data.DeviceStatus
import dev.bluecarrel.app.data.FirmwareManifest
import dev.bluecarrel.app.data.PendingRequest
import dev.bluecarrel.app.data.Progress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatusAndModelsTest {

    @Test
    fun deviceStatus_parsesAuthErrorAndTrustedHost() {
        val json = """
            {
              "state": "connected",
              "auth_error": "bad code",
              "protocol_version": 2,
              "firmware_name": "CrossPoint X4 Pro",
              "device_id": "abc123",
              "upload_kinds": ["book", "firmware", "progress"],
              "download_kinds": ["library", "settings", "about"]
            }
        """.trimIndent()

        val status = DeviceStatus.parse(json)!!
        assertEquals("connected", status.state)
        assertEquals("bad code", status.authError)
        assertNull(status.error)
        assertFalse(status.trustedHost)
        assertEquals(2, status.protocolVersion)
        assertEquals("CrossPoint X4 Pro", status.firmwareName)
        assertEquals("abc123", status.deviceId)
        assertTrue("progress" in status.uploadKinds)
        assertTrue("settings" in status.downloadKinds)
    }

    @Test
    fun deviceStatus_parsesPendingCatalogRequest() {
        val json = """
            {
              "state": "connected",
              "trusted_host": "Bluecarrel",
              "pending": {
                "op": "catalog_page",
                "req": 7,
                "offset": 12,
                "limit": 6,
                "desc_max": 120,
                "thumb_w": 72,
                "thumb_h": 108,
                "timeout_ms": 25000
              }
            }
        """.trimIndent()

        val status = DeviceStatus.parse(json)!!
        assertTrue(status.trustedHost)
        val p = status.pending
        assertNotNull(p)
        assertEquals("catalog_page", p!!.op)
        assertEquals(7, p.req)
        assertEquals(12, p.offset)
        assertEquals(6, p.limit)
        assertEquals(120, p.descMax)
        assertEquals(72, p.thumbWidth)
        assertEquals(108, p.thumbHeight)
        assertEquals(25_000L, p.timeoutMs)
    }

    @Test
    fun pendingRequest_ignoresInvalidOpOrZeroReq() {
        assertNull(PendingRequest.parse(org.json.JSONObject("""{"op":"","req":1}""")))
        assertNull(PendingRequest.parse(org.json.JSONObject("""{"op":"catalog_page","req":0}""")))
    }

    @Test
    fun progress_ageStampPrefersSetAtOverServerTimestamp() {
        val p = Progress(
            document = "d",
            percentage = 0.456f,
            device = "X4 Pro",
            timestamp = 1_750_000_500L,
            raw = """{"src":"reader","set_at":1750000100}""",
        )
        assertEquals(1_750_000_100L, p.ageStamp)
        assertEquals("45.6%", p.percentLabel)
    }

    @Test
    fun config_effectiveUpdatesUrlFallsBackToDefaultWhenBlank() {
        val blank = Config(updatesUrl = "   ")
        assertEquals(dev.bluecarrel.app.data.DEFAULT_UPDATES_URL, blank.effectiveUpdatesUrl)

        val custom = Config(updatesUrl = "https://example.com/fw/")
        assertEquals("https://example.com/fw/", custom.effectiveUpdatesUrl)
    }

    @Test
    fun firmwareManifest_parsesValidJson() {
        val sha = "a".repeat(64)
        val sig = "3045" + "b".repeat(136)
        val m = FirmwareManifest.parse(
            """{"version":"20261204.0700","file":"firmware.bin","size":4194304,"sha256":"$sha","signature":"$sig"}"""
        )
        assertEquals("20261204.0700", m.version)
        assertEquals("firmware.bin", m.file)
        assertEquals(4194304L, m.size)
        assertEquals(sha, m.sha256)
        assertEquals(sig, m.signature)
    }
}
