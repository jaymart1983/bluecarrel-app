package dev.bluecarrel.app.cast

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import dev.bluecarrel.app.data.DeviceThumb
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.math.roundToInt

/** Geometry produced by cropping system bars and aspect-fitting into the target e-ink canvas. */
data class AspectFitLayout(
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    val dstLeft: Int,
    val dstTop: Int,
    val dstWidth: Int,
    val dstHeight: Int,
    val targetWidth: Int,
    val targetHeight: Int,
)

/**
 * Pure frame geometry, aspect-fit cropping, and sharp white-clip 1-bit conversion for
 * Local Phone App Casting (Kindle / Kobo / Libby -> X4 Pro `480x800` 1-bit pages).
 *
 * Output bit layout matches the BCE1 `pagebook` and `DeviceThumb` BMP conventions byte-for-byte:
 * row-major, MSB-first, `1 = white`, `0 = black`, stride `(width + 7) / 8` (60 bytes for 480 px,
 * 48,000 bytes total for `480x800`).
 */
object PhoneCastFrameProcessor {

    const val TARGET_WIDTH = 480
    const val TARGET_HEIGHT = 800
    const val PACKED_BYTES_480X800 = (TARGET_WIDTH / 8) * TARGET_HEIGHT // 48,000 bytes
    const val WHITE_CLIP_THRESHOLD = 215

    /** Exact packed 1-bit byte length for a `[width] x [height]` frame (`((width + 7) / 8) * height`). */
    fun packedByteCount(width: Int = TARGET_WIDTH, height: Int = TARGET_HEIGHT): Int =
        ((width + 7) / 8) * height

    /**
     * Computes the crop rectangle (excluding top status bar and bottom navigation bar)
     * and the centered aspect-fit destination rectangle inside `[targetWidth] x [targetHeight]`.
     *
     * For a typical tall phone display (e.g. `1080x2102` after bar crop), this fits cleanly
     * into `411x800` centered at `x = 34` with crisp white side margins inside `480x800`.
     */
    fun computeAspectFit(
        srcWidth: Int,
        srcHeight: Int,
        topInsetPx: Int = 0,
        bottomInsetPx: Int = 0,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT,
    ): AspectFitLayout {
        val sw = srcWidth.coerceAtLeast(1)
        val sh = srcHeight.coerceAtLeast(1)
        val top = topInsetPx.coerceIn(0, (sh - 1).coerceAtLeast(0))
        val bottom = bottomInsetPx.coerceIn(0, (sh - top - 1).coerceAtLeast(0))
        val cropH = (sh - top - bottom).coerceAtLeast(1)
        val cropW = sw

        val scale = minOf(targetWidth.toDouble() / cropW.toDouble(), targetHeight.toDouble() / cropH.toDouble())
        val dstW = (cropW * scale).roundToInt().coerceIn(1, targetWidth)
        val dstH = (cropH * scale).roundToInt().coerceIn(1, targetHeight)
        val dstX = (targetWidth - dstW) / 2
        val dstY = (targetHeight - dstH) / 2

        return AspectFitLayout(
            cropLeft = 0,
            cropTop = top,
            cropWidth = cropW,
            cropHeight = cropH,
            dstLeft = dstX,
            dstTop = dstY,
            dstWidth = dstW,
            dstHeight = dstH,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
    }

    /** Integer Rec.601 luminance in `0..255` from a packed ARGB pixel. */
    fun lumaOfArgb(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (77 * r + 150 * g + 29 * b) shr 8
    }

    /**
     * Converts an ARGB buffer of `[width] x [height]` pixels into packed 1-bit monochrome
     * bytes using sharp white-clip thresholding (`luma >= [whiteClipThreshold]` -> `1` white,
     * `< threshold` -> `0` black), row-major, MSB-first.
     */
    fun thresholdArgbTo1Bit(
        argb: IntArray,
        width: Int = TARGET_WIDTH,
        height: Int = TARGET_HEIGHT,
        whiteClipThreshold: Int = WHITE_CLIP_THRESHOLD,
    ): ByteArray {
        require(argb.size >= width * height) { "ARGB buffer too small for ${width}x$height" }
        val stride = (width + 7) / 8
        val out = ByteArray(stride * height)
        for (y in 0 until height) {
            val rowOff = y * width
            val outRow = y * stride
            for (x in 0 until width) {
                if (lumaOfArgb(argb[rowOff + x]) >= whiteClipThreshold) {
                    val idx = outRow + (x shr 3)
                    out[idx] = (out[idx].toInt() or (0x80 ushr (x and 7))).toByte()
                }
            }
        }
        return out
    }

    /**
     * Pure JVM implementation of crop + centered aspect-fit onto a pure white canvas +
     * sharp white-clip 1-bit packing. Used by unit tests and fallback paths.
     */
    fun cropAspectFitAndThresholdArgb(
        srcArgb: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        topInsetPx: Int = 0,
        bottomInsetPx: Int = 0,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT,
        whiteClipThreshold: Int = WHITE_CLIP_THRESHOLD,
    ): ByteArray {
        require(srcArgb.size >= srcWidth * srcHeight) { "Source ARGB too small" }
        val layout = computeAspectFit(srcWidth, srcHeight, topInsetPx, bottomInsetPx, targetWidth, targetHeight)
        val canvas = IntArray(targetWidth * targetHeight) { 0xFFFFFFFF.toInt() }
        for (dy in 0 until layout.dstHeight) {
            val sy = layout.cropTop + ((dy.toLong() * layout.cropHeight) / layout.dstHeight).toInt()
                .coerceIn(0, layout.cropHeight - 1)
            val srcRow = sy * srcWidth
            val dstRow = (layout.dstTop + dy) * targetWidth
            for (dx in 0 until layout.dstWidth) {
                val sx = layout.cropLeft + ((dx.toLong() * layout.cropWidth) / layout.dstWidth).toInt()
                    .coerceIn(0, layout.cropWidth - 1)
                canvas[dstRow + layout.dstLeft + dx] = srcArgb[srcRow + sx]
            }
        }
        return thresholdArgbTo1Bit(canvas, targetWidth, targetHeight, whiteClipThreshold)
    }

    /**
     * Android pipeline: crops status/nav bars from [src], scales with filtering into a centered
     * aspect-fit region on pure white `480x800`, and converts to sharp white-clip 1-bit bytes.
     */
    fun processBitmapTo1Bit(
        src: Bitmap,
        topInsetPx: Int,
        bottomInsetPx: Int,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT,
        whiteClipThreshold: Int = WHITE_CLIP_THRESHOLD,
    ): ByteArray {
        val layout = computeAspectFit(src.width, src.height, topInsetPx, bottomInsetPx, targetWidth, targetHeight)
        val target = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(target)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val srcRect = Rect(
                layout.cropLeft,
                layout.cropTop,
                layout.cropLeft + layout.cropWidth,
                layout.cropTop + layout.cropHeight,
            )
            val dstRect = RectF(
                layout.dstLeft.toFloat(),
                layout.dstTop.toFloat(),
                (layout.dstLeft + layout.dstWidth).toFloat(),
                (layout.dstTop + layout.dstHeight).toFloat(),
            )
            canvas.drawBitmap(src, srcRect, dstRect, paint)
            val pixels = IntArray(targetWidth * targetHeight)
            target.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
            return thresholdArgbTo1Bit(pixels, targetWidth, targetHeight, whiteClipThreshold)
        } finally {
            target.recycle()
        }
    }

    /** Renders a packed 1-bit frame (`1 = white`, `0 = black`) into an ARGB_8888 preview Bitmap. */
    fun packed1BitToBitmap(
        packed: ByteArray,
        width: Int = TARGET_WIDTH,
        height: Int = TARGET_HEIGHT,
    ): Bitmap {
        val stride = (width + 7) / 8
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val inRow = y * stride
            val outRow = y * width
            for (x in 0 until width) {
                val b = packed[inRow + (x shr 3)].toInt()
                val white = (b and (0x80 ushr (x and 7))) != 0
                pixels[outRow + x] = if (white) Color.WHITE else Color.BLACK
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Encodes a packed 1-bit frame as a 1-bit Windows BMP for the reader's `/Pictures` folder. */
    fun packed1BitToBmpBytes(
        packed: ByteArray,
        width: Int = TARGET_WIDTH,
        height: Int = TARGET_HEIGHT,
    ): ByteArray {
        val packedStride = (width + 7) / 8
        val bmpStride = DeviceThumb.strideOf(width)
        require(packed.size >= packedStride * height) { "Packed 1-bit buffer too small for ${width}x$height" }
        if (packedStride == bmpStride) {
            return DeviceThumb.toBmp(packed, width, height)
        }
        val padded = ByteArray(bmpStride * height)
        for (y in 0 until height) {
            System.arraycopy(packed, y * packedStride, padded, y * bmpStride, packedStride)
        }
        return DeviceThumb.toBmp(padded, width, height)
    }

    /** Encodes a packed 1-bit frame as a PNG thumbnail for local cache cards. */
    fun packed1BitToPngBytes(
        packed: ByteArray,
        width: Int = TARGET_WIDTH,
        height: Int = TARGET_HEIGHT,
    ): ByteArray {
        val bmp = packed1BitToBitmap(packed, width, height)
        return try {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    /** SHA-256 digest of a packed 1-bit page for end-of-book duplicate detection. */
    fun frameDigest(packed: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(packed)
}
