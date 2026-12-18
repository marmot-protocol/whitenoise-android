package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The review's slot reaches the pill within a couple of frames of the offer. */
private const val MAX_COMPOSE_FRAMES = 4

/** A node that offers TalkBack custom actions, such as the review pane's Discard. */
private val hasCustomActions = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)

/** A review fading in over a visible editor ignores Send and Discard until the user can see it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceReviewEntranceInputTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var review: VoiceRecordingReview
    private var sent = 0
    private val playback =
        object : VoiceReviewPlayback {
            override suspend fun play(clip: VoiceReviewClip): Boolean = true

            override fun pause(key: String) = Unit

            override fun stop(key: String) = Unit

            override fun isPlaying(key: String) = false
        }

    /** A Send tap while the review is still transparent sends nothing, and the same tap sends once it is visible. */
    @Test
    fun sendWaitsUntilReviewIsVisible() =
        withReview { send, _ ->
            tapDuringEntrance(send)
            assertEquals("a transparent review must not send", 0, sent)
            assertNotNull(review.clip)
            settle()
            rule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            rule.waitForIdle()
            assertEquals(1, sent)
            assertNull(review.clip)
        }

    /** A Discard tap while the review is still transparent keeps the take, and the same tap discards it once seen. */
    @Test
    fun discardWaitsUntilReviewIsVisible() =
        withReview { _, discard ->
            tapDuringEntrance(discard)
            assertNotNull("a transparent review must not discard", review.clip)
            settle()
            rule.onNodeWithContentDescription(context.getString(R.string.discard)).performClick()
            rule.waitForIdle()
            assertNull(review.clip)
            assertEquals(0, sent)
        }

    /**
     * A strip hand-off mounts the review under an already opaque outer layer, so only the review's own fade hides it.
     * A Send tap in its first frame sends nothing, and the same tap sends once the fade has finished.
     */
    @Test
    fun sendWaitsForTheReviewsOwnFade() {
        var shown by mutableStateOf(true)
        var sends = 0
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    Surface(Modifier.width(360.dp).height(120.dp)) {
                        if (shown) {
                            VoiceReviewComposerContent(
                                durationMs = 2_000L,
                                positionMs = 0,
                                playing = false,
                                waveform = null,
                                onPlay = {},
                                onDiscard = {},
                                onRecordAgain = {},
                                onSend = { sends++ },
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val send = center(R.string.send)
        try {
            rule.runOnIdle { shown = false }
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.runOnIdle { shown = true }
            val composed = hasTestTag("conversation.voice.review")
            repeat(MAX_COMPOSE_FRAMES) {
                if (rule.onAllNodes(composed, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                    rule.mainClock.advanceTimeByFrame()
                }
            }
            rule.onAllNodes(composed, useUnmergedTree = true).assertCountEquals(1)
            rule.onAllNodesWithContentDescription(context.getString(R.string.send)).assertCountEquals(0)
            // The pane's own Discard action must be hidden from TalkBack too, not only its buttons.
            rule.onAllNodes(composed and hasCustomActions, useUnmergedTree = true).assertCountEquals(0)
            rule.onRoot().performTouchInput { click(send) }
            rule.mainClock.advanceTimeByFrame()
            assertEquals("a review still fading in must not send", 0, sends)
            settle()
            rule.onAllNodes(composed and hasCustomActions, useUnmergedTree = true).assertCountEquals(1)
            rule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
            rule.waitForIdle()
            assertEquals(1, sends)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Measures the settled actions, returns to the visible editor and runs [body] with Send and Discard centers. */
    private fun withReview(body: (send: Offset, discard: Offset) -> Unit) {
        render()
        rule.waitForIdle()
        try {
            offerTake()
            rule.waitForIdle()
            val send = center(R.string.send)
            val discard = center(R.string.discard)
            rule.onNodeWithContentDescription(context.getString(R.string.discard)).performClick()
            rule.waitForIdle()
            assertNull(review.clip)
            rule.mainClock.autoAdvance = false
            body(send, discard)
        } finally {
            rule.mainClock.autoAdvance = true
            rule.runOnIdle { review.release() }
        }
    }

    /** Offers a take over the visible editor, then taps [position] in the review's first composed frame. */
    private fun tapDuringEntrance(position: Offset) {
        offerTake()
        val composed = hasTestTag("conversation.voice.review")
        repeat(MAX_COMPOSE_FRAMES) {
            if (rule.onAllNodes(composed, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                rule.mainClock.advanceTimeByFrame()
            }
        }
        rule.onAllNodes(composed, useUnmergedTree = true).assertCountEquals(1)
        // Composed but transparent, so hidden from TalkBack as well as from touch.
        rule.onAllNodes(composed).assertCountEquals(0)
        rule.onAllNodesWithContentDescription(context.getString(R.string.send)).assertCountEquals(0)
        rule.onRoot().performTouchInput { click(position) }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    /** Lets the review's entrance finish. */
    private fun settle() {
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
    }

    /** The root-relative center of the action labelled [label]. */
    private fun center(label: Int): Offset =
        rule
            .onNodeWithContentDescription(context.getString(label))
            .fetchSemanticsNode()
            .boundsInRoot.center

    /** Uses the actual composer and captured voice owner with animations on. */
    private fun render() {
        rule.setContent {
            val scope = rememberCoroutineScope()
            val current =
                remember {
                    VoiceRecordingReview(
                        scope = scope,
                        ownerIsCurrent = { true },
                        send = { _, _, _, accepted ->
                            sent++
                            accepted(true)
                        },
                        playback = playback,
                    ).also { review = it }
                }
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    Surface(Modifier.width(360.dp).height(600.dp)) {
                        Box(contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> error("voice review must use its captured clip sender") },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                voiceReview = current,
                            )
                        }
                    }
                }
            }
        }
    }

    /** Opens native review without a microphone, player or network operation. */
    private fun offerTake() {
        val file = files.newFile().apply { writeBytes(byteArrayOf(1)) }
        rule.runOnIdle { assertTrue(review.offer(file, 2_000L)) }
    }
}
