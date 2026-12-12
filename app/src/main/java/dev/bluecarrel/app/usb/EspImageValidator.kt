package dev.bluecarrel.app.usb

import dev.bluecarrel.app.data.BoardCatalog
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

/** Validated ESP32-S3 / ESP32-C3 firmware image and its exact flash plan. */
data class ValidatedEspImage(
    val kind: EspImageKind,
    val segments: List<FlashSegment>,
    val totalBytes: Int,
    val chip: EspChip = EspChip.ESP32_S3,
)

/**
 * Validates ESP32-S3 and ESP32-C3 firmware images before anything touches the reader's flash,
 * and parses release `SHA256SUMS` files to locate board-specific `-full.bin` images.
 */
object EspImageValidator {

    const val ESP_IMAGE_MAGIC = 0xE9
    const val ESP32_S3_CHIP_ID = 9
    const val ESP32_C3_CHIP_ID = 5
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
     * flash and the detected [EspChip], or throws [IllegalArgumentException] explaining
     * why the file is rejected.
     *
     * Accepts both **ESP32-S3** (`chip_id = 9`) and **ESP32-C3** (`chip_id = 5`):
     * - Full merged image (`*-full.bin` or 16 MB stock backup): flashed at `0x0`
     *   (both ESP32-S3 and ESP32-C3 bootloaders reside at `0x0`).
     * - App-only image (`*.bin`): clears `otadata` (`0xE000`, 8 KB of `0xFF`) so
     *   the bootloader selects `app0` even after previous OTA updates, then flashes at `0x10000`.
     *
     * When [expectedChip] is non-null, rejects images compiled for a different MCU.
     */
    fun validate(bytes: ByteArray, expectedChip: EspChip? = null): ValidatedEspImage {
        if (bytes.size < 0x100) {
            throw IllegalArgumentException("File is too small (${bytes.size} bytes) to be an ESP32 firmware image")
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
        val imageChip = EspChip.fromImageChipId(chipId)
            ?: throw IllegalArgumentException(
                "Unsupported ESP chip in firmware image (chip_id=$chipId; supported: ESP32-S3=9, ESP32-C3=5)"
            )
        if (expectedChip != null && imageChip != expectedChip) {
            throw IllegalArgumentException(
                "Firmware is for ${imageChip.displayName} (chip_id=$chipId), expected ${expectedChip.displayName}"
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
                if (appChipId != imageChip.imageChipId) {
                    throw IllegalArgumentException(
                        "App inside full image is not for ${imageChip.displayName} (chip_id=$appChipId)"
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
                chip = imageChip,
            )
        }

        // App-only image: verify ESP-IDF app descriptor magic at offset 0x20.
        val appDescMagic = i32Le(bytes, APP_DESC_OFFSET_IN_APP)
        if (appDescMagic != APP_DESC_MAGIC) {
            throw IllegalArgumentException(
                "Unrecognized ${imageChip.displayName} image: neither a full image (no partition table at 0x8000) " +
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
            chip = imageChip,
        )
    }

    /**
     * Parses a `SHA256SUMS` document (`<64-hex>  <filename>`) and finds the `-full.bin`
     * asset matching [version] and optional [board] (or the sole `-full.bin` entry when
     * [board] is null or `"x4pro"` on a legacy single-board release).
     */
    fun findFullImageInSums(
        sumsText: String,
        version: String,
        board: String? = null,
    ): Pair<String, String>? {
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
        if (board.isNullOrBlank()) {
            return entries.firstOrNull { (name, _) -> name.contains(version) }
                ?: entries.singleOrNull()
        }
        val aliases = BoardCatalog.aliasesFor(board)
        fun matchesBoard(name: String): Boolean {
            val lower = name.lowercase()
            return aliases.any { alias ->
                lower.contains("-$alias-") || lower.startsWith("$alias-") || lower.contains("_${alias}_")
            }
        }
        entries.firstOrNull { (name, _) -> matchesBoard(name) && name.contains(version) }?.let { return it }
        entries.firstOrNull { (name, _) -> matchesBoard(name) }?.let { return it }
        return if (BoardCatalog.canonicalize(board) == BoardCatalog.DEFAULT_BOARD_ID) {
            entries.firstOrNull { (name, _) -> name.contains(version) } ?: entries.singleOrNull()
        } else {
            null
        }
    }

    /** Looks up an exact [filename] digest in a `SHA256SUMS` document. */
    fun findDigestInSums(sumsText: String, filename: String): String? {
        val lineRe = Regex("^([0-9a-fA-F]{64})\\s+\\*?([A-Za-z0-9._-]+)$")
        for (rawLine in sumsText.lineSequence()) {
            val m = lineRe.matchEntire(rawLine.trim()) ?: continue
            if (m.groupValues[2] == filename) return m.groupValues[1].lowercase()
        }
        return null
    }

    private fun u16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun i32Le(buf: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
