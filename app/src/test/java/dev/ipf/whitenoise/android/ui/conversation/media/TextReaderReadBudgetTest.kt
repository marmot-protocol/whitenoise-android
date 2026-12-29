package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The readers read a downloaded file through the production path, which may copy it to disk first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextReaderReadBudgetTest {
    private val fixture = MediaDownloadIntegrationFixture().apply { verifyHtml() }

    /** Releases only this test's files. */
    @After
    fun tearDown() = fixture.close()

    /** A downloaded file one byte over the limit is refused from its size, so a full disk cannot fail it first. */
    @Test
    fun oversizedFileIsRefusedBeforeItsBodyIsRead() {
        fixture.retainNatively(0, ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1))

        val failure = runCatching { load() }.exceptionOrNull()

        assertTrue("expected a too-large refusal, got $failure", failure is AttachmentTooLargeToPresentException)
        assertEquals("the body was copied before it was refused", 0, fixture.nativeAssetReads.get())
        assertEquals("too large offers no Retry", HtmlReaderError.Unavailable, htmlReaderError(failure))
    }

    /** The limit does not refuse a file that fits. */
    @Test
    fun fileAtTheLimitIsRead() {
        val body = ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES) { 'a'.code.toByte() }
        fixture.retainNatively(0, body)

        assertArrayEquals(body, load())
    }

    /** Loads the first attachment the way a received file's reader does. */
    private fun load(): ByteArray =
        runBlocking {
            loadTextReaderBytes(fixture.groupController(), request(0).messageIdHex, 0, reference(0), mine = false)
        }
}
