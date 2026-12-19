package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.putTimelineRecord
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.awaitFileCardActionsReady
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A file card follows MDK's transfer of its attachment whoever started it, before or after the card opened (#4902).
 * The composable and controller are the production ones; only the native boundary is replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class FileCardNativeWatchTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Uses the real controller on a visible conversation whose documents never download automatically. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(
                accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                navigationGeneration = 1L,
            ),
        )
        assertFalse(fixture.state.shouldAutoDownloadMedia(MediaAutoDownloadType.Document))
        // A card's native reads need its row's source event, which a projected timeline row carries.
        val row = projectedTimelineMessage(timelineAppMessage(request(0).messageIdHex))
        controller.putTimelineRecord(
            request(0).messageIdHex,
            requireNotNull(row.projected).copy(sourceMessageIdHex = qualifiedRequest(0).sourceMessageIdHex),
        )
    }

    /** Cancels fixture transfers and removes its private temporary cache. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /**
     * A download MDK is already running when the card opens, which notification work can leave with no Android owner,
     * shows its progress.
     */
    @Test
    fun aCardShowsATransferItDidNotStart() {
        startNativeTransfer()

        composeRule.setContent { WhiteNoiseTheme { FileCard() } }

        awaitProgress()
        fixture.calls.single().succeed(ByteArray(PAYLOAD_BYTES))
    }

    /**
     * A download another owner starts after the card opened, as Save does, reaches the card: its transfer feed is
     * already open and picks the new job up, and when the body arrives the card shows the file as downloaded.
     */
    @Test
    fun aTransferStartedAfterTheCardOpenedReachesIt() {
        composeRule.setContent { WhiteNoiseTheme { FileCard() } }
        awaitDescribed(text(R.string.media_tap_to_download))
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.nativeSubscriptions.get() > 0
        }

        startNativeTransfer()

        val started = fixture.calls.single()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            started.observed.isCompleted
        }
        started.succeed(ByteArray(PAYLOAD_BYTES))

        awaitDescribed(text(R.string.attachment_type_pdf_description))
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.activeNativeSubscriptions.get() == 0
        }
        assertEquals(
            "completed file card must close its native transfer feed",
            0,
            fixture.activeNativeSubscriptions.get(),
        )
    }

    /** An already-downloaded file card holds zero native transfer subscriptions (#4902). */
    @Test
    fun alreadyAvailableCardOpensNoNativeSubscription() {
        startNativeTransfer()
        fixture.calls.single().succeed(ByteArray(PAYLOAD_BYTES))

        composeRule.setContent { WhiteNoiseTheme { FileCard() } }

        composeRule.awaitFileCardActionsReady(expectedCards = 1)
        awaitDescribed(text(R.string.attachment_type_pdf_description))
        composeRule.waitForIdle()
        assertEquals(0, fixture.nativeSubscriptions.get())
    }

    /** An undelivered own file card has no native target yet and holds zero native subscriptions (#4902). */
    @Test
    fun undeliveredOwnFileCardOpensNoNativeSubscription() {
        composeRule.setContent { WhiteNoiseTheme { FileCard(mine = true, awaitingDelivery = true) } }
        composeRule.waitForIdle()
        assertEquals(0, fixture.nativeSubscriptions.get())
    }

    /** Starts MDK's download of the fixture's first attachment directly, as an owner other than this card does. */
    private fun startNativeTransfer() {
        val native = qualifiedRequest(0)
        val target = AttachmentLocalTargetFfi(native.messageIdHex, checkNotNull(native.sourceMessageIdHex), 0u)
        runBlocking {
            fixture.state.marmotIo { requestExplicitAttachment(native.accountRef, native.groupIdHex, target) }
        }
    }

    /** Waits until the card describes download progress: a body of unknown size, by the bytes received so far. */
    private fun awaitProgress() {
        val progress = text(R.string.media_download_body_unknown).substringAfter("%1\$s")
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasContentDescription(progress, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** The fixture's first attachment, as a projected PDF document. */
    @androidx.compose.runtime.Composable
    private fun FileCard(
        mine: Boolean = false,
        awaitingDelivery: Boolean = false,
    ) {
        MediaFileBubble(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "application/pdf", fileName = "report.pdf"),
            controller = controller,
            appState = fixture.state,
            senderKey = "sender",
            senderDisplayName = "Sender",
            mine = mine,
            awaitingDelivery = awaitingDelivery,
        )
    }

    /** Waits until some node is described exactly as [description]. */
    private fun awaitDescribed(description: String) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Localized text for a string resource. */
    private fun text(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private companion object {
        const val WAIT_MILLIS = 10_000L
        const val PAYLOAD_BYTES = 64
    }
}
