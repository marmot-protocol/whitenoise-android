package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Checks the dimensions of a cache-produced payload without allocating pixels. */
internal fun persistentDisplayThumbnailMatchesBounds(
    bytes: ByteArray,
    offset: Int,
    length: Int,
    width: Int,
    height: Int,
): Boolean {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
    return bounds.outWidth == width && bounds.outHeight == height
}

/**
 * Decodes only this cache's own encrypted derivative payload directly into [Bitmap.Config.HARDWARE] when enabled,
 * falling back to immutable software `ARGB_8888` when hardware bitmaps are disabled or hardware decode fails.
 */
internal fun decodePersistentDisplayThumbnail(
    bytes: ByteArray,
    offset: Int,
    length: Int,
): Bitmap? {
    var hardwareAllocationFailure: OutOfMemoryError? = null
    if (DisplayBitmaps.hardwareEnabled()) {
        val hardwareOpts =
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.HARDWARE
                inMutable = false
            }
        val hardware =
            runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, hardwareOpts) }
                .onFailure { if (it is OutOfMemoryError) hardwareAllocationFailure = it }
                .getOrNull()
        if (hardware != null) return hardware
    }
    val softwareOpts =
        BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
    val software =
        runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, softwareOpts) }
            .onFailure { if (it is OutOfMemoryError) throw it }
            .getOrNull()
    if (software == null) hardwareAllocationFailure?.let { throw it }
    return software
}
