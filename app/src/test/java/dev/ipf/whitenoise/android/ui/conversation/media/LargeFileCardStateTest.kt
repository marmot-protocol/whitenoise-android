package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ATTACHMENT_PRESENTATION_MAX_BYTES
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.awaitFileCardsVisible
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A file larger than a byte-returning read may hold still lands on the device: its card settles on the file's type
 * rather than Tap to retry, both after a reader's Download and on the sender's own card, which fetches its own body
 * only once its send is delivered. The composable and controller are the production ones, only the native
 * transfer is replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class LargeFileCardStateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(
                accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                navigationGeneration = 1L,
            ),
        )
        assertFalse(fixture.state.shouldAutoDownloadMedia(MediaAutoDownloadType.Document))
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aReceivedFileOverTheReadBudgetSettlesDownloaded() {
        composeRule.setContent { WhiteNoiseTheme { LargeFileCard(mine = false) } }
        awaitDescribed(appString(R.string.media_tap_to_download))

        // "Tap to download" can be described while the card is still hidden and disabled, waiting on its off-main
        // cache probe, and a tap then does nothing — so tap only once the card is shown and enabled.
        composeRule.awaitFileCardsVisible(expectedCards = 1)
        composeRule
            .onNodeWithTag(fileAttachmentCardTestTag(request(0).messageIdHex, 0))
            .assertIsEnabled()
            .performClick()
        deliverBodyOverTheReadBudget()
        awaitDescribed(appString(R.string.attachment_type_pdf_description))
        assertNoRetry()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/large-received-file-downloaded.png")
    }

    @Test
    fun anOwnFileOverTheReadBudgetSettlesDownloaded() {
        composeRule.setContent { WhiteNoiseTheme { LargeFileCard(mine = true) } }
        deliverBodyOverTheReadBudget()
        awaitDescribed(appString(R.string.attachment_type_pdf_description))
        assertNoRetry()
    }

    /**
     * The sender's own card before its send is delivered shows Preparing, and neither it nor a tap on the card or its
     * control starts a fetch or a cancel that could only fail. Once delivered it fetches exactly once, even at epoch 0,
     * which a solo group's delivered send still carries.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anOwnFileWaitsForDeliveryInsteadOfFailing() {
        var awaitingDelivery by mutableStateOf(true)
        val soloGroupReference = pdfReference().copy(sourceEpoch = 0uL)
        val host = controller.attachmentTransferState(request(0).messageIdHex, 0, initiallyAvailable = false)
        composeRule.setContent {
            WhiteNoiseTheme { LargeFileCard(true, soloGroupReference, awaitingDelivery) }
        }
        composeRule.waitUntil(WAIT_MILLIS) { host.value != AttachmentTransferState.Resolving }
        composeRule.waitForIdle()
        assertEquals("an undelivered own file must not start a fetch", AttachmentTransferState.Remote, host.value)
        assertTrue(fixture.calls.isEmpty())
        composeRule.onNodeWithText(appString(R.string.media_preparing_attachment)).assertExists()
        assertNoRetry()
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_download)).assertCountEquals(0)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/own-large-file-awaiting-delivery.png")
        composeRule.onNodeWithTag(fileAttachmentCardTestTag(request(0).messageIdHex, 0)).performClick()
        composeRule.waitForIdle()
        assertEquals("a held card must ignore a body tap", AttachmentTransferState.Remote, host.value)
        assertTrue("a body tap on a held card must not fetch", fixture.calls.isEmpty())
        composeRule.onNodeWithContentDescription(appString(R.string.media_preparing_attachment)).performClick()
        composeRule.waitForIdle()
        assertEquals("a held card must offer no cancel", AttachmentTransferState.Remote, host.value)
        assertTrue(fixture.calls.isEmpty())
        assertFalse(controller.automaticAttachmentDownloadSuppressed(request(0).messageIdHex, 0))
        composeRule.runOnIdle { awaitingDelivery = false }
        deliverBodyOverTheReadBudget()
        awaitDescribed(appString(R.string.attachment_type_pdf_description))
        assertNoRetry()
        assertEquals("the delivered send is fetched once", 1, fixture.calls.size)
        controller.releaseAttachmentTransferState(request(0).messageIdHex, 0)
    }

    private fun deliverBodyOverTheReadBudget() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle {
            fixture.calls.single().succeed(ByteArray(ATTACHMENT_PRESENTATION_MAX_BYTES.toInt() + 1))
        }
    }

    private fun assertNoRetry() {
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
    }

    private fun awaitDescribed(description: String) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun pdfReference() = reference(0).copy(mediaType = "application/pdf", fileName = "archive.pdf")

    @Composable
    private fun LargeFileCard(
        mine: Boolean,
        reference: MediaAttachmentReferenceFfi = pdfReference(),
        awaitingDelivery: Boolean = false,
    ) {
        MediaFileBubble(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference,
            controller = controller,
            appState = fixture.state,
            senderKey = "sender",
            senderDisplayName = "Sender",
            mine = mine,
            awaitingDelivery = awaitingDelivery,
        )
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
