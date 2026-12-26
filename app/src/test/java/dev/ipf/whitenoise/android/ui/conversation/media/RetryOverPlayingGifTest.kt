package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.approveSessionGiphyIfOwned
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

/**
 * A GIF whose own load failed offers Retry over its still picture. The full-screen viewer can then bring the file, and
 * once the GIF moves in its row the button must be gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RetryOverPlayingGifTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val animations = InlineAnimationTestTransport()

    @Volatile
    private var stillsFail = false

    @Volatile
    private var stillRefused = false
    private var shown by mutableStateOf(true)
    private var focused by mutableStateOf(false)

    /** Installs a decoder that hands out test animations and gives no still while [stillsFail]. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.enableAutomaticImages()
        showInlineTestConversation(fixture.state, MediaDownloadIntegrationFixture.GROUP)
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by animations {
                /** Red pixels, or nothing while [stillsFail]. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    if (!stillsFail) return animations.pixels(Color.RED)
                    stillRefused = true
                    return null
                }
            },
        )
    }

    /** Drops every shared picture and the test decoder. */
    @After
    fun tearDown() {
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        clearRemoteGiphyPickerCaches()
        giphyByteCache.trimToSize(0L)
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        fixture.close()
    }

    /** A GIF sent as an attachment. */
    @Test
    fun anAttachmentThatPlaysOffersNoRetry() =
        verifyAttachment {
            MediaImageBubble(
                item = localTimelineMessage(timelineAppMessage(MESSAGE)),
                reference = GIF,
                attachmentIndex = 0,
                controller = controller,
                appState = fixture.state,
                onOpenConversationMedia = {},
                mine = false,
            )
        }

    /** A GIF in an album. */
    @Test
    fun anAlbumTileThatPlaysOffersNoRetry() =
        verifyAttachment {
            MediaImageGridTile(
                messageIdHex = MESSAGE,
                attachmentIndex = 0,
                reference = GIF,
                controller = controller,
                appState = fixture.state,
                mine = false,
                onTap = {},
                overflowCount = 0,
                modifier = Modifier.size(240.dp),
            )
        }

    /** A GIF from GIF search. Its picture is only loaded after playback has looked for the file and missed it. */
    @Test
    fun aGiphyMessageThatPlaysOffersNoRetry() {
        giphyStills.put(GIPHY.url, movingStill(), giphyStills.generation)
        focused = true
        mount {
            RemoteGiphyMediaBubble(
                media = GIPHY,
                footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
                controller = controller,
                messageIdHex = MESSAGE,
                onLongPress = {},
            )
        }
        repeat(IDLE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.runOnIdle {
            stillsFail = true
            giphyByteCache.put(GIPHY.url, twoFrameGif())
            approveSessionGiphyIfOwned(controller, GIPHY.url)
        }
        // Before the load is allowed, the row offers Retry too.
        awaitCondition { stillRefused }
        awaitRetry()

        composeRule.runOnIdle { focused = false }
        composeRule.runOnIdle { giphyByteCache.put(GIPHY.url, twoFrameGif()) }
        verifyPlaysWithoutRetry()
    }

    /** Returning from the viewer clears Retry on an attachment GIF even while a different GIF holds the inline slot. */
    @Test
    fun viewerReturnClearsAttachmentRetryWhileAnotherGifHoldsTheInlineSlot() {
        giphyStills.put(HOLDER.url, movingStill(), giphyStills.generation)
        giphyByteCache.put(HOLDER.url, twoFrameGif())
        composeRule.runOnIdle {
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, movingStill(), MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }
        focused = true
        mount {
            Column {
                RemoteGiphyMediaBubble(
                    media = HOLDER,
                    footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
                    controller = controller,
                    messageIdHex = MESSAGE_HOLDER,
                    onLongPress = {},
                )
                MediaImageBubble(
                    item = localTimelineMessage(timelineAppMessage(MESSAGE)),
                    reference = GIF,
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = {},
                    mine = false,
                )
            }
        }
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true && fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("offline")) }
        awaitRetry()

        composeRule.runOnIdle { focused = false }
        composeRule.runOnIdle {
            fixture.disk.put(request(0).cacheKey(), twoFrameGif())
            fixture.reopenDisk()
        }
        retryButtons().assertCountEquals(1)
        composeRule.runOnIdle { focused = true }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
        awaitCondition { animations.animations.count { it.isRunning } == 1 }
    }

    /** Returning from a failed viewer load keeps Retry when MDK lists a retained asset whose body cannot be read. */
    @Test
    fun viewerReturnKeepsRetryWhenRetainedBodyCannotBeRead() {
        giphyStills.put(HOLDER.url, movingStill(), giphyStills.generation)
        giphyByteCache.put(HOLDER.url, twoFrameGif())
        composeRule.runOnIdle {
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, movingStill(), MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }
        focused = true
        mount {
            Column {
                RemoteGiphyMediaBubble(
                    media = HOLDER,
                    footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
                    controller = controller,
                    messageIdHex = MESSAGE_HOLDER,
                    onLongPress = {},
                )
                MediaImageBubble(
                    item = localTimelineMessage(timelineAppMessage(MESSAGE)),
                    reference = GIF,
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = {},
                    mine = false,
                )
            }
        }
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true && fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("offline")) }
        awaitRetry()

        composeRule.runOnIdle { focused = false }
        composeRule.runOnIdle {
            fixture.retainNatively(0, twoFrameGif())
            fixture.onReadAttachmentAsset = { throw IOException("corrupt retained body") }
        }
        composeRule.runOnIdle { focused = true }
        repeat(IDLE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        retryButtons().assertCountEquals(1)
    }

    /** Returning from the viewer clears Retry on a GIPHY card even while a different GIF holds the inline slot. */
    @Test
    fun viewerReturnClearsGiphyRetryWhileAnotherGifHoldsTheInlineSlot() {
        var holderShown by mutableStateOf(false)
        giphyStills.put(HOLDER.url, movingStill(), giphyStills.generation)
        giphyByteCache.put(HOLDER.url, twoFrameGif())
        giphyStills.put(GIPHY.url, movingStill(), giphyStills.generation)
        focused = true
        mount {
            Column {
                if (holderShown) {
                    RemoteGiphyMediaBubble(
                        media = HOLDER,
                        footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
                        controller = controller,
                        messageIdHex = MESSAGE_HOLDER,
                        onLongPress = {},
                    )
                }
                RemoteGiphyMediaBubble(
                    media = GIPHY,
                    footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
                    controller = controller,
                    messageIdHex = MESSAGE,
                    onLongPress = {},
                )
            }
        }
        repeat(IDLE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.runOnIdle {
            stillsFail = true
            giphyByteCache.put(GIPHY.url, twoFrameGif())
            approveSessionGiphyIfOwned(controller, GIPHY.url)
        }
        awaitCondition { stillRefused }
        awaitRetry()

        composeRule.runOnIdle {
            focused = false
            stillsFail = false
            holderShown = true
            giphyByteCache.put(GIPHY.url, twoFrameGif())
        }
        retryButtons().assertCountEquals(1)
        composeRule.runOnIdle { focused = true }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
        awaitCondition { animations.animations.count { it.isRunning } == 1 }
    }

    /** Fails the row's own fetch, stores the file as the viewer does, and returns to the row. */
    private fun verifyAttachment(content: @Composable () -> Unit) {
        composeRule.runOnIdle {
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, movingStill(), MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }
        mount(content)
        awaitCondition { fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("offline")) }
        awaitRetry()

        composeRule.runOnIdle {
            fixture.disk.put(request(0).cacheKey(), twoFrameGif())
            fixture.reopenDisk()
        }
        verifyPlaysWithoutRetry()
    }

    /** Closing the viewer gives the window its focus back, which starts the GIF from the stored file. */
    private fun verifyPlaysWithoutRetry() {
        retryButtons().assertCountEquals(1)
        composeRule.runOnIdle { focused = true }
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true }
        retryButtons().assertCountEquals(0)
    }

    /** Every Retry button on screen. */
    private fun retryButtons() =
        composeRule.onAllNodesWithContentDescription(
            ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.media_tap_to_retry),
        )

    /** Waits until the row offers Retry. */
    private fun awaitRetry() = composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isNotEmpty() }

    /** Polls [condition] on the main thread. */
    private fun awaitCondition(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.runOnIdle(condition)
        }

    /** The picture kept from an animated file. */
    private fun movingStill(): DecodedAttachmentPresentation.Static {
        val pixels = animations.pixels(Color.RED)
        return DecodedAttachmentPresentation.Static(pixels, animationDeferred = true)
    }

    /** Mounts [content] while [shown] is true, in a window that allows playback while [focused] is true. */
    private fun mount(content: @Composable () -> Unit) {
        val window =
            object : WindowInfo {
                override val isWindowFocused get() = focused
            }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    if (shown) content()
                }
            }
        }
    }

    private companion object {
        val MESSAGE = request(0).messageIdHex
        val MESSAGE_HOLDER = request(1).messageIdHex
        val GIF = reference(0).copy(mediaType = "image/gif")
        val GIPHY = RemoteGiphyMedia("https://media.giphy.com/media/returning/giphy.gif", null)
        val HOLDER = RemoteGiphyMedia("https://media.giphy.com/media/holder/giphy.gif", null)
        const val WAIT_MS = 10_000L

        /** Long enough for playback to look for a missing file. */
        const val IDLE_FRAMES = 60
    }
}
