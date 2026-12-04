package dev.bluecarrel.app

import dev.bluecarrel.app.data.CatalogContainer
import dev.bluecarrel.app.data.DeviceThumb
import dev.bluecarrel.app.data.KoreaderHash
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogContainerAndThumbTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun catalogContainer_sanitizeIdEnforcesFirmwareConstraints() {
        val dirty = "urn:uuid:1234\"quoted\\slash\ncontrol" + "x".repeat(80)
        val clean = CatalogContainer.sanitizeId(dirty, fallback = "fallback.epub")
        assertTrue(clean.isNotEmpty())
        assertTrue(clean.toByteArray(Charsets.UTF_8).size <= CatalogContainer.MAX_ID_BYTES)
        assertFalse('"' in clean)
        assertFalse('\\' in clean)
        assertTrue(clean.all { it.code in 0x20..0x7E })

        val fromEmpty = CatalogContainer.sanitizeId("   ", fallback = "book-1")
        assertEquals("book-1", fromEmpty)
    }

    @Test
    fun catalogContainer_buildsValidHeaderAndRespectsContainerCap() {
        val thumb = DeviceThumb.toBmp(
            DeviceThumb.dither(
                IntArray(DeviceThumb.LIST_WIDTH * DeviceThumb.LIST_HEIGHT) { 128 },
                DeviceThumb.LIST_WIDTH,
                DeviceThumb.LIST_HEIGHT,
            ),
            DeviceThumb.LIST_WIDTH,
            DeviceThumb.LIST_HEIGHT,
        )
        val items = (1..6).map { i ->
            CatalogContainer.Item(
                id = "id-$i",
                title = "Book $i",
                author = "Author $i",
                description = "A".repeat(400),
                filename = "book_$i.epub",
                format = "epub",
                size = 123_456L,
                thumbnail = thumb,
            )
        }

        val blob = CatalogContainer.page(req = 3, offset = 0, total = 20, items = items, descMax = 120)
        assertTrue(blob.size <= CatalogContainer.MAX_CONTAINER_BYTES)
        assertEquals('C'.code.toByte(), blob[0])
        assertEquals('P'.code.toByte(), blob[1])
        assertEquals('C'.code.toByte(), blob[2])
        assertEquals('T'.code.toByte(), blob[3])
        assertEquals(1.toByte(), blob[4])
        val jsonLen = (blob[6].toInt() and 0xFF) or ((blob[7].toInt() and 0xFF) shl 8)
        assertTrue(jsonLen <= CatalogContainer.MAX_JSON_BYTES)
        val header = JSONObject(String(blob, 8, jsonLen, Charsets.UTF_8))
        assertEquals(3, header.getInt("req"))
        assertEquals(20, header.getInt("total"))
        assertEquals(6, header.getJSONArray("items").length())
    }

    @Test
    fun deviceThumb_emitsAligned1BitBmpHeader() {
        val w = DeviceThumb.LIST_WIDTH
        val h = DeviceThumb.LIST_HEIGHT
        val grey = IntArray(w * h) { 0xFF }
        val bmp = DeviceThumb.toBmp(DeviceThumb.dither(grey, w, h), w, h)

        assertEquals('B'.code.toByte(), bmp[0])
        assertEquals('M'.code.toByte(), bmp[1])
        val expectedStride = ((w + 31) / 32) * 4
        assertEquals(12, expectedStride)
        assertEquals(DeviceThumb.HEADER_BYTES + expectedStride * h, bmp.size)
    }

    @Test
    fun koreaderHash_producesDeterministic32CharMd5Hex() {
        val f = tmp.newFile("hash-test.epub")
        f.writeBytes(ByteArray(4096) { (it and 0xFF).toByte() })

        val h1 = KoreaderHash.fromContent(f)
        val h2 = KoreaderHash.fromContent(f)
        assertEquals(32, h1.length)
        assertTrue(h1.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(h1, h2)
    }
}
