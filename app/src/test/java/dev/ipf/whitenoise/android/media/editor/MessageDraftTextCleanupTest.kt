package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageDraftTextCleanupTest {
    /** Durable acceptance clears the sent words and preserves attachments added after Send. */
    @Test
    fun successfulTextCleanupClaimsTheSentWordsAcrossAttachmentOnlyRevisions() =
        runTest {
            val native = FileBackedDraftNative()
            val drafts =
                MessageDraftRepository(
                    gateway = MarmotMessageDraftGateway { native.marmot },
                    editorSessions = EditorSessionStore(InMemoryEditorStrings()),
                    ioDispatcher = UnconfinedTestDispatcher(testScheduler),
                )
            val writer = CoalescingMessageDraftWriter(this, drafts, debounceMillis = 0)
            val recovered = writer.submit(ACCOUNT, GROUP, "recovered words")
            writer.flush()
            assertEquals("recovered words", native.content)

            drafts.addAttachment(ACCOUNT, GROUP, attachment("first", byteArrayOf(1)))
            val cleanup = writer.beginSuccessfulSendCleanup(ACCOUNT, GROUP, recovered, keepAttachments = true)
            drafts.addAttachment(ACCOUNT, GROUP, attachment("second", byteArrayOf(2)))
            val result = writer.deleteIfCurrent(ACCOUNT, GROUP, checkNotNull(cleanup), keepAttachments = true)

            assertTrue(result is MessageDraftConditionalDeleteResult.Applied)
            assertEquals("", native.content)
            assertEquals(listOf("first", "second"), native.attachmentIds)
        }

    private fun attachment(
        id: String,
        bytes: ByteArray,
    ) = MessageDraftAttachmentFfi(
        id = id,
        fileName = "$id.jpg",
        mediaType = "image/jpeg",
        plaintext = bytes,
        dim = "1x1",
        thumbhash = "hash",
        durationSeconds = null,
        waveformSamples = emptyList(),
    )

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
    }
}
