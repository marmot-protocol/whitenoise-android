package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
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
import dev.ipf.whitenoise.android.state.timelineAppMessage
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
 * A file card watches MDK's transfer feed only while a transfer is under way (#4902). An idle card the cache cannot
 * fill reads its native phase once and opens no feed. A transfer another owner started, such as a notification's
 * download, is still shown with its progress once that read finds it. The composable and controller are the
 * production ones; only the native boundary is replaced.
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
        controller.timelineRecords[request(0).messageIdHex] =
            requireNotNull(row.projected).copy(sourceMessageIdHex = qualifiedRequest(0).sourceMessageIdHex)
    }

    /** Cancels fixture transfers and removes its private temporary cache. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** An idle card offers Download after its one read and holds no transfer feed. */
    @Test
    fun anIdleCardOpensNoTransferFeed() {
        composeRule.setContent { WhiteNoiseTheme { FileCard() } }

        awaitDescribed(text(R.string.media_tap_to_download))
        composeRule.waitForIdle()
        assertEquals("an idle card holds no feed", 0, fixture.nativeSubscriptions.get())
    }

    /**
     * A download MDK is already running when the card opens, which notification work can leave with no Android owner,
     * shows its progress and is watched.
     */
    @Test
    fun aCardShowsATransferItDidNotStart() {
        val native = qualifiedRequest(0)
        val target = AttachmentLocalTargetFfi(native.messageIdHex, checkNotNull(native.sourceMessageIdHex), 0u)
        runBlocking {
            fixture.state.marmotIo { requestExplicitAttachment(native.accountRef, native.groupIdHex, target) }
        }

        composeRule.setContent { WhiteNoiseTheme { FileCard() } }

        // A body of unknown size describes its progress by the bytes received so far.
        val progress = text(R.string.media_download_body_unknown).substringAfter("%1\$s")
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasContentDescription(progress, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("the card watches the running transfer", 1, fixture.nativeSubscriptions.get())
        fixture.calls.single().succeed(ByteArray(PAYLOAD_BYTES))
    }

    /** A download that failed before the card opened shows as failed, so the first tap retries it, with no feed. */
    @Test
    fun aCardShowsAFailureFromBeforeItOpened() {
        fixture.setNativePhase(0, AttachmentTransferStateFfi.FAILED)

        composeRule.setContent { WhiteNoiseTheme { FileCard() } }

        awaitDescribed(text(R.string.media_tap_to_retry))
        assertEquals("a finished transfer holds no feed", 0, fixture.nativeSubscriptions.get())
    }

    /** The fixture's first attachment, received, as a projected PDF document. */
    @androidx.compose.runtime.Composable
    private fun FileCard() {
        MediaFileBubble(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "application/pdf", fileName = "report.pdf"),
            controller = controller,
            appState = fixture.state,
            senderKey = "sender",
            senderDisplayName = "Sender",
            mine = false,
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
