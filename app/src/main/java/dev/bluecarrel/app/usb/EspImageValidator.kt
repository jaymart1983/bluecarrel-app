package dev.bluecarrel.app.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A contiguous flash write operation: write [data] starting at flash [offset]. */
data class FlashSegment(
    val offset: Int,
    val data: ByteArray,
    val label: String,
)

enum class EspImageKind {
    /** Merged bootloader + partition table + otadata + app0 image flashed at 0x0. */
    FULL_IMAGE,

    /** Application-only image flashed at 0x10000 after clearing otadata at 0xE000. */
    APP_ONLY,
}

/** Validated ESP32-S3 firmware image and its exact flash plan. */
data class ValidatedEspImage(
    val kind: EspImageKind,
    val segments: List<FlashSegment>,
    val totalBytes: Int,
)

/**
 * Validates ESP32-S3 firmware images before anything touches the reader's flash,
 * and parses release `SHA256SUMS` files to locate the `-full.bin` image.
 */
object EspImageValidator {

    const val ESP_IMAGE_MAGIC = 0xE9
    const val ESP32_S3_CHIP_ID = 9
    const val PARTITION_TABLE_OFFSET = 0x8000
    const val OTADATA_OFFSET = 0xE000
    const val OTADATA_SIZE = 0x2000
    const val APP0_OFFSET = 0x10000
    const val APP_DESC_OFFSET_IN_APP = 0x20
    const val APP_DESC_MAGIC = 0xABCD5432.toInt()
    const val MAX_FULL_IMAGE_BYTES = 16 * 1024 * 1024
    const val MAX_APP_IMAGE_BYTES = 0x640000 // 6.25 MB app0 partition in partitions.csv

    /**
     * Inspects [bytes] and returns a [ValidatedEspImage] with the exact segments to
     * flash, or throws [IllegalArgumentException] explaining why the file is rejected.
     *
     * Accepts:
     * - Full merged ESP32-S3 image (`*-full.bin` or 16 MB stock backup): flashed at `0x0`.
     * - App-only ESP32-S3 image (`*.bin`): clears `otadata` (`0xE000`, 8 KB of `0xFF`) so
     *   the bootloader selects `app0` even after previous OTA updates, then flashes at `0x10000`.
     */
    fun validate(bytes: ByteArray): ValidatedEspImage {
        if (bytes.size < 0x100) {
            throw IllegalArgumentException("File is too small (${bytes.size} bytes) to be an ESP32-S3 firmware image")
        }
        if (bytes.size > MAX_FULL_IMAGE_BYTES) {
            throw IllegalArgumentException("File is larger than 16 MB (${bytes.size} bytes)")
        }
        val firstMagic = bytes[0].toInt() and 0xFF
        if (firstMagic != ESP_IMAGE_MAGIC) {
            throw IllegalArgumentException(
                "Not a valid ESP firmware image (expected 0xE9 header, got 0x%02X)".format(firstMagic)
            )
        }
        val chipId = u16Le(bytes, 12)
        if (chipId != ESP32_S3_CHIP_ID) {
            throw IllegalArgumentException(
                "Firmware is not for ESP32-S3 (chip_id=$chipId, expected $ESP32_S3_CHIP_ID for X4 Pro)"
            )
        }

        val hasPartitionTable = bytes.size > PARTITION_TABLE_OFFSET + 2 &&
            (bytes[PARTITION_TABLE_OFFSET].toInt() and 0xFF) == 0xAA &&
            (bytes[PARTITION_TABLE_OFFSET + 1].toInt() and 0xFF) == 0x50

        if (hasPartitionTable) {
            if (bytes.size <= APP0_OFFSET + APP_DESC_OFFSET_IN_APP + 4) {
                throw IllegalArgumentException("Full firmware image appears truncated before app partition")
            }
            // Merged Bluecarrel full images place app0 at 0x10000; stock backups may place
            // their app partition elsewhere (leaving 0x10000 erased 0xFF). Validate when present.
            val appMagic = bytes[APP0_OFFSET].toInt() and 0xFF
            if (appMagic == ESP_IMAGE_MAGIC) {
                val appChipId = u16Le(bytes, APP0_OFFSET + 12)
                if (appChipId != ESP32_S3_CHIP_ID) {
                    throw IllegalArgumentException(
                        "App inside full image is not for ESP32-S3 (chip_id=$appChipId)"
                    )
                }
            } else if (appMagic != 0xFF) {
                throw IllegalArgumentException(
                    "Full image has an unexpected byte at 0x10000 (got 0x%02X)".format(appMagic)
                )
            }
            val seg = FlashSegment(offset = 0x0, data = bytes, label = "full image")
            return ValidatedEspImage(
                kind = EspImageKind.FULL_IMAGE,
                segments = listOf(seg),
                totalBytes = bytes.size,
            )
        }

        // App-only image: verify ESP-IDF app descriptor magic at offset 0x20.
        val appDescMagic = i32Le(bytes, APP_DESC_OFFSET_IN_APP)
        if (appDescMagic != APP_DESC_MAGIC) {
            throw IllegalArgumentException(
                "Unrecognized ESP32-S3 image: neither a full image (no partition table at 0x8000) " +
                    "nor an app image (missing app descriptor at 0x20)"
            )
        }
        if (bytes.size > MAX_APP_IMAGE_BYTES) {
            throw IllegalArgumentException("App image exceeds the 6.25 MB app0 partition (${bytes.size} bytes)")
        }

        val blankOta = ByteArray(OTADATA_SIZE) { 0xFF.toByte() }
        val segments = listOf(
            FlashSegment(offset = OTADATA_OFFSET, data = blankOta, label = "otadata"),
            FlashSegment(offset = APP0_OFFSET, data = bytes, label = "app0"),
        )
        return ValidatedEspImage(
            kind = EspImageKind.APP_ONLY,
            segments = segments,
            totalBytes = blankOta.size + bytes.size,
        )
    }

    /**
     * Parses a `SHA256SUMS` document (`<64-hex>  <filename>`) and finds the `-full.bin`
     * asset matching [version] (or the sole `-full.bin` entry if present).
     */
    fun findFullImageInSums(sumsText: String, version: String): Pair<String, String>? {
        val entries = mutableListOf<Pair<String, String>>()
        val lineRe = Regex("^([0-9a-fA-F]{64})\\s+\\*?([A-Za-z0-9._-]+)$")
        for (rawLine in sumsText.lineSequence()) {
            val m = lineRe.matchEntire(rawLine.trim()) ?: continue
            val sha = m.groupValues[1].lowercase()
            val name = m.groupValues[2]
            if (name.endsWith("-full.bin")) {
                entries += name to sha
            }
        }
        return entries.firstOrNull { (name, _) -> name.contains(version) }
            ?: entries.singleOrNull()
    }

    private fun u16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun i32Le(buf: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
