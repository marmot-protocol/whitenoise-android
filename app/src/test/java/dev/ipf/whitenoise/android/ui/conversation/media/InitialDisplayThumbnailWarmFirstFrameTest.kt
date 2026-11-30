package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.initialPresentationThumbnailTargets
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.warmInitialDisplayThumbnails
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardTimelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The first page's thumbnail warm puts a persisted display thumbnail in memory before the route opens, so the image
 * bubble's very first frame shows it, with no tint or thumbhash frame in between, after a process start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InitialDisplayThumbnailWarmFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** A real controller and host cache over a network-free native boundary; automatic downloads stay off. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
    }

    /** Ends the warm scope and removes the fixture's private caches. */
    @After
    fun tearDown() {
        warmScope.cancel()
        fixture.close()
    }

    /** Control: without the warm, a cold process composes the bubble's first frame without its image. */
    @Test
    fun coldBubbleFirstFrameHasNoImageWithoutTheWarm() {
        seedDisplayThumbnail()
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }

        composeRule.onNodeWithContentDescription(reference(0).fileName).assertDoesNotExist()
        composeRule.mainClock.autoAdvance = true
    }

    /** After the warm, the bubble's first composition reads the thumbnail from memory and shows it at once. */
    @Test
    fun warmedThumbnailIsOnTheBubblesFirstFrame() {
        seedDisplayThumbnail()
        warm()
        assertNotNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onNodeWithContentDescription(reference(0).fileName).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.media_tap_to_download)).assertDoesNotExist()
        composeRule.mainClock.autoAdvance = true
        assertEquals(0, fixture.nativeAssetReads.get())
        assertEquals(0, fixture.calls.size)
    }

    /** An original MDK no longer retains keeps its derivative out of memory, exactly as the bubble's own read does. */
    @Test
    fun aCleanedOriginalIsNotWarmed() {
        seedDisplayThumbnail()
        fixture.setNativePhase(0, AttachmentTransferStateFfi.CLEANED_BY_SETTING)
        warm()

        assertNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))
        assertEquals(0, fixture.nativeAssetReads.get())
        assertEquals(0, fixture.calls.size)
    }

    /** A conversation of an account that is not active reads nothing, as its bubbles do not. */
    @Test
    fun aNonActiveAccountIsNotWarmed() {
        seedDisplayThumbnail()
        fixture.activateAccount("another-synthetic-account")
        warm()

        assertNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))
    }

    /** Runs the production warm for one received image row on the main thread, as the controller does. */
    private fun warm() {
        val targets = initialPresentationThumbnailTargets(rows())
        val job = warmScope.launch { controller.warmInitialDisplayThumbnails(targets) }
        composeRule.waitUntil(10_000) { job.isCompleted }
    }

    /** One received row carrying the synthetic image as an accepted attachment. */
    private fun rows(): List<TimelineMessageRecordFfi> =
        listOf(
            eventCardTimelineRecord(request(0).messageIdHex, "").copy(
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                media = MessageAttachments.acceptedOutcomes(listOf(reference(0))),
            ),
        )

    /** Writes a synthetic persisted derivative that MDK reports as retained. */
    private fun seedDisplayThumbnail() {
        fixture.setNativePhase(0, AttachmentTransferStateFfi.READY)
        val source =
            DisplayThumbnailSource(request(0).cacheKey(), reference(0).sourceEpoch, reference(0).ciphertextSha256)
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.MAGENTA)
        runBlocking(Dispatchers.IO) {
            fixture.thumbnails.write(
                source,
                MediaThumbnail(bitmap, MediaPipeline.THUMBNAIL_MAX_EDGE_PX),
                fixture.thumbnails.captureGeneration(source),
            )
        }
    }

    /** The shipping image bubble for the synthetic received row. */
    @Composable
    private fun Bubble() {
        MediaImageBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
            reference = reference(0),
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )
    }
}
