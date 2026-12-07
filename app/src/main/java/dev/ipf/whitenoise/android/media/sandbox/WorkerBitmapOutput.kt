package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace

/**
 * The only pixel layout a worker copies back to the host: tightly packed, premultiplied sRGB `ARGB_8888`.
 *
 * Android treats `inPreferredConfig = ARGB_8888` as a preference. A 16-bit PNG decodes to `RGBA_F16` and some
 * 10-bit sources to `RGBA_1010102`, so a decoded bitmap is redrawn into the accepted layout before it is copied.
 */
internal object WorkerBitmapOutput {
    fun accepts(bitmap: Bitmap): Boolean =
        bitmap.config == Bitmap.Config.ARGB_8888 &&
            bitmap.rowBytes == bitmap.width * Int.SIZE_BYTES &&
            (!bitmap.hasAlpha() || bitmap.isPremultiplied)

    /**
     * Returns [bitmap] when it is already accepted, otherwise a same-size sRGB `ARGB_8888` copy. The source is
     * recycled when it is replaced, and also when no copy can be made; null means nothing was produced.
     */
    @Suppress("TooGenericExceptionCaught") // A failed draw of untrusted pixels drops the frame, never the worker.
    fun normalize(bitmap: Bitmap): Bitmap? {
        if (accepts(bitmap)) return bitmap
        var copy: Bitmap? = null
        return try {
            copy =
                Bitmap.createBitmap(
                    bitmap.width,
                    bitmap.height,
                    Bitmap.Config.ARGB_8888,
                    bitmap.hasAlpha(),
                    ColorSpace.get(ColorSpace.Named.SRGB),
                )
            Canvas(copy).drawBitmap(bitmap, 0f, 0f, null)
            copy
        } catch (_: OutOfMemoryError) {
            copy?.recycle()
            null
        } catch (_: RuntimeException) {
            copy?.recycle()
            null
        } finally {
            bitmap.recycle()
        }
    }

    /** Bytes per pixel of the codec's own output config, which can be wider than the `ARGB_8888` it was asked for. */
    fun decodedBytesPerPixel(config: Bitmap.Config?): Int =
        when (config) {
            Bitmap.Config.RGBA_F16 -> Long.SIZE_BYTES
            else -> Int.SIZE_BYTES
        }
}
