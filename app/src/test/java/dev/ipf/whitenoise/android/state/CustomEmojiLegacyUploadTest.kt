package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * An emoji file stored before import was sanitized still carries its metadata on disk. These tests
 * read such files through the same reader the send path uses and inspect the bytes handed to the
 * native upload. A message and a reaction both upload through `sendCustomEmojiArtwork`, then
 * `EmojiUploadCache.referencesFor` and `uploadEmojiArtwork`, so each is covered here.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class CustomEmojiLegacyUploadTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sent =
        SendSummaryFfi(1u, listOf("event"), SendAcceptDispositionFfi.PUBLISHED, SendMaintenanceDispositionFfi.READY)

    private fun reference(url: String) =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi("blossom", url)),
            ciphertextSha256 = "",
            plaintextSha256 = "",
            nonceHex = "",
            fileName = "emoji",
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 7uL,
            dim = null,
            thumbhash = null,
        )

    /** Records the bytes of every attachment handed to `uploadMedia`. */
    private fun engine(uploaded: MutableList<ByteArray>): MarmotInterface =
        nativeBoundary { method, args ->
            when (method) {
                "uploadMedia" -> {
                    val attachments = (args[2] as MediaUploadRequestFfi).attachments
                    uploaded += attachments.map { it.plaintext }
                    MediaUploadResultFfi(
                        attachments.map {
                            MediaUploadAttachmentResultFfi(reference("https://blob/${it.fileName}"), 1uL)
                        },
                        null,
                    )
                }
                "submitTaggedMedia" -> LocalSendAcceptanceFfi(args[5] as String, "event")
                "reactWithMedia" -> sent
                else -> error(method)
            }
        }

    /** Legacy files on disk, carrying metadata, read for `:photo:` and `:tagged:`. */
    private fun legacyArtwork(): List<LocalEmojiArtwork> {
        val directory = folder.newFolder("emoji")
        directory.resolve("photo.jpg").writeBytes(jpegWithPrivateMetadata(folder))
        directory.resolve("tagged.png").writeBytes(pngWithPrivateMetadata())
        val artwork = readLocalEmojiArtwork(directory, listOf(":photo:", ":tagged:"))
        assertEquals(2, artwork.size)
        return artwork
    }

    private fun assertUploadedClean(uploaded: List<ByteArray>) {
        assertEquals(2, uploaded.size)
        uploaded.forEach { assertNoPrivateMetadata(it) }
    }

    @Test
    fun legacyFilesAreCleanInTheBytesAMessageUploads() =
        runTest {
            val uploaded = mutableListOf<ByteArray>()
            engine(uploaded).sendTextWithCustomEmoji(
                "a",
                "g",
                "hi :photo: :tagged:",
                legacyArtwork(),
                EmojiUploadCache(),
                clientToken = "legacy-emoji-message",
                currentEpoch = { 7uL },
            )
            assertUploadedClean(uploaded)
        }

    @Test
    fun legacyFilesAreCleanInTheBytesAReactionUploads() =
        runTest {
            val uploaded = mutableListOf<ByteArray>()
            engine(uploaded).sendReactionWithCustomEmoji(
                "a",
                "g",
                "parent",
                ":photo:",
                legacyArtwork(),
                EmojiUploadCache(),
                currentEpoch = { 7uL },
            )
            assertUploadedClean(uploaded)
        }
}
