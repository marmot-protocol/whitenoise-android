package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * A video already on the phone, with no poster in memory, is copied out of protected storage before its tile can draw a
 * picture (#5974). A tap during that copy must open the viewer at once and leave the running copy alone: promoting the
 * tile to an interactive download would restart its copy effect and write the whole clip a second time. Covers the
 * chat bubble and the album and Shared media grid tile, over a real controller whose MDK holds the clip's bytes, with
 * only the tile's copy held open by a counting resolver. The viewer is not composed here: that it joins the tile's
 * copy rests on the materialization `SingleFlight` being keyed by the playback slot rather than by priority.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalVideoTapDuringPreparationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val copies = AtomicInteger()
    private val copyGate = CompletableDeferred<Unit>()
    private var opens = 0

    /** Puts the clip's bytes in MDK only, offline, so the tile must copy them out before it can show a poster. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.state.network.activeNetworkTypesSnapshot = emptySet<MediaAutoDownloadNetwork>()
        fixture.retainNatively(0, VIDEO_BYTES)
    }

    /** Releases a copy still held open and closes the fixture. */
    @After
    fun tearDown() {
        copyGate.complete(Unit)
        fixture.close()
    }

    /** A tap on a chat bubble while its local clip is being copied opens the viewer, and the tile copies it once. */
    @Test
    fun aBubbleTapDuringLocalPreparationOpensTheViewerAndCopiesOnce() {
        composeRule.setContent { WhiteNoiseTheme { VideoBubble() } }
        tapDuringPreparationAndAssertOneCopy {
            composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        }
    }

    /** A tap on an album or Shared media tile while its local clip is being copied opens it, and copies once. */
    @Test
    fun aGridTileTapDuringLocalPreparationOpensTheViewerAndCopiesOnce() {
        composeRule.setContent { WhiteNoiseTheme { VideoTile() } }
        tapDuringPreparationAndAssertOneCopy {
            composeRule.onNodeWithTag(TILE_TAG).performTouchInput { click() }
        }
    }

    /** Waits for the tile's copy to start, taps, and checks the open and the tile's single copy before and after. */
    private fun tapDuringPreparationAndAssertOneCopy(tap: () -> Unit) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            copies.get() == 1
        }
        tap()
        // A tap routed as a download promotes the intent and restarts the copy instead of opening.
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            opens >= 1 || copies.get() > 1
        }
        settle()
        composeRule.runOnIdle {
            assertEquals("the tap restarted the copy of a clip on the phone", 1, copies.get())
            assertEquals("one tap must open the clip once", 1, opens)
        }
        copyGate.complete(Unit)
        settle()
        composeRule.runOnIdle {
            assertEquals("the finished copy was started again", 1, copies.get())
            assertEquals("a local clip was downloaded", 0, fixture.calls.size)
        }
    }

    /** Lets off-main probes and a restarted copy effect run, so a second copy would have started by now. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Thread.sleep(SETTLE_STEP_MS)
        }
        composeRule.waitForIdle()
    }

    /** Counts each copy and holds it open until [copyGate] completes, as a long clip's copy would. */
    private val resolver: VideoViewerFileResolver = { _, _, _, _, _, _, _ ->
        copies.incrementAndGet()
        copyGate.await()
        File.createTempFile("local-video-tap", ".mp4").apply { deleteOnExit() }
    }

    /** The production chat bubble for the retained clip. */
    @androidx.compose.runtime.Composable
    private fun VideoBubble() {
        MediaVideoBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
            attachmentIndex = 0,
            reference = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4"),
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = { opens++ },
            mine = false,
            videoFileResolver = resolver,
        )
    }

    /** The production album and Shared media tile for the retained clip. */
    @androidx.compose.runtime.Composable
    private fun VideoTile() {
        MediaVideoGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4"),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = { opens++ },
            overflowCount = 0,
            modifier = Modifier.size(160.dp).testTag(TILE_TAG),
            videoFileResolver = resolver,
        )
    }

    private companion object {
        const val TILE_TAG = "local-video-tap-tile"
        const val WAIT_MILLIS = 30_000L
        const val SETTLE_ROUNDS = 10
        const val SETTLE_STEP_MS = 50L
        val VIDEO_BYTES = ByteArray(64) { it.toByte() }
    }
}
