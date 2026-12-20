package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import java.io.File

/** Decodes still images the app holds as private files, within the session it was bound to. */
internal fun interface MediaFileDecoder {
    /** The image in [file] decoded to at most [edge] without first reading it into memory, or null. */
    fun decode(
        file: File,
        edge: Int,
    ): Bitmap?
}

// One isolated codec protocol owns raster, vector and AV worker lifecycle.
@Suppress("TooManyFunctions")
internal interface MediaDecodeTransport {
    fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap?

    fun exif(bytes: ByteArray): Int? = inspect(bytes)?.orientation

    fun inspect(bytes: ByteArray): ImageInspection?

    fun region(
        bytes: ByteArray,
        region: MediaImageRegion,
        edge: Int,
    ): Bitmap? = null

    fun svgInspect(bytes: ByteArray): ImageInspection? = null

    fun svgRegion(
        bytes: ByteArray,
        region: ViewerSvgRegion,
        edge: Int,
    ): Bitmap? = null

    fun animation(
        bytes: ByteArray,
        edge: Int,
    ): android.graphics.drawable.Drawable? = null

    fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? = null

    fun decodeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
    ): Bitmap? = null

    /**
     * A decoder for still images the app holds as private files, bound to this lane's session as it is now, so a file
     * opened across an account reset never reaches a later session's worker. A lane without a file input has none.
     */
    fun fileDecoder(): MediaFileDecoder? = null

    fun probeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
        playbackColors: Boolean = false,
    ): MediaProbe? = null

    fun probeUriAt(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        positionMs: Long,
        edge: Int,
        playbackColors: Boolean,
    ): MediaProbe? = null

    fun probeBytes(
        bytes: ByteArray,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? = null

    fun waveform(file: File): FloatArray? = null

    /**
     * Retires [domain]'s worker, such as a draft that was sent or emptied. A lane without domain-bound workers
     * has nothing to retire.
     */
    fun retireDomain(domain: MediaTrustDomain) = Unit

    /**
     * Gives [domain] the next worker while [prioritized], such as the conversation on screen. A lane without
     * domain-bound workers has no worker starts to order.
     */
    fun prioritizeDomain(
        domain: MediaTrustDomain,
        prioritized: Boolean,
    ) = Unit
}

/** A lane that starts domain-bound workers on demand, and can say which inputs need none started first. */
internal interface MediaWorkerReadiness {
    /** The [domains] whose next input needs no worker to start first. */
    fun servableNow(domains: List<MediaTrustDomain>): Set<MediaTrustDomain>
}

@Suppress("LongParameterList") // Fixed IPC request tuple, with mutually exclusive raster/vector region shapes.
internal data class MediaDecodeRequest(
    val edge: Int,
    val option: Boolean,
    val operation: Int,
    val offset: Long = 0L,
    val length: Long? = null,
    val region: MediaImageRegion? = null,
    val positionUs: Long = 0L,
    val svgRegion: ViewerSvgRegion? = null,
    val pdfPage: Int = 0,
    val playbackColors: Boolean = false,
)

/** A transport whose still decode also returns validated source metadata from the same worker IPC. */
internal interface InspectingMediaDecodeTransport : MediaDecodeTransport {
    fun decodeWithInspection(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
    ): DecodedImage?
}

/**
 * A still decode with source metadata when this transport returns both from one IPC, otherwise its own [decode]. An
 * extension rather than an interface default, so a wrapper delegating with `by` cannot skip its own [decode].
 */
internal fun MediaDecodeTransport.decodeStillWithInspection(
    bytes: ByteArray,
    edge: Int,
    oriented: Boolean,
): DecodedImage? =
    if (this is InspectingMediaDecodeTransport) {
        decodeWithInspection(bytes, edge, oriented)
    } else {
        decode(bytes, edge, oriented, MediaDecodePolicy.DECODE)?.let { DecodedImage(it, null) }
    }

/** Decoded still-image pixels paired with validated original source metadata from the same IPC. */
internal data class DecodedImage(
    val bitmap: Bitmap,
    val inspection: ImageInspection?,
)

internal data class PdfResult(
    val pages: Int,
    val width: Int,
    val height: Int,
    val bitmap: Bitmap?,
)
