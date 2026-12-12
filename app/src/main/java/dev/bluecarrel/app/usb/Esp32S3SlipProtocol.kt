package dev.bluecarrel.app.usb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.math.max

/**
 * Low-level serial transport abstraction over a USB CDC-ACM device.
 *
 * Kept platform-independent so [Esp32S3SlipProtocol] can be exhaustively tested
 * on the JVM against a simulated ESP32-S3 ROM bootloader.
 */
interface UsbSerialTransport : Closeable {
    val isUsbJtagSerial: Boolean
    fun write(data: ByteArray, timeoutMs: Int)
    fun read(maxBytes: Int, timeoutMs: Int): ByteArray
    fun drainInput(maxWaitMs: Int = 50)
    fun setDtrRts(dtr: Boolean, rts: Boolean)
    fun setBaudRate(baud: Int)
    fun sleepMs(ms: Long)
}

enum class UsbFlashPhase {
    DOWNLOADING,
    CONNECTING,
    ERASING,
    FLASHING,
    VERIFYING,
    REBOOTING,
}

data class UsbFlashProgress(
    val phase: UsbFlashPhase,
    val detail: String,
    val percent: Int = 0,
    val kbps: Int = 0,
)

/** Supported Espressif MCU targets for Android USB-C ROM bootloader flashing. */
enum class EspChip(
    /** Canonical lowercase MCU id used in `firmware.json` and BLE `about` (`"esp32s3"`, `"esp32c3"`). */
    val mcuId: String,
    /** Human-readable chip name for UI and errors. */
    val displayName: String,
    /** 16-bit `chip_id` stored at byte offset 12 of ESP-IDF `0xE9` firmware headers. */
    val imageChipId: Int,
    /** `UARTDEV_BUF_NO` ROM address reporting which serial peripheral is active. */
    val uartDevBufNoAddr: Int,
    /** Value of `UARTDEV_BUF_NO` when connected over built-in USB-Serial/JTAG. */
    val uartDevBufNoUsbJtagSerial: Int,
    val rtcCntlWdtConfig0Reg: Int,
    val rtcCntlWdtWprotectReg: Int,
    val rtcCntlSwdConfReg: Int,
    val rtcCntlSwdWprotectReg: Int,
    val rtcCntlOption1Reg: Int,
) {
    ESP32_S3(
        mcuId = "esp32s3",
        displayName = "ESP32-S3",
        imageChipId = 9,
        uartDevBufNoAddr = 0x3FCEF14C,
        uartDevBufNoUsbJtagSerial = 4,
        rtcCntlWdtConfig0Reg = 0x60008000 + 0x0098,
        rtcCntlWdtWprotectReg = 0x60008000 + 0x00B0,
        rtcCntlSwdConfReg = 0x60008000 + 0x00B4,
        rtcCntlSwdWprotectReg = 0x60008000 + 0x00B8,
        rtcCntlOption1Reg = 0x6000812C,
    ),
    ESP32_C3(
        mcuId = "esp32c3",
        displayName = "ESP32-C3",
        imageChipId = 5,
        uartDevBufNoAddr = 0x3FCDF064,
        uartDevBufNoUsbJtagSerial = 3,
        rtcCntlWdtConfig0Reg = 0x60008000 + 0x0090,
        rtcCntlWdtWprotectReg = 0x60008000 + 0x00A8,
        rtcCntlSwdConfReg = 0x60008000 + 0x00AC,
        rtcCntlSwdWprotectReg = 0x60008000 + 0x00B0,
        rtcCntlOption1Reg = 0x60008128,
    );

    companion object {
        /** Maps the 32-bit ROM `READ_REG(0x40001000)` magic value to a supported [EspChip]. */
        fun fromRomMagic(magic: Int): EspChip? = when (magic) {
            Esp32S3SlipProtocol.ESP32_S3_MAGIC -> ESP32_S3
            Esp32S3SlipProtocol.ESP32_C3_MAGIC_ECO1,
            Esp32S3SlipProtocol.ESP32_C3_MAGIC_ECO3 -> ESP32_C3
            else -> null
        }

        /** Maps an ESP-IDF image header `chip_id` (offset 12, uint16 LE) to a supported [EspChip]. */
        fun fromImageChipId(chipId: Int): EspChip? = entries.firstOrNull { it.imageChipId == chipId }

        /** Maps a string MCU identifier (`"esp32s3"`, `"esp32-s3"`, `"esp32c3"`, `"esp32-c3"`) to [EspChip]. */
        fun fromMcuId(raw: String?): EspChip? {
            val norm = raw?.trim()?.lowercase()?.replace("-", "")?.replace("_", "") ?: return null
            return when (norm) {
                "esp32s3" -> ESP32_S3
                "esp32c3" -> ESP32_C3
                else -> null
            }
        }
    }
}

/**
 * Pure-Kotlin ESP32-S3 / ESP32-C3 ROM bootloader flasher speaking Espressif's SLIP protocol.
 *
 * Matches upstream `esptool` v4.8.1 (`ESP32S3ROM` and `ESP32C3ROM` without a stub binary):
 * - Enters ROM download mode via `USBJTAGSerialReset` DTR/RTS sequence + `SYNC`.
 * - Auto-detects the chip via `CHIP_DETECT_MAGIC_REG_ADDR (0x40001000)`:
 *   `0x00000009` = ESP32-S3, `0x6921506F` / `0x1B31506F` = ESP32-C3, and verifies
 *   an optional [expectedChip] before touching flash.
 * - Disables RTC WDT and enables SWD auto-feed using the detected chip's exact registers
 *   when connected over USB-JTAG/Serial so the watchdog cannot reset the chip mid-flash.
 * - Attaches SPI flash (`SPI_ATTACH`) and configures flash parameters (`SPI_SET_PARAMS`).
 * - Flashes each segment compressed (`FLASH_DEFL_BEGIN` / `FLASH_DEFL_DATA`, 1024-byte
 *   ROM blocks, zlib deflate) and verifies the written bytes with `SPI_FLASH_MD5`.
 * - Clears the chip's `RTC_CNTL_OPTION1_REG` force-download bit and hard-resets via RTS.
 */
class Esp32S3SlipProtocol(
    private val transport: UsbSerialTransport,
) {
    open class FlashException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** Thrown before erasing flash when the attached USB chip does not match the selected firmware's MCU. */
    class ChipMismatchException(
        val detected: EspChip,
        val expected: EspChip,
        message: String,
    ) : FlashException(message)

    private val rxBuf = ByteArrayOutputStream()

    /** Chip identified by `READ_REG(0x40001000)` during [connectAndPrepare]. */
    var detectedChip: EspChip? = null
        private set

    /**
     * Syncs with the ESP32-S3 / ESP32-C3 ROM bootloader, validates chip identity (and optional
     * [expectedChip]), disables USB-JTAG watchdogs, and configures SPI flash.
     */
    fun connectAndPrepare(
        flashSizeBytes: Int = DEFAULT_FLASH_SIZE_BYTES,
        expectedChip: EspChip? = null,
        onStatus: (UsbFlashProgress) -> Unit = {},
    ): EspChip {
        onStatus(UsbFlashProgress(UsbFlashPhase.CONNECTING, "Entering ESP32 bootloader…"))
        var synced = false
        for (attempt in 1..2) {
            if (transport.isUsbJtagSerial) {
                usbJtagSerialReset()
            } else {
                classicAutoReset()
            }
            transport.drainInput(100)
            rxBuf.reset()
            if (trySync(attempts = 8)) {
                synced = true
                break
            }
            if (attempt == 1) {
                transport.sleepMs(250)
            }
        }
        if (!synced) {
            throw FlashException(
                "Could not sync with the ESP32 bootloader. Make sure the reader is awake " +
                    "and connected with a USB-C data cable."
            )
        }

        onStatus(UsbFlashProgress(UsbFlashPhase.CONNECTING, "Checking chip identity…"))
        val chipMagic = readReg(CHIP_DETECT_MAGIC_REG_ADDR)
        val chip = EspChip.fromRomMagic(chipMagic)
            ?: throw FlashException(
                "Unsupported chip (magic=0x%08X). Supported chips: ESP32-S3 and ESP32-C3."
                    .format(chipMagic)
            )
        detectedChip = chip

        if (expectedChip != null && chip != expectedChip) {
            throw ChipMismatchException(
                detected = chip,
                expected = expectedChip,
                message = "Chip mismatch: attached USB reader is ${chip.displayName}, " +
                    "but the selected firmware is for ${expectedChip.displayName}. " +
                    "Select a matching reader model and try again.",
            )
        }

        onStatus(UsbFlashProgress(UsbFlashPhase.CONNECTING, "Connected to ${chip.displayName}…"))
        disableWatchdogsIfUsbJtag(chip)
        spiAttach()
        spiSetParams(flashSizeBytes)
        return chip
    }

    /**
     * Flashes all [segments] compressed, verifies each segment via ROM `SPI_FLASH_MD5`,
     * and hard-resets the reader into the new firmware.
     */
    fun flashAndReboot(
        segments: List<FlashSegment>,
        onProgress: (UsbFlashProgress) -> Unit = {},
    ) {
        val totalUncompressed = segments.sumOf { it.data.size.toLong() }.coerceAtLeast(1L)
        var completedUncompressed = 0L

        for (seg in segments) {
            flashSegmentCompressed(
                segment = seg,
                completedBefore = completedUncompressed,
                totalUncompressed = totalUncompressed,
                onProgress = onProgress,
            )
            completedUncompressed += seg.data.size.toLong()
        }

        onProgress(UsbFlashProgress(UsbFlashPhase.REBOOTING, "Rebooting reader…", percent = 100))
        hardReset()
    }

    internal fun flashSegmentCompressed(
        segment: FlashSegment,
        completedBefore: Long,
        totalUncompressed: Long,
        onProgress: (UsbFlashProgress) -> Unit,
    ) {
        val raw = segment.data
        val compressed = zlibCompress(raw)
        val blockSize = ROM_FLASH_WRITE_SIZE
        val numBlocks = (compressed.size + blockSize - 1) / blockSize
        val eraseBlocks = (raw.size + blockSize - 1) / blockSize
        val writeSize = eraseBlocks * blockSize

        val eraseTimeoutMs = max(15_000, ((writeSize.toLong() * 30_000L) / (1024L * 1024L)).toInt() + 10_000)
        val beginPercent = ((completedBefore * 100L) / totalUncompressed).toInt().coerceIn(0, 99)
        onProgress(
            UsbFlashProgress(
                phase = UsbFlashPhase.ERASING,
                detail = "Erasing flash for ${segment.label}…",
                percent = beginPercent,
            )
        )

        // ESP32-S3 ROM SUPPORTS_ENCRYPTED_FLASH=True: 5th uint32 (0 = unencrypted) is required.
        val beginParams = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(writeSize)
            .putInt(numBlocks)
            .putInt(blockSize)
            .putInt(segment.offset)
            .putInt(0)
            .array()
        checkCommand("enter compressed flash mode", OP_FLASH_DEFL_BEGIN, beginParams, timeoutMs = eraseTimeoutMs)

        val startedAt = System.currentTimeMillis()
        var lastReportedBlock = -1
        for (seq in 0 until numBlocks) {
            val from = seq * blockSize
            val to = minOf(from + blockSize, compressed.size)
            val chunk = compressed.copyOfRange(from, to)
            val payload = ByteBuffer.allocate(16 + chunk.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(chunk.size)
                .putInt(seq)
                .putInt(0)
                .putInt(0)
                .put(chunk)
                .array()
            val csum = checksum(chunk)

            var lastErr: Exception? = null
            for (attempt in 1..WRITE_BLOCK_ATTEMPTS) {
                try {
                    checkCommand(
                        "write compressed block $seq/$numBlocks",
                        OP_FLASH_DEFL_DATA,
                        payload,
                        checksum = csum,
                        timeoutMs = DEFAULT_TIMEOUT_MS,
                    )
                    lastErr = null
                    break
                } catch (e: Exception) {
                    lastErr = e
                    if (attempt < WRITE_BLOCK_ATTEMPTS) {
                        transport.drainInput(30)
                        rxBuf.reset()
                    }
                }
            }
            if (lastErr != null) {
                throw FlashException("Flash write failed at block $seq/$numBlocks: ${lastErr.message}", lastErr)
            }

            if (seq == numBlocks - 1 || seq - lastReportedBlock >= 16) {
                lastReportedBlock = seq
                val segDone = (raw.size.toLong() * (seq + 1L)) / numBlocks.toLong()
                val overallDone = completedBefore + segDone
                val pct = ((overallDone * 100L) / totalUncompressed).toInt().coerceIn(0, 99)
                val elapsedMs = System.currentTimeMillis() - startedAt
                val kbps = if (elapsedMs > 200) ((segDone * 1000L) / elapsedMs / 1024L).toInt() else 0
                onProgress(
                    UsbFlashProgress(
                        phase = UsbFlashPhase.FLASHING,
                        detail = "Flashing ${segment.label}…",
                        percent = pct,
                        kbps = kbps,
                    )
                )
            }
        }

        // Note: on ESP32-S3 ROM (non-stub), do NOT send FLASH_DEFL_END(1) before SPI_FLASH_MD5,
        // because ROM exits the bootloader on FLASH_DEFL_END. Verify MD5 while still in ROM.
        val verifyPct = (((completedBefore + raw.size) * 100L) / totalUncompressed).toInt().coerceIn(0, 99)
        onProgress(
            UsbFlashProgress(
                phase = UsbFlashPhase.VERIFYING,
                detail = "Verifying ${segment.label}…",
                percent = verifyPct,
            )
        )
        val expectedMd5 = md5Hex(raw)
        val actualMd5 = flashMd5(segment.offset, raw.size)
        if (!actualMd5.equals(expectedMd5, ignoreCase = true)) {
            throw FlashException(
                "Flash verification failed for ${segment.label} at 0x%X (expected MD5 $expectedMd5, got $actualMd5)"
                    .format(segment.offset)
            )
        }
    }

    internal fun usbJtagSerialReset() {
        // Exact esptool USBJTAGSerialReset sequence for ESP32-S3 USB-Serial/JTAG.
        transport.setDtrRts(dtr = false, rts = false)
        transport.sleepMs(100)
        transport.setDtrRts(dtr = true, rts = false)
        transport.sleepMs(100)
        transport.setDtrRts(dtr = false, rts = true)
        transport.sleepMs(100)
        transport.setDtrRts(dtr = false, rts = false)
        transport.sleepMs(100)
    }

    private fun classicAutoReset() {
        transport.setDtrRts(dtr = false, rts = true)
        transport.sleepMs(100)
        transport.setDtrRts(dtr = true, rts = false)
        transport.sleepMs(50)
        transport.setDtrRts(dtr = false, rts = false)
        transport.sleepMs(50)
    }

    internal fun trySync(attempts: Int = 8): Boolean {
        val syncData = ByteArray(36)
        syncData[0] = 0x07
        syncData[1] = 0x07
        syncData[2] = 0x12
        syncData[3] = 0x20
        for (i in 4 until 36) syncData[i] = 0x55

        for (i in 0 until attempts) {
            try {
                sendCommand(OP_SYNC, syncData, checksum = 0)
                val reply = readResponse(expectedOp = OP_SYNC, timeoutMs = 400)
                if (reply.statusOk) {
                    // ESP ROM sends 7 extra sync packets; drain them cleanly.
                    repeat(7) {
                        runCatching { readResponse(expectedOp = OP_SYNC, timeoutMs = 60) }
                    }
                    transport.drainInput(40)
                    rxBuf.reset()
                    return true
                }
            } catch (_: Exception) {
                // Retry next sync pulse.
            }
            transport.sleepMs(50)
        }
        return false
    }

    internal fun readReg(addr: Int): Int {
        val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(addr).array()
        sendCommand(OP_READ_REG, payload, checksum = 0)
        val resp = readResponse(expectedOp = OP_READ_REG, timeoutMs = DEFAULT_TIMEOUT_MS)
        if (!resp.statusOk) {
            throw FlashException("Failed to read register 0x%08X (status=%d, err=%d)".format(addr, resp.status, resp.error))
        }
        return resp.value
    }

    internal fun writeReg(addr: Int, value: Int, mask: Int = -1, delayUs: Int = 0) {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(addr)
            .putInt(value)
            .putInt(mask)
            .putInt(delayUs)
            .array()
        checkCommand("write register 0x%08X".format(addr), OP_WRITE_REG, payload)
    }

    internal fun disableWatchdogsIfUsbJtag(chip: EspChip = detectedChip ?: EspChip.ESP32_S3) {
        val uartNo = readReg(chip.uartDevBufNoAddr) and 0xFF
        if (uartNo != chip.uartDevBufNoUsbJtagSerial) return
        // Disable RTC WDT
        writeReg(chip.rtcCntlWdtWprotectReg, RTC_CNTL_WDT_WKEY)
        writeReg(chip.rtcCntlWdtConfig0Reg, 0)
        writeReg(chip.rtcCntlWdtWprotectReg, 0)
        // Enable SWD auto-feed
        writeReg(chip.rtcCntlSwdWprotectReg, RTC_CNTL_SWD_WKEY)
        val swdConf = readReg(chip.rtcCntlSwdConfReg)
        writeReg(chip.rtcCntlSwdConfReg, swdConf or RTC_CNTL_SWD_AUTO_FEED_EN)
        writeReg(chip.rtcCntlSwdWprotectReg, 0)
    }

    internal fun spiAttach() {
        // ESP32-S3 and ESP32-C3 ROM take 8 bytes: uint32 hspi_arg (0) + 4 reserved bytes (0).
        checkCommand("attach SPI flash", OP_SPI_ATTACH, ByteArray(8))
    }

    internal fun spiSetParams(totalSizeBytes: Int) {
        val params = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)                 // fl_id
            .putInt(totalSizeBytes)    // total_size (16 MB)
            .putInt(64 * 1024)         // block_size
            .putInt(4 * 1024)          // sector_size
            .putInt(256)               // page_size
            .putInt(0xFFFF)            // status_mask
            .array()
        checkCommand("configure SPI flash parameters", OP_SPI_SET_PARAMS, params)
    }

    internal fun flashMd5(addr: Int, size: Int): String {
        val timeoutMs = max(10_000, ((size.toLong() * 8_000L) / (1024L * 1024L)).toInt() + 5_000)
        val params = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(addr)
            .putInt(size)
            .putInt(0)
            .putInt(0)
            .array()
        val body = checkCommand("verify flash MD5", OP_SPI_FLASH_MD5, params, timeoutMs = timeoutMs)
        return when (body.size) {
            32 -> String(body, Charsets.US_ASCII).lowercase()
            16 -> body.joinToString("") { "%02x".format(it) }
            else -> throw FlashException("Unexpected SPI_FLASH_MD5 response size: ${body.size} bytes")
        }
    }

    internal fun hardReset() {
        val chip = detectedChip ?: EspChip.ESP32_S3
        // Clear force-download boot bit (workaround for arduino-esp32#6762).
        runCatching {
            writeReg(chip.rtcCntlOption1Reg, 0, mask = RTC_CNTL_FORCE_DOWNLOAD_BOOT_MASK)
        }
        // Pulse RTS (EN->LOW) to hard-reset out of ROM bootloader into the new firmware.
        transport.setDtrRts(dtr = false, rts = true)
        transport.sleepMs(200)
        transport.setDtrRts(dtr = false, rts = false)
        transport.sleepMs(200)
    }

    private data class CommandResponse(
        val op: Int,
        val value: Int,
        val body: ByteArray,
        val status: Int,
        val error: Int,
    ) {
        val statusOk: Boolean get() = status == 0
    }

    private fun checkCommand(
        desc: String,
        op: Int,
        data: ByteArray,
        checksum: Int = 0,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): ByteArray {
        sendCommand(op, data, checksum)
        val resp = readResponse(expectedOp = op, timeoutMs = timeoutMs)
        if (!resp.statusOk) {
            throw FlashException("Failed to $desc (ESP ROM status=${resp.status}, error=0x%02X)".format(resp.error))
        }
        return resp.body
    }

    private fun sendCommand(op: Int, data: ByteArray, checksum: Int) {
        val packet = ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x00) // direction: request
            .put(op.toByte())
            .putShort(data.size.toShort())
            .putInt(checksum)
            .put(data)
            .array()
        val framed = slipEncode(packet)
        transport.write(framed, timeoutMs = DEFAULT_TIMEOUT_MS)
    }

    private fun readResponse(expectedOp: Int, timeoutMs: Int): CommandResponse {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining <= 0) {
                val chipName = detectedChip?.displayName ?: "ESP32"
                throw FlashException("Timed out waiting for $chipName response to op 0x%02X".format(expectedOp))
            }
            val frame = readSlipFrame(remaining)
            if (frame.size < 8) continue
            val direction = frame[0].toInt() and 0xFF
            val op = frame[1].toInt() and 0xFF
            if (direction != 0x01 || op != expectedOp) continue

            val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
            val dataLen = bb.getShort(2).toInt() and 0xFFFF
            val value = bb.getInt(4)
            val payloadEnd = minOf(8 + dataLen, frame.size)
            val payload = frame.copyOfRange(8, payloadEnd)

            // ESP32-S3 and ESP32-C3 ROM append 4 status bytes [status, error, 0, 0] to every response payload.
            if (payload.size < ROM_STATUS_BYTES) {
                throw FlashException("Truncated ROM response for op 0x%02X (${payload.size} bytes)".format(op))
            }
            val statusStart = payload.size - ROM_STATUS_BYTES
            val status = payload[statusStart].toInt() and 0xFF
            val error = payload[statusStart + 1].toInt() and 0xFF
            val body = payload.copyOfRange(0, statusStart)
            return CommandResponse(op = op, value = value, body = body, status = status, error = error)
        }
    }

    private fun readSlipFrame(timeoutMs: Int): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            extractSlipFrame()?.let { return it }
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining <= 0) {
                val chipName = detectedChip?.displayName ?: "ESP32"
                throw FlashException("Timed out reading SLIP frame from $chipName")
            }
            val chunk = transport.read(maxBytes = 4096, timeoutMs = minOf(remaining, 250))
            if (chunk.isNotEmpty()) {
                rxBuf.write(chunk)
            }
        }
    }

    /**
     * Pulls one complete SLIP frame (`0xC0 ... 0xC0`) from [rxBuf], keeping any
     * trailing bytes for the next call.
     */
    private fun extractSlipFrame(): ByteArray? {
        val all = rxBuf.toByteArray()
        if (all.isEmpty()) return null

        var start = -1
        for (i in all.indices) {
            if ((all[i].toInt() and 0xFF) == SLIP_END) {
                start = i
                break
            }
        }
        if (start < 0) {
            // Discard non-SLIP boot banner noise before first 0xC0.
            rxBuf.reset()
            return null
        }

        // Skip consecutive leading 0xC0 delimiters.
        while (start + 1 < all.size && (all[start + 1].toInt() and 0xFF) == SLIP_END) {
            start++
        }

        var end = -1
        for (i in (start + 1) until all.size) {
            if ((all[i].toInt() and 0xFF) == SLIP_END) {
                end = i
                break
            }
        }
        if (end < 0) {
            // Incomplete frame; compact buffer to start at the opening 0xC0.
            if (start > 0) {
                rxBuf.reset()
                rxBuf.write(all, start, all.size - start)
            }
            return null
        }

        val rawInner = all.copyOfRange(start + 1, end)
        rxBuf.reset()
        if (end + 1 < all.size) {
            rxBuf.write(all, end + 1, all.size - (end + 1))
        }
        return slipDecode(rawInner)
    }

    companion object {
        const val SLIP_END = 0xC0
        const val SLIP_ESC = 0xDB
        const val SLIP_ESC_END = 0xDC
        const val SLIP_ESC_ESC = 0xDD

        const val OP_SYNC = 0x08
        const val OP_WRITE_REG = 0x09
        const val OP_READ_REG = 0x0A
        const val OP_SPI_SET_PARAMS = 0x0B
        const val OP_SPI_ATTACH = 0x0D
        const val OP_FLASH_DEFL_BEGIN = 0x10
        const val OP_FLASH_DEFL_DATA = 0x11
        const val OP_FLASH_DEFL_END = 0x12
        const val OP_SPI_FLASH_MD5 = 0x13

        const val CHIP_DETECT_MAGIC_REG_ADDR = 0x40001000
        const val ESP32_S3_MAGIC = 0x00000009
        const val ESP32_C3_MAGIC_ECO1 = 0x6921506F
        const val ESP32_C3_MAGIC_ECO3 = 0x1B31506F

        // ESP32-S3 ROM/RTC registers (kept for backwards compatibility with existing callers/tests)
        const val UARTDEV_BUF_NO = 0x3FCEF14C
        const val UARTDEV_BUF_NO_USB_JTAG_SERIAL = 4

        // ESP32-C3 ROM/RTC registers
        const val ESP32_C3_UARTDEV_BUF_NO = 0x3FCDF064
        const val ESP32_C3_UARTDEV_BUF_NO_USB_JTAG_SERIAL = 3

        const val RTCCNTL_BASE_REG = 0x60008000
        const val RTC_CNTL_WDTCONFIG0_REG = RTCCNTL_BASE_REG + 0x0098
        const val RTC_CNTL_WDTWPROTECT_REG = RTCCNTL_BASE_REG + 0x00B0
        const val RTC_CNTL_WDT_WKEY = 0x50D83AA1
        const val RTC_CNTL_SWD_CONF_REG = RTCCNTL_BASE_REG + 0x00B4
        const val RTC_CNTL_SWD_AUTO_FEED_EN = 1 shl 31
        const val RTC_CNTL_SWD_WPROTECT_REG = RTCCNTL_BASE_REG + 0x00B8
        const val RTC_CNTL_SWD_WKEY = 0x8F1D312A.toInt()
        const val RTC_CNTL_OPTION1_REG = 0x6000812C
        const val RTC_CNTL_FORCE_DOWNLOAD_BOOT_MASK = 0x1

        const val ESP32_C3_RTC_CNTL_WDTCONFIG0_REG = RTCCNTL_BASE_REG + 0x0090
        const val ESP32_C3_RTC_CNTL_WDTWPROTECT_REG = RTCCNTL_BASE_REG + 0x00A8
        const val ESP32_C3_RTC_CNTL_SWD_CONF_REG = RTCCNTL_BASE_REG + 0x00AC
        const val ESP32_C3_RTC_CNTL_SWD_WPROTECT_REG = RTCCNTL_BASE_REG + 0x00B0
        const val ESP32_C3_RTC_CNTL_OPTION1_REG = 0x60008128

        const val ROM_FLASH_WRITE_SIZE = 0x400
        const val ROM_STATUS_BYTES = 4
        const val DEFAULT_FLASH_SIZE_BYTES = 16 * 1024 * 1024
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val WRITE_BLOCK_ATTEMPTS = 3

        fun slipEncode(payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 16)
            out.write(SLIP_END)
            for (b in payload) {
                when (b.toInt() and 0xFF) {
                    SLIP_END -> {
                        out.write(SLIP_ESC)
                        out.write(SLIP_ESC_END)
                    }
                    SLIP_ESC -> {
                        out.write(SLIP_ESC)
                        out.write(SLIP_ESC_ESC)
                    }
                    else -> out.write(b.toInt() and 0xFF)
                }
            }
            out.write(SLIP_END)
            return out.toByteArray()
        }

        fun slipDecode(inner: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(inner.size)
            var i = 0
            while (i < inner.size) {
                val b = inner[i].toInt() and 0xFF
                if (b == SLIP_ESC && i + 1 < inner.size) {
                    val next = inner[++i].toInt() and 0xFF
                    when (next) {
                        SLIP_ESC_END -> out.write(SLIP_END)
                        SLIP_ESC_ESC -> out.write(SLIP_ESC)
                        else -> throw FlashException("Invalid SLIP escape sequence: 0xDB 0x%02X".format(next))
                    }
                } else {
                    out.write(b)
                }
                i++
            }
            return out.toByteArray()
        }

        fun checksum(data: ByteArray): Int {
            var c = 0xEF
            for (b in data) {
                c = c xor (b.toInt() and 0xFF)
            }
            return c and 0xFF
        }

        fun zlibCompress(data: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(data.size / 2 + 128)
            val buf = ByteArray(16 * 1024)
            try {
                while (!deflater.finished()) {
                    val n = deflater.deflate(buf)
                    if (n > 0) out.write(buf, 0, n)
                }
            } finally {
                deflater.end()
            }
            return out.toByteArray()
        }

        fun md5Hex(data: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }
    }
}
