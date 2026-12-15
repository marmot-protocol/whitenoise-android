package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AnimationSourceFixtures.gif
import dev.ipf.whitenoise.android.media.AnimationSourceFixtures.gifFrame
import dev.ipf.whitenoise.android.media.AnimationTermination
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PreemptibleAnimation
import dev.ipf.whitenoise.android.media.admitAttachmentAnimation
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayOutputStream
import java.io.Closeable

/**
 * Verifies #5365 end-to-end across bubble loading, fullscreen viewer paging, explicit single-pass Play,
 * completion/backgrounding/page-leave retirement, system animation settings, and Save of over-ceiling GIFs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerGifBudgetPlaybackTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private lateinit var spy: SpyDecodeTransport
    private var opens = 0

    @Before
    fun setUp() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        spy = SpyDecodeTransport()
        IsolatedMediaDecoder.installTestTransport(spy)
        opens = 0
    }

    @After
    fun tearDown() {
        IsolatedMediaDecoder.installTestTransport(null)
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        fixture.close()
    }

    @Test
    fun bubbleRoutesOverAutomaticBudgetGifToPreviewLimitWithBothDecodersIdle() {
        val reportedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() })
        fixture.enableAutomaticImages()
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaImageBubble(
                    item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
                    reference = reference(0).copy(mediaType = "image/gif"),
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { opens++ },
                    mine = false,
                )
            }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { fixture.calls.single().succeed(reportedGif) }
        val tooLarge = appString(R.string.media_too_large_to_preview)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(tooLarge).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(tooLarge).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, opens) }
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)
    }

    @Test
    fun viewerStaysIdleUntilExplicitPlayAndRetiresOnCompletion() {
        val reportedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() })
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = true,
                        onChromeToggle = {},
                        imageBytes = { reportedGif },
                    )
                }
            }
        }
        awaitPlayButton()
        composeRule.onNodeWithText(appString(R.string.media_animation_preview_limit_hint)).assertIsDisplayed()
        composeRule.onAllNodesWithText(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)

        composeRule.onNodeWithTag("media.viewer.play_animation").performClick()
        awaitStartedDrawable(index = 0)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(1, spy.animationCalls)

        composeRule.runOnIdle {
            spy.drawables
                .first()
                .terminal
                .complete(AnimationTermination.PlaybackCompleted)
        }
        awaitPlayButton()
        assertTrue(spy.drawables.first().closed)
        assertEquals(1, spy.animationCalls)
    }

    @Test
    fun explicitSinglePassRetiresOnPageLeaveAndBackgroundWithoutRestart() {
        val reportedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() })
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        var isCurrent by mutableStateOf(true)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = isCurrent,
                        onChromeToggle = {},
                        imageBytes = { reportedGif },
                    )
                }
            }
        }
        awaitPlayButton()
        composeRule.onNodeWithTag("media.viewer.play_animation").performClick()
        awaitStartedDrawable(index = 0)
        composeRule.runOnIdle { isCurrent = false }
        awaitClosedDrawable(index = 0)
        composeRule.runOnIdle { isCurrent = true }
        awaitPlayButton()
        assertEquals("Swiping back must not automatically restart single-pass GIF", 1, spy.animationCalls)

        composeRule.onNodeWithTag("media.viewer.play_animation").performClick()
        awaitStartedDrawable(index = 1)
        composeRule.runOnIdle { lifecycle.moveTo(Lifecycle.State.CREATED) }
        awaitClosedDrawable(index = 1)
        composeRule.runOnIdle { lifecycle.moveTo(Lifecycle.State.RESUMED) }
        awaitPlayButton()
        assertEquals("Foreground return must not automatically restart single-pass GIF", 2, spy.animationCalls)
    }

    private fun awaitPlayButton() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("media.viewer.play_animation").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitStartedDrawable(index: Int) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            spy.drawables.size > index && spy.drawables[index].started
        }
    }

    private fun awaitClosedDrawable(index: Int) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            spy.drawables[index].closed
        }
    }

    @Test
    fun systemAnimationsDisabledHidesViewerPlayAction() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val reportedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() })
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = true,
                        onChromeToggle = {},
                        imageBytes = { reportedGif },
                    )
                }
            }
        }
        val tooLarge = appString(R.string.media_too_large_to_preview)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(tooLarge).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("media.viewer.play_animation").assertCountEquals(0)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)
    }

    @Test
    fun overViewerCeilingGifLeavesDecodersIdleOmitsPlayAndRetainsUnchangedBytesForSave() {
        val overCeilingGif = gif(width = 498, height = 282, frames = List(269) { gifFrame() })
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = true,
                        onChromeToggle = {},
                    )
                }
            }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { fixture.calls.single().succeed(overCeilingGif) }
        val tooLarge = appString(R.string.media_too_large_to_preview)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(tooLarge).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(appString(R.string.media_too_large_to_preview_hint)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("media.viewer.play_animation").assertCountEquals(0)
        composeRule.onAllNodesWithText(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)

        // Viewer Save reads the original verified attachment stream unchanged without invoking any decoder.
        val exported =
            runBlocking {
                attachmentSource(
                    controller = controller,
                    messageIdHex = request(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = reference(0).copy(mediaType = "image/gif"),
                    mine = false,
                ).use { source ->
                    ByteArrayOutputStream().also { source.copyTo(it) }.toByteArray()
                }
            }
        assertArrayEquals(overCeilingGif, exported)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)
    }

    @Test
    fun malformedOverAutomaticBudgetGifNeverOffersPlayAndLeavesDecodersIdle() {
        val truncatedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() }, trailer = false)
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = true,
                        onChromeToggle = {},
                        imageBytes = { truncatedGif },
                    )
                }
            }
        }
        val failed = appString(R.string.media_couldnt_open)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("media.viewer.play_animation").assertCountEquals(0)
        assertEquals(0, spy.decodeCalls)
        assertEquals(0, spy.inspectCalls)
        assertEquals(0, spy.animationCalls)
    }

    @Test
    fun workerStartFailureKeepsPlayableRetryWithZeroTransferRetries() {
        val reportedGif = gif(width = 498, height = 282, frames = List(256) { gifFrame() })
        spy.failNextAnimationStarts = 1
        val lifecycle = MutableLifecycleOwner(Lifecycle.State.RESUMED)
        composeRule.setThemed {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                Box(Modifier.fillMaxSize()) {
                    ViewerPage(
                        controller = controller,
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = reference(0).copy(mediaType = "image/gif"),
                        scale = 1f,
                        offset = Offset.Zero,
                        onScaleChange = {},
                        onOffsetChange = {},
                        mine = false,
                        isCurrent = true,
                        onChromeToggle = {},
                    )
                }
            }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { fixture.calls.single().succeed(reportedGif) }
        awaitPlayButton()

        // First worker start fails: viewer keeps Play against the verified bytes with zero transfer retries.
        composeRule.onNodeWithTag("media.viewer.play_animation").performClick()
        val failed = appString(R.string.media_couldnt_open)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("media.viewer.play_animation").assertIsDisplayed()
        composeRule.onAllNodesWithText(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
        assertEquals(1, spy.animationCalls)
        assertEquals(1, fixture.calls.size)

        // Second Play starts the worker directly against the verified bytes with zero transfer retries.
        composeRule.onNodeWithTag("media.viewer.play_animation").performClick()
        awaitStartedDrawable(index = 0)
        assertEquals(2, spy.animationCalls)
        assertEquals(1, fixture.calls.size)
    }

    @Test
    fun bubbleAndViewerAdmissionRunOffMainThreadAndShareSinglePassResult() {
        val admittedGif = gif(width = 32, height = 32, frames = List(2) { gifFrame() })
        var bubbleMainThread: Boolean? = null
        var bubbleWalks = 0
        runBlocking {
            decodeBubbleAttachmentImage(
                bytes = admittedGif,
                mediaType = "image/gif",
                staticMaxEdgePx = 256,
                domain = MediaTrustDomain.Unique,
            ) { bytes ->
                bubbleMainThread = Looper.getMainLooper().isCurrentThread
                bubbleWalks++
                admitAttachmentAnimation(bytes)
            }
        }
        assertFalse("Bubble animation admission must run off the main thread", bubbleMainThread ?: true)
        assertEquals(1, bubbleWalks)

        var viewerMainThread: Boolean? = null
        var viewerWalks = 0
        val outcome =
            runBlocking {
                loadViewerPageOutcome(
                    data = admittedGif,
                    reference = reference(0).copy(mediaType = "image/gif"),
                    domain = MediaTrustDomain.Unique,
                    hasExistingPresentation = false,
                    promoteAnimation = false,
                    replaceTerminatedAnimation = false,
                    animateCurrent = true,
                    explicitGifPlayRequested = false,
                ) { bytes ->
                    viewerMainThread = Looper.getMainLooper().isCurrentThread
                    viewerWalks++
                    admitAttachmentAnimation(bytes)
                }
            }
        assertFalse("Viewer animation admission must run off the main thread", viewerMainThread ?: true)
        assertEquals(1, viewerWalks)
        assertTrue(outcome is ViewerPageLoadOutcome.Ready)
    }

    private class MutableLifecycleOwner(
        initial: Lifecycle.State,
    ) : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = initial }

        override val lifecycle: Lifecycle get() = registry

        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    private class SpyDecodeTransport : MediaDecodeTransport {
        var decodeCalls = 0
        var inspectCalls = 0
        var animationCalls = 0
        var failNextAnimationStarts = 0
        val drawables = mutableListOf<FakeSinglePassDrawable>()

        override fun decode(
            bytes: ByteArray,
            edge: Int,
            oriented: Boolean,
            operation: Int,
        ): Bitmap? {
            decodeCalls++
            return null
        }

        override fun inspect(bytes: ByteArray): ImageInspection? {
            inspectCalls++
            return null
        }

        override fun animation(
            bytes: ByteArray,
            edge: Int,
        ): Drawable? {
            animationCalls++
            if (failNextAnimationStarts > 0) {
                failNextAnimationStarts--
                return null
            }
            return FakeSinglePassDrawable().also { drawables += it }
        }
    }

    private class FakeSinglePassDrawable :
        Drawable(),
        Animatable,
        PreemptibleAnimation,
        Closeable {
        val terminal = CompletableDeferred<AnimationTermination>()
        var started = false
        var closed = false
        private var running = false

        override fun getIntrinsicWidth(): Int = 498

        override fun getIntrinsicHeight(): Int = 282

        override fun draw(canvas: Canvas) {
            canvas.drawColor(Color.RED)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun start() {
            started = true
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running

        override suspend fun awaitPreemption() {
            awaitCancellation()
        }

        override suspend fun awaitTermination(): AnimationTermination = terminal.await()

        override fun close() {
            closed = true
            running = false
            terminal.complete(AnimationTermination.OwnerClosed)
        }
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
    }
}
