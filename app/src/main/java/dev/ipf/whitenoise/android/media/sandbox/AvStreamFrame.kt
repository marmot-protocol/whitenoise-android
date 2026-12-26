package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap

/** One bounded result of a stream read: a decoded picture, decoded sound, or the end of one or both tracks. */
internal sealed interface AvStreamFrame {
    data class Video(
        val bitmap: Bitmap,
        val timestampUs: Long,
    ) : AvStreamFrame

    data class Audio(
        val bytes: ByteArray,
        val sampleRate: Int,
        val channels: Int,
        val timestampUs: Long,
    ) : AvStreamFrame

    data object End : AvStreamFrame

    data object VideoEnd : AvStreamFrame

    data object AudioEnd : AvStreamFrame

    data object AudioDeferred : AvStreamFrame
}
