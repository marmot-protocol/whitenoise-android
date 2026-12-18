package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build

/**
 * Policy and safe conversion boundary for display-only [Bitmap.Config.HARDWARE] bitmaps.
 *
 * Immutable Compose display bitmaps use [Bitmap.Config.HARDWARE] on Android devices so HWUI renders directly from a
 * single GPU-backed buffer without keeping a duplicate CPU-heap pixel copy. Under Robolectric (software canvas
 * screenshot and unit runs), hardware promotion defaults to off so software canvases never fail on hardware bitmaps;
 * tests can set [hardwareEnabledOverride] to exercise both modes.
 *
 * Bitmaps that cross into CPU pixel reads, software Canvas drawing, compression, notifications, or shortcuts must stay
 * software `ARGB_8888` or convert through [ensureSoftware] or [withSoftwareCopy].
 */
internal object DisplayBitmaps {
    private const val FALLBACK_BYTES_PER_PIXEL = 4L

    /** Explicit test seam; null defers to [isHardwareEnvironment]. */
    @Volatile
    internal var hardwareEnabledOverride: Boolean? = null

    /** True when display-only bitmaps should use [Bitmap.Config.HARDWARE] in this runtime. */
    fun hardwareEnabled(): Boolean = hardwareEnabledOverride ?: isHardwareEnvironment()

    /**
     * Converts [bitmap] to an immutable [Bitmap.Config.HARDWARE] bitmap for Compose display when enabled, recycling
     * the input software copy once the hardware copy succeeds. Returns [bitmap] unchanged when hardware bitmaps are
     * disabled, when [bitmap] is already hardware-backed or recycled, or when hardware allocation fails.
     */
    fun toHardwareForDisplay(bitmap: Bitmap): Bitmap {
        val needsPromotion = hardwareEnabled() && !bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE
        val hardware =
            if (needsPromotion) {
                runCatching { bitmap.copy(Bitmap.Config.HARDWARE, false) }.getOrNull()
            } else {
                null
            }
        if (hardware != null && hardware !== bitmap) bitmap.recycle()
        return hardware ?: bitmap
    }

    /**
     * Decodes trusted in-process display bytes directly into [Bitmap.Config.HARDWARE] when enabled, falling back to
     * immutable software `ARGB_8888` if hardware decode is disabled or returns null.
     */
    fun decodeDisplayByteArray(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Bitmap? {
        if (hardwareEnabled()) {
            val hardwareOpts =
                BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.HARDWARE
                    inMutable = false
                }
            val hardware =
                runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, hardwareOpts) }.getOrNull()
            if (hardware != null) return hardware
        }
        val softwareOpts =
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
        return runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, softwareOpts) }.getOrNull()
    }

    /**
     * Returns a software `ARGB_8888` bitmap suitable for platform APIs (notifications, shortcuts, software Canvas).
     * Returns [bitmap] unchanged when it is already software-backed; copies a `HARDWARE` bitmap without recycling the
     * shared hardware source.
     */
    fun ensureSoftware(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled || bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        return runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: bitmap
    }

    /**
     * Runs [block] with a CPU-readable software bitmap for [bitmap], recycling any temporary copy created from a
     * `HARDWARE` source in `finally`. Returns null if [bitmap] is recycled or a hardware copy cannot be allocated.
     */
    inline fun <T> withSoftwareCopy(
        bitmap: Bitmap,
        block: (Bitmap) -> T,
    ): T? {
        val software =
            when {
                bitmap.isRecycled -> null
                bitmap.config == Bitmap.Config.HARDWARE ->
                    runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                else -> bitmap
            }
        return if (software == null) {
            null
        } else {
            try {
                block(software)
            } finally {
                if (software !== bitmap) software.recycle()
            }
        }
    }

    /**
     * Accurate byte count for LRU cache accounting across both software and [Bitmap.Config.HARDWARE] bitmaps.
     * Falls back to `width * height * 4` if a platform or test shadow reports 0, and always returns at least 1 byte.
     */
    fun byteCount(bitmap: Bitmap): Int =
        if (bitmap.isRecycled) {
            1
        } else {
            val reported = maxOf(bitmap.allocationByteCount, bitmap.byteCount)
            if (reported > 0) {
                reported
            } else {
                val width = bitmap.width.coerceAtLeast(1).toLong()
                val height = bitmap.height.coerceAtLeast(1).toLong()
                (width * height * FALLBACK_BYTES_PER_PIXEL)
                    .coerceIn(1L, Int.MAX_VALUE.toLong())
                    .toInt()
            }
        }

    /**
     * Pixel-level equality that safely handles [Bitmap.Config.HARDWARE] operands by comparing software copies when
     * needed, without mutating or recycling either input.
     */
    fun pixelsSameAs(
        first: Bitmap?,
        second: Bitmap?,
    ): Boolean =
        when {
            first === second -> true
            !comparableBitmaps(first, second) -> false
            else ->
                withSoftwareCopy(checkNotNull(first)) { left ->
                    withSoftwareCopy(checkNotNull(second)) { right -> left.sameAs(right) } == true
                } == true
        }

    private fun comparableBitmaps(
        first: Bitmap?,
        second: Bitmap?,
    ): Boolean {
        val alive = first != null && second != null && !first.isRecycled && !second.isRecycled
        return alive && first.width == second.width && first.height == second.height
    }

    private fun isHardwareEnvironment(): Boolean = !"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)
}
