package dev.ipf.whitenoise.android.ui.conversation.media

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentAttachmentArtifactTest {
    private val context: android.content.Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        java.io.File(context.cacheDir, dev.ipf.whitenoise.android.media.MediaCacheDirs.SHARED).deleteRecursively()
    }

    /** An ordinary document is materialized once and keeps its cached bytes and extension. */
    @Test
    fun materializationPublishesOnceAndReusesTheCompleteArtifact() =
        runTest {
            val payload = ByteArray(1024) { (it % 251).toByte() }
            var loads = 0
            val reference = reference().copy(fileName = "manual.pdf", mediaType = "application/pdf")

            val first =
                materializeDocumentAttachment(context, "account", "ab".repeat(32), 0, reference) {
                    loads += 1
                    payload
                }
            val second =
                materializeDocumentAttachment(context, "account", "ab".repeat(32), 0, reference) {
                    error("a reusable artifact must not resolve the attachment again")
                }

            assertEquals(first, second)
            assertEquals(1, loads)
            assertEquals("pdf", first.extension)
            assertArrayEquals(payload, first.readBytes())
        }

    @Test
    fun incompleteLegacyHashesCannotAliasDifferentMessages() =
        runTest {
            val reference = reference().copy(plaintextSha256 = "", ciphertextSha256 = "")

            val first =
                materializeDocumentAttachment(context, "account", "ab".repeat(32), 0, reference) {
                    byteArrayOf(1)
                }
            val second =
                materializeDocumentAttachment(context, "account", "cd".repeat(32), 0, reference) {
                    byteArrayOf(2)
                }

            assertTrue(first != second)
            assertArrayEquals(byteArrayOf(1), first.readBytes())
            assertArrayEquals(byteArrayOf(2), second.readBytes())
        }

    /** A grant surviving eviction cannot point at a later copy staged after the account wipe. */
    @Test
    fun evictedDocumentIsRestagedUnderADifferentUriAfterWipe() =
        runTest {
            val messageId = "ab".repeat(32)
            val reference = reference()
            val earlier = materializeDocumentAttachment(context, "account", messageId, 0, reference) { byteArrayOf(1) }
            assertTrue(earlier.delete())

            wipeSharedPlaintext(context, "account") { _, error -> throw AssertionError(error) }

            val restaged = materializeDocumentAttachment(context, "account", messageId, 0, reference) { byteArrayOf(1) }
            assertTrue(restaged != earlier)
            assertArrayEquals(byteArrayOf(1), restaged.readBytes())
        }

    private fun reference() =
        attachmentReference(
            ciphertextSha256 = "12".repeat(32),
            plaintextSha256 = "34".repeat(32),
            nonceHex = "56".repeat(12),
            fileName = "agent-build.apk",
            mediaType = "application/vnd.android.package-archive",
            version = EncryptedMediaVersionFfi.V2,
            sourceEpoch = 7uL,
        )

    @Test
    fun acceptedOriginalDoesNotRemoveCopiesAppendedDuringSend() {
        val a = Uri.parse("content://documents/A")
        val b = Uri.parse("content://documents/B")
        assertEquals(listOf(a, b), removeAcceptedDocumentOccurrences(listOf(a, a, b), listOf(a)))
        assertEquals(listOf(a, b), removeAcceptedDocumentOccurrences(listOf(a, a, a, b), listOf(a, a)))
    }
}
