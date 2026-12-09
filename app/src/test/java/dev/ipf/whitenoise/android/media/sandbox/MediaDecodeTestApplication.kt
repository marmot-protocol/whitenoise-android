package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.clearFileProviderStrategyCache
import java.io.File

/** JVM rendering tests use an explicit codec fixture. Only device tests attest process isolation. */
class MediaDecodeTestApplication : WhiteNoiseApplication() {
    /**
     * Drops FileProvider roots cached from an earlier test's sandbox data directory, then enables the explicit JVM
     * SVG fixture and installs deterministic decoding after normal application initialization.
     */
    override fun onCreate() {
        clearFileProviderStrategyCache()
        super.onCreate()
        ViewerSvgDecoder.allowInProcessDecodingForTests()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }
}

internal object TestMediaDecodeTransport : MediaDecodeTransport {
    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap? =
        if (operation ==
            MediaDecodePolicy.SVG
        ) {
            PlatformMediaDecoder.svg(bytes)
        } else {
            PlatformMediaDecoder.decode(bytes, edge, oriented)
        }

    /** Inspects original SVG bytes through the same policy and document parser used by the vector worker. */
    override fun svgInspect(bytes: ByteArray): ImageInspection? = ViewerSvgDecoder.inspect(bytes)

    /** Uses in-process JVM fixture rendering for the requested fractional SVG crop. */
    override fun svgRegion(
        bytes: ByteArray,
        region: ViewerSvgRegion,
        edge: Int,
    ): Bitmap? = ViewerSvgDecoder.region(bytes, region, edge)

    override fun exif(bytes: ByteArray): Int? =
        dev.ipf.whitenoise.android.media.MediaPipeline
            .readExifOrientationInDecoder(bytes)

    override fun inspect(bytes: ByteArray): ImageInspection? = PlatformMediaDecoder.inspect(bytes)

    override fun region(
        bytes: ByteArray,
        region: MediaImageRegion,
        edge: Int,
    ): Bitmap? = PlatformMediaDecoder.region(bytes, region, edge)

    // Explicit JVM fixture only; production animation creates an isolated session, never this decoder.
    override fun animation(
        bytes: ByteArray,
        edge: Int,
    ): android.graphics.drawable.Drawable? =
        android.graphics.ImageDecoder.decodeDrawable(
            android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)),
        ) { decoder, info, _ ->
            val target =
                dev.ipf.whitenoise.android.media.MediaPipeline
                    .targetDimensions(info.size.width, info.size.height, edge)
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(target.first, target.second)
        }

    override fun decodeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
    ): Bitmap? = resolver.openInputStream(uri)?.use { PlatformMediaDecoder.decode(it.readBytes(), edge, true) }

    /** Decodes the file's bytes unoriented, as the isolated lane's file input does. */
    override fun fileDecoder(): MediaFileDecoder {
        val decoder = MediaFileDecoder { file, edge -> PlatformMediaDecoder.decode(file.readBytes(), edge, false) }
        return decoder
    }

    override fun probeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
        playbackColors: Boolean,
    ): MediaProbe? = resolver.openFileDescriptor(uri, "r")?.use { probePlatformMediaFixture(it, edge, true) }

    override fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            probePlatformMediaFixture(it, edge, poster)
        }
}
