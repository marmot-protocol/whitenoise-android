package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.media.videoFixture
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.holdAutomaticImages
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaGridTile
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTile
import dev.ipf.whitenoise.android.ui.medialibrary.SharedPhotoShare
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
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared media covers the chat, so no attachment-open destination is set there. Retry and Download on a tile must load
 * the file all the same, and Retry must be gone while it loads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedMediaRetryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val animations = InlineAnimationTestTransport()
    private var shown by mutableStateOf(true)
    private var motionEnabled by mutableStateOf(true)
    private var releaseFirstRetry: CountDownLatch? = null

    /** Installs a decoder that hands out red stills and test animations. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.enableAutomaticImages()
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by animations {
                /** Red pixels. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap = animations.pixels(Color.RED)
            },
        )
    }

    /** Drops the tile and the test decoder. */
    @After
    fun tearDown() {
        releaseFirstRetry?.countDown()
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        fixture.close()
    }

    /** A GIF that kept its picture shows it throughout. It stays still, because GIFs never move in shared media. */
    @Test
    fun retryOverAGifPictureLoadsItsFile() {
        composeRule.runOnIdle {
            val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, still, MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }
        mountTile("image/gif")
        failFetch(1)
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        retryAsFetch(2)
        failFetch(2)
        retryAsFetch(3)
        composeRule.runOnIdle { fixture.calls.last().succeed(twoFrameGif()) }
        awaitCondition { fixture.nativeAssetReads.get() > 0 }
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals(3, fixture.calls.size) }
    }

    /** A photo without a picture loads after Retry too. */
    @Test
    fun retryWithoutAPictureLoadsThePhoto() {
        mountTile("image/png")
        failFetch(1)
        composeRule.onAllNodesWithContentDescription(FILE).assertCountEquals(0)
        retryAsFetch(2)
        composeRule.runOnIdle { fixture.calls.last().succeed(twoFrameGif()) }
        awaitPicture()
        retryButtons().assertCountEquals(0)
    }

    /** While images wait for a tap, the Download arrow loads the photo, and one tap fetches it once. */
    @Test
    fun downloadLoadsAPhotoThatWaitsForATap() {
        composeRule.runOnIdle { fixture.holdAutomaticImages() }
        mountTile("image/png")
        composeRule.waitUntil(WAIT_MS) { downloadButtons().fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle { assertEquals("Nothing is fetched before a tap", 0, fixture.calls.size) }
        downloadButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().succeed(twoFrameGif()) }
        awaitPicture()
        downloadButtons().assertCountEquals(0)
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals("One tap fetches once", 1, fixture.calls.size) }
    }

    /** A cold video waits for Download even when automatic video downloads are enabled. */
    @Test
    fun coldVideoWithAutomaticVideosEnabledWaitsForDownloadAndRetry() {
        fixture.verifyVideo()
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi, true)
        fixture.state.refreshNativeAttachmentPermissions()
        assertTrue(fixture.state.shouldAutoDownloadMedia(MediaAutoDownloadType.Video))
        var opens = 0
        mountTile("video/mp4") { opens++ }
        composeRule.waitUntil(WAIT_MS) {
            downloadButtons().fetchSemanticsNodes().isNotEmpty() || fixture.automaticDemands.get() > 0
        }
        assertEquals("Browsing starts no automatic video demand", 0, fixture.automaticDemands.get())
        assertEquals(0, fixture.calls.size)

        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(MESSAGE, 0)).performClick()
        failFetch(1)
        retryButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == 2 }
        val clip = videoFixture("mp4-tagged.mp4")
        composeRule.runOnIdle { fixture.calls.last().succeed(clip) }
        composeRule.waitUntil(WAIT_MS) { buttons(R.string.reply_media_video).fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle {
            assertEquals(1, fixture.retryDemands.get())
            assertEquals("A finished download stays in Shared media", 0, opens)
        }

        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(MESSAGE, 0)).performClick()
        awaitCondition { opens == 1 }
        assertEquals(2, fixture.calls.size)
    }

    /** A retained video opens on the first tap. */
    @Test
    fun retainedVideoOpensOnFirstTapWithoutReadingItsBodyWhileBrowsing() {
        fixture.verifyVideo()
        fixture.retainNatively(0, videoFixture("mp4-tagged.mp4"))
        var opens = 0
        mountTile("video/mp4") { opens++ }
        composeRule.waitUntil(WAIT_MS) { buttons(R.string.reply_media_video).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Browsing reads the retained descriptor only", 0, fixture.nativeAssetReads.get())
        downloadButtons().assertCountEquals(0)

        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(MESSAGE, 0)).performClick()
        awaitCondition { opens == 1 }
        assertEquals(0, fixture.calls.size)
    }

    /** Tapping Retry on a second tile before the first acknowledges must still load and clear both tiles. */
    @Test
    fun retryingASecondTileDoesNotStrandTheFirstTile() {
        val share = SharedPhotoShare()
        val first =
            SharedMediaTile(MESSAGE, 0, reference(0).copy(mediaType = "image/png"), false, 1uL, "02", false)
        val second =
            SharedMediaTile(MESSAGE_TWO, 0, reference(1).copy(mediaType = "image/png"), false, 2uL, "02", false)
        composeRule.setContent {
            WhiteNoiseTheme {
                if (shown) {
                    Row {
                        Box(Modifier.size(160.dp)) { SharedMediaGridTile(first, controller, fixture.state, share) {} }
                        Box(Modifier.size(160.dp)) { SharedMediaGridTile(second, controller, fixture.state, share) {} }
                    }
                }
            }
        }
        awaitCondition { fixture.calls.size == 2 }
        composeRule.runOnIdle { fixture.calls.forEach { it.fail(IOException("offline")) } }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().size == 2 }

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releaseFirstRetry = it }
        val seen = AtomicInteger()
        fixture.onRetryDemand = {
            if (seen.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
        }
        retryButtons()[0].performClick()
        awaitCondition { entered.count == 0L }
        // The first tile's Retry hides immediately while native admission is pending, leaving the second tile's
        // Retry as the only visible Retry button.
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().size == 1 }
        retryButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == 3 }
        release.countDown()
        awaitCondition { fixture.calls.size == 4 }
        composeRule.runOnIdle {
            fixture.calls[2].succeed(twoFrameGif())
            fixture.calls[3].succeed(twoFrameGif())
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithContentDescription(FILE).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithContentDescription(FILE_TWO).fetchSemanticsNodes().isNotEmpty()
        }
        retryButtons().assertCountEquals(0)
    }

    /** Shared media keeps explicit Retry over a failed GIF still even when system animations are off. */
    @Test
    fun retryOverAGifPictureStaysAvailableWhenMotionIsOff() {
        motionEnabled = false
        composeRule.runOnIdle {
            val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, still, MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }
        mountTile("image/gif")
        failFetch(1)
        retryButtons().assertCountEquals(1)
    }

    /** Under held policy with motion off, a retained GIF still with an unreadable local body still offers Retry. */
    @Test
    fun anUnreadableGifStillUnderHeldPolicyShowsRetryWithMotionOff() {
        motionEnabled = false
        composeRule.runOnIdle {
            fixture.holdAutomaticImages()
            fixture.markRetainedBodyUnreadable(0)
            val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, still, maxEdgePx = 1, token)
        }
        mountTile("image/gif")
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle { assertEquals("held policy must not fetch before a tap", 0, fixture.calls.size) }
    }

    /** Tapping Retry hides the Retry button immediately while native admission is still pending acknowledgement. */
    @Test
    fun retryHidesImmediatelyWhileNativeAdmissionIsPending() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.onRetryDemand = {
            entered.countDown()
            assertTrue(release.await(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
        }
        mountTile("image/png")
        failFetch(1)
        retryButtons().onFirst().performClick()
        try {
            awaitCondition { entered.count == 0L }
            composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
            assertEquals("native demand has not acknowledged yet", 1, fixture.calls.size)
        } finally {
            release.countDown()
        }
        awaitCondition { fixture.calls.size == 2 }
    }

    /** Waits until the tile shows its picture. */
    private fun awaitPicture() =
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithContentDescription(FILE).fetchSemanticsNodes().isNotEmpty()
        }

    /** Fails the nth fetch as a lost connection does, and waits for the tile to offer Retry. */
    private fun failFetch(count: Int) {
        awaitCondition { fixture.calls.size == count }
        composeRule.runOnIdle { fixture.calls.last().fail(IOException("offline")) }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isNotEmpty() }
    }

    /**
     * Taps Retry and waits until the button is gone and the tile itself has asked for the file while the nth fetch is
     * still running. Retry starts the fetch before the tile looks for the file. If the test finishes the fetch first,
     * the tile finds the file already on the device and rightly does not read it, so the test has nothing to observe.
     */
    private fun retryAsFetch(count: Int) {
        val asked = fixture.explicitDemands.get()
        retryButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == count && fixture.explicitDemands.get() > asked }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
    }

    /** Every Retry button on screen. */
    private fun retryButtons() = buttons(R.string.media_tap_to_retry)

    /** Every Download button on screen. */
    private fun downloadButtons() = buttons(R.string.media_tap_to_download)

    /** Every node that an app string describes. */
    private fun buttons(id: Int) =
        composeRule.onAllNodesWithContentDescription(
            ApplicationProvider.getApplicationContext<android.content.Context>().getString(id),
        )

    /** Polls [condition] on the main thread. */
    private fun awaitCondition(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.runOnIdle(condition)
        }

    /** Mounts the production shared media tile. */
    private fun mountTile(
        mediaType: String,
        onOpen: () -> Unit = {},
    ) {
        val share = SharedPhotoShare()
        val video = mediaType.startsWith("video/")
        val reference = reference(0).copy(mediaType = mediaType, fileName = if (video) "clip.mp4" else FILE)
        val tile = SharedMediaTile(MESSAGE, 0, reference, false, 1uL, "02", video)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motionEnabled) {
                    if (shown) {
                        Box(Modifier.size(240.dp)) {
                            SharedMediaGridTile(tile, controller, fixture.state, share) { onOpen() }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val MESSAGE = request(0).messageIdHex
        val MESSAGE_TWO = request(1).messageIdHex
        val FILE = reference(0).fileName
        val FILE_TWO = reference(1).fileName
        const val WAIT_MS = 10_000L
    }
}
