package dev.bluecarrel.app

import dev.bluecarrel.app.usb.AndroidUsbCdcTransport
import dev.bluecarrel.app.usb.Esp32S3SlipProtocol
import dev.bluecarrel.app.usb.EspChip
import dev.bluecarrel.app.usb.EspImageKind
import dev.bluecarrel.app.usb.EspImageValidator
import dev.bluecarrel.app.usb.FlashSegment
import dev.bluecarrel.app.usb.UsbFlashPhase
import dev.bluecarrel.app.usb.UsbReaderInfo
import dev.bluecarrel.app.usb.UsbSerialTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

class Esp32S3UsbFlashTest {

    // --- EspImageValidator tests -------------------------------------------------

    @Test
    fun validatesFullEsp32S3Image() {
        val img = makeFakeFullImage(appSize = 4096, chipId = EspImageValidator.ESP32_S3_CHIP_ID)
        val validated = EspImageValidator.validate(img)
        assertEquals(EspImageKind.FULL_IMAGE, validated.kind)
        assertEquals(EspChip.ESP32_S3, validated.chip)
        assertEquals(1, validated.segments.size)
        assertEquals(0x0, validated.segments[0].offset)
        assertEquals(img.size, validated.totalBytes)
    }

    @Test
    fun validatesFullAndAppOnlyEsp32C3Images() {
        val fullC3 = makeFakeFullImage(appSize = 4096, chipId = EspImageValidator.ESP32_C3_CHIP_ID)
        val validatedFull = EspImageValidator.validate(fullC3, expectedChip = EspChip.ESP32_C3)
        assertEquals(EspImageKind.FULL_IMAGE, validatedFull.kind)
        assertEquals(EspChip.ESP32_C3, validatedFull.chip)
        assertEquals(0x0, validatedFull.segments[0].offset)

        val appC3 = makeFakeAppImage(size = 8192, chipId = EspImageValidator.ESP32_C3_CHIP_ID)
        val validatedApp = EspImageValidator.validate(appC3)
        assertEquals(EspImageKind.APP_ONLY, validatedApp.kind)
        assertEquals(EspChip.ESP32_C3, validatedApp.chip)
        assertEquals(2, validatedApp.segments.size)
        assertEquals(EspImageValidator.OTADATA_OFFSET, validatedApp.segments[0].offset)
        assertEquals(EspImageValidator.APP0_OFFSET, validatedApp.segments[1].offset)
    }

    @Test
    fun validatesStockFullBackupWithDifferentAppOffset() {
        val buf = ByteArray(0x22000) { 0xFF.toByte() }
        buf[0] = 0xE9.toByte()
        buf[12] = 9
        buf[13] = 0
        buf[EspImageValidator.PARTITION_TABLE_OFFSET] = 0xAA.toByte()
        buf[EspImageValidator.PARTITION_TABLE_OFFSET + 1] = 0x50.toByte()
        val validated = EspImageValidator.validate(buf)
        assertEquals(EspImageKind.FULL_IMAGE, validated.kind)
        assertEquals(EspChip.ESP32_S3, validated.chip)
        assertEquals(0x0, validated.segments[0].offset)
    }

    @Test
    fun validatesAppOnlyEsp32S3ImageWithOtadataErase() {
        val app = makeFakeAppImage(size = 8192)
        val validated = EspImageValidator.validate(app)
        assertEquals(EspImageKind.APP_ONLY, validated.kind)
        assertEquals(EspChip.ESP32_S3, validated.chip)
        assertEquals(2, validated.segments.size)
        assertEquals(EspImageValidator.OTADATA_OFFSET, validated.segments[0].offset)
        assertEquals(EspImageValidator.OTADATA_SIZE, validated.segments[0].data.size)
        assertTrue(validated.segments[0].data.all { it == 0xFF.toByte() })
        assertEquals(EspImageValidator.APP0_OFFSET, validated.segments[1].offset)
        assertArrayEquals(app, validated.segments[1].data)
    }

    @Test
    fun rejectsChipMismatchUnsupportedChipAndCorruptHeader() {
        val c3App = makeFakeAppImage(size = 4096, chipId = EspImageValidator.ESP32_C3_CHIP_ID)
        try {
            EspImageValidator.validate(c3App, expectedChip = EspChip.ESP32_S3)
            fail("Expected ESP32-C3 image to be rejected when ESP32-S3 is expected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("ESP32-C3"))
            assertTrue(e.message!!.contains("ESP32-S3"))
        }

        val origEsp32App = makeFakeAppImage(size = 4096, chipId = 0)
        try {
            EspImageValidator.validate(origEsp32App)
            fail("Expected unsupported ESP32 (chip_id=0) image to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Unsupported ESP chip"))
        }

        val html = "<html>not firmware</html>".repeat(30).toByteArray()
        try {
            EspImageValidator.validate(html)
            fail("Expected HTML to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("0xE9"))
        }
    }

    @Test
    fun parsesFullImageFromSha256SumsForSingleAndMultiBoardReleases() {
        val sums = """
            866c8a5626dea9756afb6bd2740b0a002e0052153e2f534003c8a01be6c70a2c  bluecarrel-x4pro-20261204.1824-full.bin
            1111111111111111111111111111111111111111111111111111111111111111  bluecarrel-x4_x3-20261204.1824-full.bin
            2222222222222222222222222222222222222222222222222222222222222222  bluecarrel-papers3-20261204.1824-full.bin
            b197066c922cdf1b3c1b825b4931af7598f40198938dda0d892e5c6bcb19fbdf  bluecarrel-x4pro-20261204.1824.bin
        """.trimIndent()
        assertEquals(
            "bluecarrel-x4pro-20261204.1824-full.bin" to "866c8a5626dea9756afb6bd2740b0a002e0052153e2f534003c8a01be6c70a2c",
            EspImageValidator.findFullImageInSums(sums, "20261204.1824", board = "x4pro"),
        )
        assertEquals(
            "bluecarrel-x4_x3-20261204.1824-full.bin" to "1111111111111111111111111111111111111111111111111111111111111111",
            EspImageValidator.findFullImageInSums(sums, "20261204.1824", board = "x4"),
        )
        assertEquals(
            "bluecarrel-papers3-20261204.1824-full.bin" to "2222222222222222222222222222222222222222222222222222222222222222",
            EspImageValidator.findFullImageInSums(sums, "20261204.1824", board = "papers3"),
        )
        assertNull(EspImageValidator.findFullImageInSums(sums, "20261204.1824", board = "sticky"))
        assertNull(EspImageValidator.findFullImageInSums("not valid", "20261204.1824"))
    }

    // --- SLIP & Checksum tests ---------------------------------------------------

    @Test
    fun slipRoundTripsSpecialBytes() {
        val raw = byteArrayOf(0x00, 0xC0.toByte(), 0xDB.toByte(), 0xDC.toByte(), 0xDD.toByte(), 0x55, 0xC0.toByte())
        val encoded = Esp32S3SlipProtocol.slipEncode(raw)
        assertEquals(0xC0, encoded.first().toInt() and 0xFF)
        assertEquals(0xC0, encoded.last().toInt() and 0xFF)
        val inner = encoded.copyOfRange(1, encoded.size - 1)
        assertArrayEquals(raw, Esp32S3SlipProtocol.slipDecode(inner))
    }

    @Test
    fun checksumMatchesEspRomXorSeed() {
        assertEquals(0xEF, Esp32S3SlipProtocol.checksum(ByteArray(0)))
        assertEquals(0xEF xor 0x12 xor 0x34, Esp32S3SlipProtocol.checksum(byteArrayOf(0x12, 0x34)))
    }

    // --- End-to-end simulated ESP32-S3 & ESP32-C3 ROM flashing tests -------------

    @Test
    fun endToEndConnectFlashVerifyAndRebootAgainstSimulatedRom() {
        val fake = FakeEspRomTransport(chipMagic = Esp32S3SlipProtocol.ESP32_S3_MAGIC)
        val protocol = Esp32S3SlipProtocol(fake)

        val phases = mutableListOf<UsbFlashPhase>()
        val detected = protocol.connectAndPrepare(expectedChip = EspChip.ESP32_S3) { phases += it.phase }
        assertEquals(EspChip.ESP32_S3, detected)
        assertEquals(EspChip.ESP32_S3, protocol.detectedChip)

        assertTrue("Expected USB-JTAG reset DTR/RTS sequence", fake.dtrRtsHistory.size >= 4)
        assertTrue("Expected RTC WDT disabled", fake.writtenRegs.containsKey(Esp32S3SlipProtocol.RTC_CNTL_WDTCONFIG0_REG))
        assertTrue("Expected SWD auto-feed enabled", fake.writtenRegs.containsKey(Esp32S3SlipProtocol.RTC_CNTL_SWD_CONF_REG))
        assertTrue("Expected SPI_ATTACH", fake.spiAttached)
        assertEquals(Esp32S3SlipProtocol.DEFAULT_FLASH_SIZE_BYTES, fake.configuredFlashSize)

        val payload = ByteArray(12_345) { ((it * 31 + 7) and 0xFF).toByte() }
        val seg = FlashSegment(offset = 0x10000, data = payload, label = "app0")
        protocol.flashAndReboot(listOf(seg)) { phases += it.phase }

        assertArrayEquals(payload, fake.flashedSegments[0x10000])
        assertTrue(UsbFlashPhase.ERASING in phases)
        assertTrue(UsbFlashPhase.FLASHING in phases)
        assertTrue(UsbFlashPhase.VERIFYING in phases)
        assertTrue(UsbFlashPhase.REBOOTING in phases)
        assertTrue(
            "Expected force-download bit cleared before reset",
            fake.writtenRegs.containsKey(Esp32S3SlipProtocol.RTC_CNTL_OPTION1_REG),
        )
        // Last two DTR/RTS transitions must pulse RTS true -> false for hard reset.
        val tail = fake.dtrRtsHistory.takeLast(2)
        assertEquals(listOf(false to true, false to false), tail)
    }

    @Test
    fun endToEndConnectFlashVerifyAndRebootAgainstSimulatedEsp32C3Rom() {
        for (c3Magic in listOf(Esp32S3SlipProtocol.ESP32_C3_MAGIC_ECO1, Esp32S3SlipProtocol.ESP32_C3_MAGIC_ECO3)) {
            val fake = FakeEspRomTransport(chipMagic = c3Magic)
            val protocol = Esp32S3SlipProtocol(fake)

            val detected = protocol.connectAndPrepare(expectedChip = EspChip.ESP32_C3)
            assertEquals(EspChip.ESP32_C3, detected)
            assertTrue("Expected C3 RTC WDT disabled", fake.writtenRegs.containsKey(Esp32S3SlipProtocol.ESP32_C3_RTC_CNTL_WDTCONFIG0_REG))
            assertTrue("Expected C3 SWD auto-feed enabled", fake.writtenRegs.containsKey(Esp32S3SlipProtocol.ESP32_C3_RTC_CNTL_SWD_CONF_REG))
            assertTrue("Expected SPI_ATTACH on C3", fake.spiAttached)

            val payload = ByteArray(6_144) { ((it * 17 + 3) and 0xFF).toByte() }
            val seg = FlashSegment(offset = 0x0, data = payload, label = "full image")
            protocol.flashAndReboot(listOf(seg))

            assertArrayEquals(payload, fake.flashedSegments[0x0])
            assertTrue(
                "Expected C3 force-download bit cleared before reset",
                fake.writtenRegs.containsKey(Esp32S3SlipProtocol.ESP32_C3_RTC_CNTL_OPTION1_REG),
            )
        }
    }

    @Test
    fun abortsBeforeTouchingFlashOnChipMismatchOrUnknownMagic() {
        val fakeC3 = FakeEspRomTransport(chipMagic = Esp32S3SlipProtocol.ESP32_C3_MAGIC_ECO1)
        val mismatchProtocol = Esp32S3SlipProtocol(fakeC3)
        try {
            mismatchProtocol.connectAndPrepare(expectedChip = EspChip.ESP32_S3)
            fail("Expected chip mismatch to throw ChipMismatchException")
        } catch (e: Esp32S3SlipProtocol.ChipMismatchException) {
            assertEquals(EspChip.ESP32_C3, e.detected)
            assertEquals(EspChip.ESP32_S3, e.expected)
            assertFalse("Must not touch SPI flash on mismatch", fakeC3.spiAttached)
        }

        val fakeUnknown = FakeEspRomTransport(chipMagic = 0x00F01D83) // original ESP32
        val unknownProtocol = Esp32S3SlipProtocol(fakeUnknown)
        try {
            unknownProtocol.connectAndPrepare()
            fail("Expected unsupported chip magic to be rejected")
        } catch (e: Esp32S3SlipProtocol.FlashException) {
            assertTrue(e.message!!.contains("Unsupported chip"))
            assertFalse("Must not touch SPI flash on unknown chip", fakeUnknown.spiAttached)
        }
    }

    @Test
    fun failsWhenRomMd5DoesNotMatch() {
        val fake = FakeEspRomTransport(corruptMd5 = true)
        val protocol = Esp32S3SlipProtocol(fake)
        protocol.connectAndPrepare()
        val seg = FlashSegment(offset = 0x0, data = ByteArray(2048) { 0x42 }, label = "test")
        try {
            protocol.flashAndReboot(listOf(seg))
            fail("Expected MD5 mismatch to throw FlashException")
        } catch (e: Esp32S3SlipProtocol.FlashException) {
            assertTrue(e.message!!.contains("MD5"))
        }
    }

    // --- Helpers -----------------------------------------------------------------

    private fun makeFakeFullImage(appSize: Int, chipId: Int = 9): ByteArray {
        val buf = ByteArray(EspImageValidator.APP0_OFFSET + appSize) { 0xFF.toByte() }
        // Bootloader header at 0x0
        buf[0] = 0xE9.toByte()
        buf[12] = (chipId and 0xFF).toByte()
        buf[13] = ((chipId ushr 8) and 0xFF).toByte()
        // Partition table magic at 0x8000
        buf[EspImageValidator.PARTITION_TABLE_OFFSET] = 0xAA.toByte()
        buf[EspImageValidator.PARTITION_TABLE_OFFSET + 1] = 0x50.toByte()
        // App header at 0x10000
        val app = makeFakeAppImage(appSize, chipId)
        System.arraycopy(app, 0, buf, EspImageValidator.APP0_OFFSET, app.size)
        return buf
    }

    private fun makeFakeAppImage(size: Int, chipId: Int = 9): ByteArray {
        val buf = ByteArray(size)
        buf[0] = 0xE9.toByte()
        buf[12] = (chipId and 0xFF).toByte()
        buf[13] = ((chipId ushr 8) and 0xFF).toByte()
        ByteBuffer.wrap(buf, EspImageValidator.APP_DESC_OFFSET_IN_APP, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(EspImageValidator.APP_DESC_MAGIC)
        return buf
    }

    /**
     * Stateful fake ESP32-S3 / ESP32-C3 ROM bootloader speaking SLIP over fragmented 64-byte USB reads.
     */
    private class FakeEspRomTransport(
        private val chipMagic: Int = Esp32S3SlipProtocol.ESP32_S3_MAGIC,
        private val corruptMd5: Boolean = false,
    ) : UsbSerialTransport {
        override val isUsbJtagSerial: Boolean = true
        val dtrRtsHistory = mutableListOf<Pair<Boolean, Boolean>>()
        val writtenRegs = mutableMapOf<Int, Int>()
        var spiAttached = false
        var configuredFlashSize = 0
        val flashedSegments = mutableMapOf<Int, ByteArray>()

        private val txToHost = ArrayDeque<Byte>()
        private var currentOffset = 0
        private var currentExpectedBlocks = 0
        private var currentDeflStream = ByteArrayOutputStream()

        override fun setDtrRts(dtr: Boolean, rts: Boolean) {
            dtrRtsHistory += dtr to rts
        }

        override fun setBaudRate(baud: Int) {}
        override fun sleepMs(ms: Long) {}
        override fun close() {}

        override fun drainInput(maxWaitMs: Int) {
            txToHost.clear()
        }

        override fun write(data: ByteArray, timeoutMs: Int) {
            assertEquals(0xC0, data.first().toInt() and 0xFF)
            assertEquals(0xC0, data.last().toInt() and 0xFF)
            val pkt = Esp32S3SlipProtocol.slipDecode(data.copyOfRange(1, data.size - 1))
            val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
            val dir = bb.get(0).toInt() and 0xFF
            assertEquals(0x00, dir)
            val op = bb.get(1).toInt() and 0xFF
            val size = bb.getShort(2).toInt() and 0xFFFF
            val csum = bb.getInt(4)
            val payload = pkt.copyOfRange(8, 8 + size)

            when (op) {
                Esp32S3SlipProtocol.OP_SYNC -> {
                    // Simulate noisy boot text before SLIP frames, plus 8 sync replies like real ROM.
                    "ESP-ROM:esp32-20210327\r\n".toByteArray().forEach { txToHost.addLast(it) }
                    repeat(8) { enqueueReply(op, value = 0, body = ByteArray(0)) }
                }
                Esp32S3SlipProtocol.OP_READ_REG -> {
                    val addr = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).int
                    val v = when (addr) {
                        Esp32S3SlipProtocol.CHIP_DETECT_MAGIC_REG_ADDR -> chipMagic
                        Esp32S3SlipProtocol.UARTDEV_BUF_NO -> Esp32S3SlipProtocol.UARTDEV_BUF_NO_USB_JTAG_SERIAL
                        Esp32S3SlipProtocol.ESP32_C3_UARTDEV_BUF_NO -> Esp32S3SlipProtocol.ESP32_C3_UARTDEV_BUF_NO_USB_JTAG_SERIAL
                        else -> writtenRegs[addr] ?: 0
                    }
                    enqueueReply(op, value = v, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_WRITE_REG -> {
                    val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    val addr = p.int
                    val value = p.int
                    writtenRegs[addr] = value
                    enqueueReply(op, value = 0, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_SPI_ATTACH -> {
                    assertEquals(8, payload.size)
                    spiAttached = true
                    enqueueReply(op, value = 0, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_SPI_SET_PARAMS -> {
                    val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    p.int // fl_id
                    configuredFlashSize = p.int
                    enqueueReply(op, value = 0, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_FLASH_DEFL_BEGIN -> {
                    assertEquals(20, payload.size)
                    val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    p.int // write_size
                    currentExpectedBlocks = p.int
                    val blkSize = p.int
                    assertEquals(Esp32S3SlipProtocol.ROM_FLASH_WRITE_SIZE, blkSize)
                    currentOffset = p.int
                    val enc = p.int
                    assertEquals(0, enc)
                    currentDeflStream = ByteArrayOutputStream()
                    enqueueReply(op, value = 0, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_FLASH_DEFL_DATA -> {
                    val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    val dataLen = p.int
                    val seq = p.int
                    val chunk = payload.copyOfRange(16, 16 + dataLen)
                    assertEquals(Esp32S3SlipProtocol.checksum(chunk), csum)
                    currentDeflStream.write(chunk)
                    if (seq == currentExpectedBlocks - 1) {
                        flashedSegments[currentOffset] = zlibDecompress(currentDeflStream.toByteArray())
                    }
                    enqueueReply(op, value = 0, body = ByteArray(0))
                }
                Esp32S3SlipProtocol.OP_SPI_FLASH_MD5 -> {
                    val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    val addr = p.int
                    val len = p.int
                    val stored = flashedSegments[addr] ?: ByteArray(len)
                    val slice = stored.copyOf(len)
                    val hex = if (corruptMd5) "0".repeat(32) else Esp32S3SlipProtocol.md5Hex(slice)
                    enqueueReply(op, value = 0, body = hex.toByteArray(Charsets.US_ASCII))
                }
                else -> fail("Unexpected ESP32-S3 opcode 0x%02X".format(op))
            }
        }

        override fun read(maxBytes: Int, timeoutMs: Int): ByteArray {
            if (txToHost.isEmpty()) return ByteArray(0)
            // Return at most 64 bytes per call to exercise multi-packet USB bulk reassembly.
            val n = minOf(maxBytes, 64, txToHost.size)
            val out = ByteArray(n)
            for (i in 0 until n) out[i] = txToHost.removeFirst()
            return out
        }

        private fun enqueueReply(op: Int, value: Int, body: ByteArray, status: Int = 0, error: Int = 0) {
            val payload = ByteArray(body.size + Esp32S3SlipProtocol.ROM_STATUS_BYTES)
            System.arraycopy(body, 0, payload, 0, body.size)
            payload[body.size] = status.toByte()
            payload[body.size + 1] = error.toByte()
            val pkt = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x01)
                .put(op.toByte())
                .putShort(payload.size.toShort())
                .putInt(value)
                .put(payload)
                .array()
            val framed = Esp32S3SlipProtocol.slipEncode(pkt)
            for (b in framed) txToHost.addLast(b)
        }

        private fun zlibDecompress(bytes: ByteArray): ByteArray {
            val inf = Inflater()
            inf.setInput(bytes)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            try {
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0 && inf.needsInput()) break
                    out.write(buf, 0, n)
                }
            } finally {
                inf.end()
            }
            return out.toByteArray()
        }
    }

    @Test
    fun `supported USB reader classification accepts Espressif CDC and rejects other adapters`() {
        assertTrue(
            AndroidUsbCdcTransport.isSupportedReader(
                vendorId = AndroidUsbCdcTransport.ESPRESSIF_VID,
                productId = AndroidUsbCdcTransport.ESP32_S3_USB_JTAG_PID,
                hasCdcAcm = true,
            )
        )
        assertTrue(
            AndroidUsbCdcTransport.isSupportedReader(
                vendorId = AndroidUsbCdcTransport.ESPRESSIF_VID,
                productId = 0x0002, // TinyUSB CDC
                hasCdcAcm = true,
            )
        )
        assertFalse(
            AndroidUsbCdcTransport.isSupportedReader(
                vendorId = 0x1A86, // CH340 USB-serial adapter (not an ESP32-S3 reader)
                productId = 0x7523,
                hasCdcAcm = true,
            )
        )
        assertFalse(
            AndroidUsbCdcTransport.isSupportedReader(
                vendorId = AndroidUsbCdcTransport.ESPRESSIF_VID,
                productId = AndroidUsbCdcTransport.ESP32_S3_USB_JTAG_PID,
                hasCdcAcm = false,
            )
        )
    }

    @Test
    fun `UiState exposes only supported USB readers as connected and honors picker selection`() {
        val unsupported = UsbReaderInfo(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x1A86,
            productId = 0x7523,
            productName = "USB Serial",
            isRomJtagSerial = false,
            isEspressif = false,
            hasPermission = true,
        )
        val x4Tiny = UsbReaderInfo(
            deviceName = "/dev/bus/usb/001/003",
            vendorId = AndroidUsbCdcTransport.ESPRESSIF_VID,
            productId = 0x0002,
            productName = null,
            isRomJtagSerial = false,
            isEspressif = true,
            hasPermission = false,
        )
        val x4Rom = UsbReaderInfo(
            deviceName = "/dev/bus/usb/001/004",
            vendorId = AndroidUsbCdcTransport.ESPRESSIF_VID,
            productId = AndroidUsbCdcTransport.ESP32_S3_USB_JTAG_PID,
            productName = "USB JTAG/serial debug unit",
            isRomJtagSerial = true,
            isEspressif = true,
            hasPermission = true,
        )

        val onlyUnsupported = UiState(usbReaders = listOf(unsupported))
        assertFalse(onlyUnsupported.usbConnected)
        assertNull(onlyUnsupported.activeUsbReader)
        assertFalse(unsupported.isSupported)
        assertNull(unsupported.supportedModelName)

        val withSupported = UiState(
            usbReaders = listOf(x4Rom, x4Tiny, unsupported),
            selectedUsbDeviceName = x4Tiny.deviceName,
        )
        assertTrue(withSupported.usbConnected)
        assertEquals(2, withSupported.supportedUsbReaders.size)
        assertEquals(x4Tiny.deviceName, withSupported.activeUsbReader?.deviceName)
        assertTrue(x4Tiny.displayTitle.contains("ESP32-S3 / C3"))
        assertTrue(x4Rom.subtitle.contains("bootloader ready"))
        val c3Named = x4Tiny.copy(productName = "ESP32-C3 USB Serial")
        assertEquals(EspChip.ESP32_C3, c3Named.hintedChip)
    }

    @Test
    fun `parseUsbPairLine parses valid v2 offer and rejects invalid or log lines`() {
        val parsed = AndroidUsbCdcTransport.parseUsbPairLine(
            """USB_PAIR:{"ble_addr":"aa:bb:cc:dd:ee:ff","device_id":"112233445566","name":"My X4 Pro","protocol_version":2}"""
        )
        assertEquals("AA:BB:CC:DD:EE:FF", parsed?.bleAddress)
        assertEquals("112233445566", parsed?.deviceId)
        assertEquals("My X4 Pro", parsed?.name)
        assertEquals(2, parsed?.protocolVersion)

        assertNull(AndroidUsbCdcTransport.parseUsbPairLine("[BLE] advertising as Bluecarrel"))
        assertNull(
            AndroidUsbCdcTransport.parseUsbPairLine(
                """USB_PAIR:{"ble_addr":"not-a-mac","device_id":"1122","name":"X4","protocol_version":2}"""
            )
        )
        assertNull(
            AndroidUsbCdcTransport.parseUsbPairLine(
                """USB_PAIR:{"ble_addr":"AA:BB:CC:DD:EE:FF","device_id":"1122","name":"X4","protocol_version":1}"""
            )
        )
    }
}
