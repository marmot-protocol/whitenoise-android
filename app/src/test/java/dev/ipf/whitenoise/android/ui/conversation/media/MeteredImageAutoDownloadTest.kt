package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaPng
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
 * Counts the network-capable transfers the production image bubble actually starts on a metered
 * connection under the shipped default (#2699).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeteredImageAutoDownloadTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        fixture =
            MediaDownloadIntegrationFixture(
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = "synthetic-account-id")),
            )
        controller = fixture.groupController()
        activeNetworks(setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered))
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    /** Composition, recomposition and a later metered capability update all transfer nothing. */
    @Test
    fun defaultMeteredPolicyStartsNoTransfer() {
        var revision by mutableIntStateOf(0)
        composeRule.setContent { WhiteNoiseTheme { Bubble(revision) } }
        composeRule.waitForIdle()
        assertEquals(0, fixture.calls.size)
        composeRule.runOnIdle { revision++ }
        composeRule.waitForIdle()
        assertEquals(0, fixture.calls.size)

        // A capability update that adds Wi-Fi while the connection stays metered changes nothing:
        // the most-restrictive rule still denies it.
        composeRule.runOnIdle {
            activeNetworks(setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Metered))
            revision++
        }
        composeRule.waitForIdle()
        assertEquals(0, fixture.calls.size)
        awaitDownloadAffordance()
    }

    @Test
    fun cachedImageRendersOnMeteredWithoutATransfer() {
        fixture.disk.put(request(0).cacheKey(), imageBytes())
        fixture.reopenDisk()
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, fixture.calls.size)
    }

    @Test
    fun manualRequestStillReachesTheNetworkOnMetered() {
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.waitForIdle()
        assertEquals(0, fixture.calls.size)
        awaitDownloadAffordance()
        assertFalse(fixture.state.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
        assertTrue(
            attachmentTransferAllowsNetwork(
                intent = AttachmentMaterializationIntent.Interactive,
                automaticNetworkAllowed = false,
            ),
        )
        assertFalse(
            attachmentTransferAllowsNetwork(
                intent = AttachmentMaterializationIntent.Automatic,
                automaticNetworkAllowed = false,
            ),
        )
    }

    @Test
    fun explicitMeteredOptInTransfersAutomatically() {
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, true)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Mobile, true)
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        assertEquals(1, fixture.calls.size)
    }

    /** A grid tile shares the bubble's holder, so the default metered policy also leaves it untransferred. */
    @Test
    fun gridTileOnMeteredStartsNoTransferUntilOptIn() {
        composeRule.setContent { WhiteNoiseTheme { Tile() } }
        composeRule.waitForIdle()
        assertEquals(0, fixture.calls.size)
        awaitDownloadAffordance()
        assertEquals(0, fixture.calls.size)
    }

    @Test
    fun gridTileTransfersAutomaticallyAfterMeteredOptIn() {
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, true)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Mobile, true)
        composeRule.setContent { WhiteNoiseTheme { Tile() } }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        assertEquals(1, fixture.calls.size)
    }

    @Composable
    private fun Bubble(revision: Int = 0) {
        MediaImageBubble(
            item =
                localTimelineMessage(
                    timelineAppMessage(request(0).messageIdHex).copy(plaintext = "Synthetic revision $revision"),
                ),
            reference = reference(0).copy(),
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )
    }

    @Composable
    private fun Tile() {
        MediaImageGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = {},
            overflowCount = 0,
        )
    }

    private fun activeNetworks(networks: Set<MediaAutoDownloadNetwork>) {
        val network = fixture.state.network
        network.hasActiveNetworkSnapshot = true
        network.activeNetworkTypesSnapshot = networks
        network.validatedInternetNetworks.update(1L, available = true)
        network.noteUsableValidatedInternetSnapshot()
    }

    /** Download is offered once the host and MDK probes have answered that nothing is retained locally. */
    private fun awaitDownloadAffordance() {
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(downloadLabel()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(downloadLabel()).assertIsDisplayed()
    }

    private fun downloadLabel(): String =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getString(R.string.media_tap_to_download)

    /** Generates valid pixels so the cached case exercises the real off-main decoder. */
    private fun imageBytes() = msgMediaPng()

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
