package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.awaitFileCardActionsReady
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Retry in a reader that a file card opened, over a real controller. Only the native boundary is replaced, and like
 * MarmotKit it keeps a failed download failed until it is asked to download the file again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class FileCardReaderRetryTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Shows a downloaded file in the visible conversation. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.markConversationVisible()
        fixture.verifyHtml()
        fixture.retainNatively(0, BODY.toByteArray())
    }

    /** Closes the fixture's caches and scopes. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** A page whose download failed is downloaded again by one Retry and then shown. */
    @Test
    fun retryInTheHtmlReaderRestartsTheDownload() {
        failInReader(mediaType = "text/html", fileName = "page.html")
        retryAndDeliver()

        compose.onNodeWithText(context.getString(R.string.document_source)).performClick()
        awaitText(BODY)
    }

    /** The text reader restarts its failed download the same way. */
    @Test
    fun retryInTheTextReaderRestartsTheDownload() {
        failInReader(mediaType = "text/plain", fileName = "notes.txt")
        retryAndDeliver()

        awaitText(BODY)
    }

    /** Opens a card whose file was evicted after the card showed it, and fails the download the reader starts. */
    private fun failInReader(
        mediaType: String,
        fileName: String,
    ) {
        val file = reference(0).copy(mediaType = mediaType, fileName = fileName)
        val controller = fixture.groupController()
        // A reader closes itself unless its message is still in the chat with this exact file.
        applyProjection(
            controller,
            projectedMediaMessage(1u, file).copy(
                messageIdHex = qualifiedRequest(0).messageIdHex,
                sourceMessageIdHex = checkNotNull(qualifiedRequest(0).sourceMessageIdHex),
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                direction = "received",
            ),
        )
        compose.setContent {
            WhiteNoiseTheme {
                MediaFileBubble(
                    messageIdHex = qualifiedRequest(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = file,
                    controller = controller,
                    appState = fixture.state,
                    senderKey = "sender",
                    senderDisplayName = "Sender",
                    mine = false,
                )
            }
        }
        compose.awaitFileCardActionsReady(expectedCards = 1)
        fixture.evictNativeAsset(0)
        compose.onNodeWithTag(fileAttachmentCardTestTag(qualifiedRequest(0).messageIdHex, 0)).performClick()
        awaitCalls(1)
        fixture.calls.single().fail(IOException("relay unavailable"))
        awaitText(context.getString(R.string.retry))
        assertEquals(0, fixture.retryDemands.get())
    }

    /** Taps Retry, which must ask for the file again exactly once, and lets that download arrive. */
    private fun retryAndDeliver() {
        compose.onNodeWithText(context.getString(R.string.retry)).performClick()
        awaitCalls(2)
        assertEquals("one Retry restarts the download once", 1, fixture.retryDemands.get())
        fixture.calls.last().succeed(BODY.toByteArray())
        compose.waitUntil(WAIT_MILLIS) {
            compose.waitForIdle()
            compose.onAllNodesWithText(context.getString(R.string.retry)).fetchSemanticsNodes().isEmpty()
        }
    }

    /** Waits until MarmotKit was asked to start [count] downloads. */
    private fun awaitCalls(count: Int) =
        compose.waitUntil(WAIT_MILLIS) {
            compose.waitForIdle()
            fixture.calls.size == count
        }

    /** Waits for [text], because files are read off the main thread, which Compose idleness ignores. */
    private fun awaitText(text: String) =
        compose.waitUntil(WAIT_MILLIS) {
            compose.waitForIdle()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }

    private companion object {
        const val BODY = "<h1>Day overview</h1>"
        const val WAIT_MILLIS = 10_000L
    }
}
