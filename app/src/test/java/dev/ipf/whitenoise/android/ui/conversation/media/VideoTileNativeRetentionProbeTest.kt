package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A video that MDK retains but Android's own cache does not (a sent clip too large for the host cache, after a
 * restart) must not offer Download while the off-main MDK retention check is still running. The tile shows its
 * opening ring until that check answers, then materializes the retained bytes; a clip MDK does not hold still offers
 * Download once the check answers. The hosted attachment fixture caught the flash on a 24 MiB sent video.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class VideoTileNativeRetentionProbeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val materializations = AtomicInteger()
    private val probeEntered = CountDownLatch(1)
    private val probeRelease = CountDownLatch(1)

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.state.network.activeNetworkTypesSnapshot = emptySet<MediaAutoDownloadNetwork>()
        // Holds MDK's retained-copy answer off Main, as a cold native runtime does after a restart.
        fixture.onLocalAssetProbe = {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                probeEntered.countDown()
                check(probeRelease.await(20, TimeUnit.SECONDS)) { "MDK retention probe was not released" }
            }
        }
    }

    @After
    fun tearDown() {
        probeRelease.countDown()
        fixture.close()
    }

    @Test
    fun gridRetainedVideoNeverOffersDownloadWhileMdkIsAsked() = exercise(bubble = false, retained = true)

    @Test
    fun bubbleRetainedVideoNeverOffersDownloadWhileMdkIsAsked() = exercise(bubble = true, retained = true)

    @Test
    fun gridVideoMdkDoesNotHoldOffersDownloadAfterTheAnswer() = exercise(bubble = false, retained = false)

    @Test
    fun bubbleVideoMdkDoesNotHoldOffersDownloadAfterTheAnswer() = exercise(bubble = true, retained = false)

    private fun exercise(
        bubble: Boolean,
        retained: Boolean,
    ) {
        if (retained) fixture.retainNatively(0, VIDEO_BYTES)
        composeRule.setContent { WhiteNoiseTheme { if (bubble) VideoBubble() else VideoTile() } }
        assertTrue("the tile asks MDK", probeEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
        // Let the host cache probe answer its miss while MDK's answer is still held.
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            assertEquals("no Download while MDK is asked", 0, nodes(R.string.media_tap_to_download))
            Thread.sleep(SETTLE_STEP_MS)
        }
        assertEquals("the opening ring holds the tile", 1, nodes(R.string.media_opening))
        probeRelease.countDown()
        if (retained) {
            composeRule.waitUntil(WAIT_MS) {
                assertEquals("no Download after MDK answers", 0, nodes(R.string.media_tap_to_download))
                materializations.get() >= 1
            }
        } else {
            composeRule.waitUntil(WAIT_MS) { nodes(R.string.media_tap_to_download) > 0 }
            assertEquals(0, materializations.get())
        }
        assertEquals("no remote transfer", 0, fixture.calls.size)
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(0, fixture.explicitDemands.get())
    }

    private fun nodes(resource: Int): Int =
        composeRule
            .onAllNodesWithContentDescription(
                ApplicationProvider.getApplicationContext<Context>().getString(resource),
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            .size

    @Composable
    private fun VideoTile() {
        MediaVideoGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4"),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = {},
            overflowCount = 0,
            modifier = Modifier.size(160.dp),
            videoFileResolver = { _, _, _, _, _, _, _ -> materialized() },
        )
    }

    @Composable
    private fun VideoBubble() {
        MediaVideoBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
            attachmentIndex = 0,
            reference = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4"),
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
            modifier = Modifier.size(160.dp),
            videoFileResolver = { _, _, _, _, _, _, _ -> materialized() },
        )
    }

    private fun materialized(): java.io.File {
        materializations.incrementAndGet()
        return java.io.File
            .createTempFile("native-retained-probe", ".bin")
            .apply { deleteOnExit() }
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val SETTLE_ROUNDS = 10
        const val SETTLE_STEP_MS = 50L
        val VIDEO_BYTES = ByteArray(64) { it.toByte() }
    }
}
