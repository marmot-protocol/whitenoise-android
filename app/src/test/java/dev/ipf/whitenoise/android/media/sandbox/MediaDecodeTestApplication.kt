package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.clearFileProviderStrategyCache
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.state.ChatFolderSecureStore
import dev.ipf.whitenoise.android.state.ChatUpgradeResources
import dev.ipf.whitenoise.android.state.ContactDetailsSecureStore
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.MemberMutePreferences
import dev.ipf.whitenoise.android.state.MessageHideSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Installs deterministic in-memory AES-256 keys for Keystore-backed local stores in JVM/Robolectric tests. */
internal fun installLocalStoreTestKeys() {
    fun fixedKey(seed: Byte): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (seed + it).toByte() }, "AES")

            override fun secretKey(): SecretKey = key
        }
    ContactDetailsSecureStore.installKeyProvider(fixedKey(1))
    ContactPictureStore.installKeyProvider(fixedKey(2))
    ChatFolderSecureStore.installKeyProvider(fixedKey(3))
    NotificationProfilePreferences.installKeyProvider(fixedKey(4))
    MemberMutePreferences.installKeyProvider(fixedKey(5))
    MessageHideSecureStore.installKeyProvider(fixedKey(6))
    VoiceDraftCipher.installKeyProvider(fixedKey(7))
    ChatUpgradeResources.installKeyProvider(fixedKey(8))
}

/** JVM rendering tests use an explicit codec fixture. Only device tests attest process isolation. */
open class MediaDecodeTestApplication : WhiteNoiseApplication() {
    /**
     * Drops FileProvider roots cached from an earlier test's sandbox data directory, then enables the explicit JVM
     * SVG fixture and installs deterministic decoding after normal application initialization.
     */
    override fun onCreate() {
        clearFileProviderStrategyCache()
        installLocalStoreTestKeys()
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

    /** Applies the check that both production transports make on a worker's reply. */
    override fun inspect(bytes: ByteArray): ImageInspection? =
        PlatformMediaDecoder.inspect(bytes)?.let {
            validatedImageInspection(it.width, it.height, it.mime, it.orientation)
        }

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
