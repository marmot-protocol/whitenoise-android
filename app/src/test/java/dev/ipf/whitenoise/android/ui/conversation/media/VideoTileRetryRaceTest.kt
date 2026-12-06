package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.NotificationSuppression
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.requestAttachmentRetry
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.io.IOException

/**
 * Native failure and a tile's old plaintext waiter may arrive on opposite sides of the user's Retry. A tap or Retry
 * on a video that is not on the device only downloads it in place; only a later tap opens it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoTileRetryRaceTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val request = MediaDownloadIntegrationFixture.request(0)
    private val reference =
        MediaDownloadIntegrationFixture.reference(0).copy(mediaType = "video/mp4", fileName = "clip.mp4")
    private val oldResult = CompletableDeferred<File>()
    private val sharedLoad = SingleFlight<Unit, File>()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private lateinit var readyFile: File
    private var resolutions = 0
    private var opens = 0
    private var cacheProbe by mutableStateOf<VideoAttachmentCacheProbe>(::cachedVideoAttachmentFile)

    /** Retains a native Failed snapshot while deliberately delaying its old plaintext waiter. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller =
            ConversationController(
                fixture.state,
                conversationTimelineTestGroup().copy(groupIdHex = request.groupIdHex),
            )
        WhiteNoiseAppState::class.java.getDeclaredField("suppression").apply { isAccessible = true }.set(
            fixture.state,
            NotificationSuppression().onForeground().onActiveConversation(request.groupIdHex, request.accountRef),
        )
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(request.accountRef, request.groupIdHex, navigationGeneration = 1L),
        )
        runBlocking { fixture.state.requestAttachmentRetry(request) }
        // Native progress can report failure before the independently observed plaintext result finishes.
        fixture.calls.single().failure = IOException("old native attempt failed")
        readyFile = File.createTempFile("video-retry-", ".mp4", context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
    }

    /** Releases a deliberately held result before disposing this test's controller and native boundary. */
    @After
    fun tearDown() {
        oldResult.completeExceptionally(IOException("fixture closed"))
        controller.onCleared()
        fixture.close()
        readyFile.delete()
    }

    /** A native Retry restarts the single-video waiter even before its local failure flag arrives. */
    @Test
    fun bubbleRetryBeforeLocalFailureReplacesOldWaiter() = assertRetry(album = false, lateFailure = true)

    /** Album videos obey the same ordering contract as single-video bubbles. */
    @Test
    fun albumRetryBeforeLocalFailureReplacesOldWaiter() = assertRetry(album = true, lateFailure = true)

    /** An already-delivered local failure still admits exactly one native retry. */
    @Test
    fun bubbleRetryAfterLocalFailureAdmitsOnce() = assertRetry(album = false, lateFailure = false)

    /** Album retries cannot admit twice when both native and local failure are visible. */
    @Test
    fun albumRetryAfterLocalFailureAdmitsOnce() = assertRetry(album = true, lateFailure = false)

    /** Rejected admission must retain the failed bubble and must neither open a viewer nor start another waiter. */
    @Test
    fun bubbleRejectedRetryDoesNotRestartOrOpen() = assertRejectedRetry(album = false)

    /** Rejected admission has the same no-handoff guarantee for album tiles. */
    @Test
    fun albumRejectedRetryDoesNotRestartOrOpen() = assertRejectedRetry(album = true)

    /**
     * A failed clip whose file is back on the device shows Retry on its disc: the disc is the one 48 dp Retry button,
     * and pressing it re-fetches the clip rather than opening it (#4850).
     */
    @Test
    fun bubblePlaybackFailureDiscIsOneRetryButton() {
        hostAndStart(album = false)
        composeRule.runOnIdle { oldResult.completeExceptionally(IOException("old local failure")) }
        // The file reaches the cache without clearing the failure, so the disc, not the transfer control, offers it.
        cacheProbe = { _, _, _, _ -> readyFile }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            shows(R.string.video_failed)
        }
        assertDiscIsOneRetryButton(request.messageIdHex, text(R.string.video_failed))
        disc(request.messageIdHex).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.retryDemands.get() == 1
        }
        composeRule.runOnIdle { assertEquals("Retry opened the video", 0, opens) }
    }

    /** A failed send's disc is the one 48 dp Retry button, and a press or a corner tap retries the upload (#4850). */
    @Test
    fun bubbleUploadFailureDiscIsOneRetryButton() {
        val messageIdHex = MediaDownloadIntegrationFixture.request(1).messageIdHex
        var uploadRetries = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaVideoBubble(
                    item = localTimelineMessage(timelineAppMessage(messageIdHex)),
                    attachmentIndex = 0,
                    reference = MediaDownloadIntegrationFixture.reference(1).copy(mediaType = "video/mp4"),
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { opens++ },
                    mine = true,
                    uploadFailed = true,
                    onRetryUpload = { uploadRetries++ },
                )
            }
        }
        composeRule.waitForIdle()
        assertDiscIsOneRetryButton(messageIdHex, text(R.string.media_upload_failed))
        disc(messageIdHex).performSemanticsAction(SemanticsActions.OnClick)
        // A corner of the 48 dp target lies outside the drawn disc, and still retries.
        val corner = with(composeRule.density) { 2.dp.toPx() }
        disc(messageIdHex).performTouchInput { click(Offset(corner, corner)) }
        composeRule.runOnIdle {
            assertEquals(2, uploadRetries)
            assertEquals(0, opens)
        }
    }

    /**
     * Forces the old result to arrive before or after admission, then checks that the retried download lands in place
     * without opening, and that the next tap opens it once without another retry.
     */
    private fun assertRetry(
        album: Boolean,
        lateFailure: Boolean,
    ) {
        hostAndStart(album)
        if (!lateFailure) {
            composeRule.runOnIdle { oldResult.completeExceptionally(IOException("old local failure")) }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithContentDescription(text(R.string.media_tap_to_retry)).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.retryDemands.get() == 1
        }
        if (lateFailure) {
            composeRule.runOnIdle { oldResult.completeExceptionally(IOException("late old local failure")) }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            shows(R.string.reply_media_video)
        }
        composeRule.onNodeWithContentDescription(text(R.string.reply_media_video)).assertIsDisplayed()
        // The tile retires the durable download intent in a coroutine after it shows the file, so wait for that.
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            !controller.hasAttachmentDownloadIntent(request.messageIdHex, 0)
        }
        composeRule.runOnIdle {
            assertEquals("the retry was admitted more than once", 1, fixture.retryDemands.get())
            assertEquals("the retried download opened the video", 0, opens)
            assertEquals("the retry did not replace the old waiter exactly once", 2, resolutions)
            assertFalse(controller.hasAttachmentDownloadIntent(request.messageIdHex, 0))
        }
        // The old progress observer still reports Failed; a verified local Open must not admit another retry.
        tapVideo(album)
        // The tile checks its file off the main thread before it opens, so the open is awaited, then counted.
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            opens >= 1
        }
        composeRule.runOnIdle {
            assertEquals("the next tap must open the video exactly once", 1, opens)
            assertEquals(1, fixture.retryDemands.get())
            assertEquals(2, resolutions)
        }
    }

    /** Rejects the native command after presentation and proves that rejection cannot create a new loader. */
    private fun assertRejectedRetry(album: Boolean) {
        hostAndStart(album)
        fixture.explicitDemandFailure = IOException("retry rejected")
        composeRule.onNodeWithContentDescription(text(R.string.media_tap_to_retry)).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.retryDemands.get() == 1 &&
                fixture.state.attachmentUserActions.pendingRetries.value
                    .isEmpty()
        }
        composeRule.runOnIdle {
            assertEquals(0, opens)
            assertEquals(1, resolutions)
        }
        composeRule.onNodeWithContentDescription(text(R.string.media_tap_to_retry)).assertIsDisplayed()
    }

    /** Runs a real production tile with only file materialization held at a controlled coroutine boundary. */
    private fun hostAndStart(album: Boolean) {
        val resolver: VideoViewerFileResolver = { _, _, _, _, _, _, _ ->
            sharedLoad.run(Unit) {
                resolutions++
                if (resolutions == 1) oldResult.await() else readyFile
            }
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                if (album) {
                    MediaVideoGridTile(
                        messageIdHex = request.messageIdHex,
                        attachmentIndex = 0,
                        reference = reference,
                        controller = controller,
                        appState = fixture.state,
                        mine = false,
                        onTap = { opens++ },
                        overflowCount = 0,
                        modifier = Modifier.size(160.dp).testTag(TILE_TAG),
                        videoFileResolver = resolver,
                    )
                } else {
                    MediaVideoBubble(
                        item = localTimelineMessage(timelineAppMessage(request.messageIdHex)),
                        attachmentIndex = 0,
                        reference = reference,
                        controller = controller,
                        appState = fixture.state,
                        mine = false,
                        onOpenConversationMedia = { opens++ },
                        videoFileResolver = resolver,
                        cacheFileProbe = cacheProbe,
                    )
                }
            }
        }
        // A tap while the off-main cache probe is unresolved deliberately starts nothing.
        composeRule.waitUntil(WAIT_MILLIS) { shows(R.string.media_tap_to_download) }
        tapVideo(album)
        composeRule.waitUntil(WAIT_MILLIS) { resolutions == 1 && shows(R.string.media_tap_to_retry) }
        composeRule.runOnIdle { assertEquals("a download tap opened the video", 0, opens) }
    }

    /** Taps the same affordance that downloads a video not on the device and opens one that is. */
    private fun tapVideo(album: Boolean) {
        if (album) {
            composeRule.onNodeWithTag(TILE_TAG).performTouchInput { click() }
        } else {
            composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request.messageIdHex, 0)).performClick()
        }
    }

    /** The video's play disc, merged with the glyph it labels. */
    private fun disc(messageIdHex: String) = composeRule.onNodeWithTag(videoAttachmentOpenTestTag(messageIdHex, 0))

    /** The disc is a 48 dp Retry button labelled with [description], and nothing inside it takes a click of its own. */
    private fun assertDiscIsOneRetryButton(
        messageIdHex: String,
        description: String,
    ) {
        disc(messageIdHex).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val config = disc(messageIdHex).fetchSemanticsNode().config
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        assertEquals(text(R.string.retry), config[SemanticsActions.OnClick].label)
        assertTrue(description in config[SemanticsProperties.ContentDescription])
        val discTag = videoAttachmentOpenTestTag(messageIdHex, 0)
        composeRule
            .onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(discTag)), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    /** Queries the current accessible tile state without relying on elapsed animation time. */
    private fun shows(id: Int): Boolean {
        val nodes = composeRule.onAllNodesWithContentDescription(text(id))
        return nodes.fetchSemanticsNodes().isNotEmpty()
    }

    /** Uses the same localized strings as the production affordances. */
    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val TILE_TAG = "video-retry-tile"

        /**
         * Wall-clock bound for the tile's off-main file work. A cold start on a loaded CI runner timed out at ten
         * seconds while the same steps take about 0.1 s locally, so a passing run never waits this long.
         */
        const val WAIT_MILLIS = 30_000L
    }
}
