package dev.ipf.whitenoise.android.ui.qr

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

/** One decoder per CameraX analysis executor; ordinary frames without a QR are not errors. */
internal class QrFrameDecoder {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    fun decode(
        luminance: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        tryInverted: Boolean = true,
    ): String? {
        require(width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS)
        require(luminance.size == width * height)
        require(rotationDegrees in setOf(0, QUARTER_TURN, HALF_TURN, THREE_QUARTER_TURN))
        // QR finder patterns are orientation-invariant in ZXing, so skip per-frame 90/180/270 array rotation.
        val source =
            PlanarYUVLuminanceSource(
                luminance,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )
        val candidates = if (tryInverted) listOf(source, source.invert()) else listOf(source)
        for (candidate in candidates) {
            try {
                return reader.decode(BinaryBitmap(HybridBinarizer(candidate)), hints).text
            } catch (_: ReaderException) {
                // Most analysis frames legitimately contain no decodable QR code.
            } finally {
                reader.reset()
            }
        }
        return null
    }

    internal companion object {
        const val MAX_PIXELS = 4_194_304L
    }
}

internal data class QrLuminanceCrop(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/** Copy only the crop's Y samples, respecting buffer position and CameraX row/pixel padding. */
internal fun copyQrLuminance(
    buffer: ByteBuffer,
    rowStride: Int,
    pixelStride: Int,
    crop: QrLuminanceCrop,
    reuse: ByteArray? = null,
): ByteArray {
    val cropLeft = crop.left
    val cropTop = crop.top
    val cropWidth = crop.width
    val cropHeight = crop.height
    require(rowStride > 0 && pixelStride > 0 && cropLeft >= 0 && cropTop >= 0)
    require(cropWidth > 0 && cropHeight > 0 && cropWidth.toLong() * cropHeight <= QrFrameDecoder.MAX_PIXELS)
    require((cropLeft.toLong() + cropWidth - 1) * pixelStride < rowStride)
    val view = buffer.asReadOnlyBuffer()
    val start = view.position().toLong()
    val last =
        start + (cropTop.toLong() + cropHeight - 1) * rowStride +
            (cropLeft.toLong() + cropWidth - 1) * pixelStride
    require(last < view.limit())
    val totalPixels = cropWidth * cropHeight
    val out = if (reuse != null && reuse.size == totalPixels) reuse else ByteArray(totalPixels)
    if (pixelStride == 1) {
        var rowOffset = (start + cropTop.toLong() * rowStride + cropLeft).toInt()
        for (y in 0 until cropHeight) {
            view.position(rowOffset)
            view.get(out, y * cropWidth, cropWidth)
            rowOffset += rowStride
        }
    } else {
        var dst = 0
        for (y in 0 until cropHeight) {
            var offset = (start + (cropTop + y).toLong() * rowStride + cropLeft.toLong() * pixelStride).toInt()
            for (x in 0 until cropWidth) {
                out[dst++] = view.get(offset)
                offset += pixelStride
            }
        }
    }
    return out
}

private const val QUARTER_TURN = 90
private const val HALF_TURN = 180
private const val THREE_QUARTER_TURN = 270
