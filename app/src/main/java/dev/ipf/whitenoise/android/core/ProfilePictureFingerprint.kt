package dev.ipf.whitenoise.android.core

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import java.util.WeakHashMap

/** Two directions of the difference hash of a decoded public avatar's first frame. */
internal data class ProfilePictureFingerprint(
    val lighterRight: Long,
    val darkerRight: Long,
    val lighterBelow: Long,
    val darkerBelow: Long,
) {
    /** Close copies can differ slightly after resizing or re-encoding. */
    fun resembles(other: ProfilePictureFingerprint): Boolean =
        (lighterRight xor other.lighterRight).countOneBits() +
            (darkerRight xor other.darkerRight).countOneBits() +
            (lighterBelow xor other.lighterBelow).countOneBits() +
            (darkerBelow xor other.darkerBelow).countOneBits() <= MAX_DIFFERING_BITS

    companion object {
        private const val SAMPLE_EDGE = 9
        private const val HASH_EDGE = SAMPLE_EDGE - 1
        private const val FIRST_COLUMN_BITS = 0x0101010101010101L
        private const val MAX_DIFFERING_BITS = 6
        private const val MIN_LUMINANCE_SPREAD = 32

        // A single continuous edge on each of the eight scanlines is too little detail.
        private const val MIN_CONTRAST_EDGES = 9
        private const val MIN_EDGE_DELTA = 6
        private const val ALMOST_OPAQUE = 224
        private const val GRAY_BACKGROUND = 128
        private const val OPAQUE = 255

        /** Drops mostly transparent pictures and pictures with too little detail to compare. */
        fun from(bitmap: Bitmap): ProfilePictureFingerprint? {
            if (bitmap.isRecycled || bitmap.width < SAMPLE_EDGE || bitmap.height < SAMPLE_EDGE) return null
            return DisplayBitmaps.withSoftwareCopy(bitmap) { software ->
                val sample = Bitmap.createScaledBitmap(software, SAMPLE_EDGE, SAMPLE_EDGE, true)
                val pixels = IntArray(SAMPLE_EDGE * SAMPLE_EDGE)
                try {
                    sample.getPixels(pixels, 0, SAMPLE_EDGE, 0, 0, SAMPLE_EDGE, SAMPLE_EDGE)
                } finally {
                    if (sample !== software) sample.recycle()
                }
                fingerprint(pixels)
            }
        }

        /** Packs the signs of luminance steps in both axes of a 9 by 9 sample. */
        private fun fingerprint(pixels: IntArray): ProfilePictureFingerprint? {
            val opaque = pixels.count { Color.alpha(it) >= ALMOST_OPAQUE }
            val luma = pixels.map(::luminance)
            if (opaque <= pixels.size / 2 || luma.max() - luma.min() < MIN_LUMINANCE_SPREAD) return null

            var lighterRight = 0L
            var darkerRight = 0L
            var lighterBelow = 0L
            var darkerBelow = 0L
            for (row in 0 until HASH_EDGE) {
                for (column in 0 until HASH_EDGE) {
                    val pixel = row * SAMPLE_EDGE + column
                    val bit = 1L shl (row * HASH_EDGE + column)
                    val right = luma[pixel + 1] - luma[pixel]
                    val below = luma[pixel + SAMPLE_EDGE] - luma[pixel]
                    when {
                        right > MIN_EDGE_DELTA -> lighterRight = lighterRight or bit
                        right < -MIN_EDGE_DELTA -> darkerRight = darkerRight or bit
                    }
                    when {
                        below > MIN_EDGE_DELTA -> lighterBelow = lighterBelow or bit
                        below < -MIN_EDGE_DELTA -> darkerBelow = darkerBelow or bit
                    }
                }
            }
            val contrast =
                minOf(
                    horizontalEdgeCount(lighterRight),
                    horizontalEdgeCount(darkerRight),
                    verticalEdgeCount(lighterBelow),
                    verticalEdgeCount(darkerBelow),
                )
            return if (contrast >= MIN_CONTRAST_EDGES) {
                ProfilePictureFingerprint(lighterRight, darkerRight, lighterBelow, darkerBelow)
            } else {
                null
            }
        }

        /** Counts the start of each horizontal run of steps without wrapping into the following row. */
        private fun horizontalEdgeCount(steps: Long): Int {
            val precededByStep = (steps shl 1) and FIRST_COLUMN_BITS.inv()
            return (steps and precededByStep.inv()).countOneBits()
        }

        /** Counts the start of each vertical run using the corresponding column of the preceding row. */
        private fun verticalEdgeCount(steps: Long): Int = (steps and (steps shl HASH_EDGE).inv()).countOneBits()

        /** Computes weighted RGB luminance with transparent areas composited over neutral gray. */
        private fun luminance(pixel: Int): Int {
            val gray = (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
            val alpha = Color.alpha(pixel)
            return (gray * alpha + GRAY_BACKGROUND * (OPAQUE - alpha)) / OPAQUE
        }
    }
}

/** Only published HTTP(S) avatar URLs can identify a public fingerprint. */
internal fun publicProfilePictureUrl(raw: String?): String? =
    raw?.trim()?.takeIf {
        it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
    }

private val pictureFingerprints = WeakHashMap<Bitmap, ProfilePictureFingerprint?>()

/** Reads only resident decoded public pixels and memoizes the result for that bitmap's lifetime. */
internal fun cachedProfilePictureFingerprint(url: String?): ProfilePictureFingerprint? {
    val bitmap =
        publicProfilePictureUrl(url)?.let(AvatarImageLoader::peekPublicProfileAvatar)?.asAndroidBitmap()
            ?: return null
    return synchronized(pictureFingerprints) {
        if (pictureFingerprints.containsKey(bitmap)) {
            pictureFingerprints[bitmap]
        } else {
            ProfilePictureFingerprint.from(bitmap).also { pictureFingerprints[bitmap] = it }
        }
    }
}
