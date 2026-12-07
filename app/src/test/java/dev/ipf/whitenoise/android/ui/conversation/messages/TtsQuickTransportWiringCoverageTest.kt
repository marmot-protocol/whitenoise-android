package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A two-finger swipe down on a production message row drives read-aloud: it starts reading the message, then holds
 * and resumes it. Text-selecting, deleted and unreadable rows leave it alone, the row holds the transcript while two
 * fingers are down, and the swipe starts no reply, action menu or drag selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class TtsQuickTransportWiringCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = FakeSessionEngine()
    private val haptics = RecordingHaptics()
    private val rowEvents = mutableListOf<String>()
    private var lock: TtsQuickTransportViewportLock? = null
    private lateinit var surface: SwipeTestSurface

    /** Ends any read-aloud a test started, so its auto-read continuation closes with the scripted feed. */
    @After
    fun stopReadingAloud() {
        if (::surface.isInitialized) surface.appState.stopSpeaking()
    }

    private val mode = mutableStateOf(RowMode.Normal)

    /** Swipes start reading this message, then pause and resume it, each through its own controller call. */
    @Test
    fun swipesStartPauseAndResumeReadingTheMessage() {
        val surface = render()

        swipe()
        awaitSpeech(surface)
        assertTrue(
            engine.spoken
                .single()
                .text
                .contains(SWIPE_TEST_MESSAGE_BODY),
        )
        assertState<TtsState.Speaking>(surface)

        swipe()
        assertState<TtsState.Paused>(surface)

        swipe()
        assertState<TtsState.Speaking>(surface)
        assertEquals(3, haptics.performed)
        assertEquals(emptyList<String>(), rowEvents)
    }

    /** Text selection and deletion each take the row's swipe away, even while it is being read. */
    @Test
    fun aTextSelectingOrDeletedRowLeavesPlaybackAlone() {
        val surface = render()
        swipe()
        awaitSpeech(surface)

        listOf(RowMode.TextSelecting, RowMode.Deleted).forEach { owner ->
            composeRule.runOnIdle {
                mode.value = owner
                surface.controller.deletedMessageIds =
                    if (owner == RowMode.Deleted) setOf(SWIPE_TEST_MESSAGE_ID) else emptySet()
            }
            swipe()
            assertState<TtsState.Speaking>(surface)
            composeRule.runOnIdle {
                mode.value = RowMode.Normal
                surface.controller.deletedMessageIds = emptySet()
            }
        }
    }

    /** A row with nothing to read, while nothing is playing, has nothing to do, so the swipe gives no feedback. */
    @Test
    fun anIgnoredSwipeGivesNoFeedback() {
        val surface = render(media = true)

        swipe()

        composeRule.runOnIdle {
            assertTrue(surface.appState.ttsController.state.value is TtsState.Idle)
            assertEquals(0, haptics.performed)
        }
    }

    /** The row hands the transcript's viewport lock to its detector, which holds it while two fingers are down. */
    @Test
    fun twoFingersOnTheRowHoldTheTranscriptViewport() {
        render()

        composeRule.onNodeWithTag(ROW).performTouchInput {
            down(0, Offset(LEFT, TOP))
            down(1, Offset(RIGHT, TOP))
        }

        composeRule.runOnIdle { assertTrue(checkNotNull(lock).holdsViewport) }
        composeRule.onNodeWithTag(ROW).performTouchInput {
            up(0)
            up(1)
        }
        composeRule.runOnIdle { assertFalse(checkNotNull(lock).holdsViewport) }
    }

    /** Composes one production timeline row inside a transcript that owns a quick-transport viewport lock. */
    private fun render(media: Boolean = false): SwipeTestSurface {
        surface = swipeTestSurface(context, reacted = false, mine = false, media = media)
        // Auto-read follows the conversation's live feed; a healthy scripted feed keeps the session running.
        surface.appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = null)),
                group = surface.controller.group,
            ).subscriptions
        surface.appState.ttsController.attachEngine(engine)
        surface.appState.forceUsableTtsResolutionForTests()
        composeRule.setContent {
            val listState = rememberLazyListState()
            val rowLock = rememberTtsQuickTransportViewportLock(listState)
            val rowMode = mode.value
            lock = rowLock
            CompositionLocalProvider(LocalHapticFeedback provides haptics) {
                WhiteNoiseTheme {
                    LazyColumn(state = listState) {
                        item {
                            TimelineRowMessageBubble(
                                messageIdHex = SWIPE_TEST_MESSAGE_ID,
                                item = surface.item,
                                controller = surface.controller,
                                appState = surface.appState,
                                highlighted = false,
                                selectionMode = false,
                                textSelectionMode = rowMode == RowMode.TextSelecting,
                                onTextSelectionModeChange = { rowEvents += "text selection" },
                                onTextSelectionBoundsChange = {},
                                batchSelectable = true,
                                selected = false,
                                onToggleSelection = {},
                                rangeDragActive = false,
                                onDragSelectionStart = { rowEvents += "drag selection" },
                                onDragSelection = { false },
                                onDragSelectionEnd = {},
                                onDragSelectionCancel = {},
                                quickReactionEmojis = emptyList(),
                                recentEmojis = emptyList(),
                                onEmojiUsed = {},
                                isActionMenuOpen = false,
                                onActionMenuOpenChange = { if (it) rowEvents += "action menu" },
                                onQuickReactionsSave = {},
                                onReplyPreviewClick = {},
                                showSenderName = false,
                                showSenderAvatar = false,
                                collapseLongMessages = false,
                                readOnly = false,
                                ttsQuickTransportViewportLock = rowLock,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return surface
    }

    /** Waits until the engine received the message's first utterance. */
    private fun awaitSpeech(surface: SwipeTestSurface) {
        try {
            composeRule.waitUntil(WAIT_MILLIS) {
                shadowOf(Looper.getMainLooper()).idle()
                engine.spoken.isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            val tts = surface.appState.ttsController
            throw AssertionError("state=${tts.state.value}; failure=${tts.lastStartFailure}", timeout)
        }
    }

    /** Asserts the read-aloud controller settled in state [T]. */
    private inline fun <reified T : TtsState> assertState(surface: SwipeTestSurface) {
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        val state = surface.appState.ttsController.state.value
        assertTrue("expected ${T::class.simpleName} but was $state", state is T)
    }

    /** Drags two fingers down the row past the commit distance, then lifts them. */
    private fun swipe() {
        composeRule.onNodeWithTag(ROW).performTouchInput { twoFingerSwipeDown() }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertNull("the swipe must not start a reply", surface.controller.replyingTo) }
    }

    private fun TouchInjectionScope.twoFingerSwipeDown() {
        down(0, Offset(LEFT, TOP))
        down(1, Offset(RIGHT, TOP))
        moveTo(0, Offset(LEFT, TOP + TRAVEL))
        moveTo(1, Offset(RIGHT, TOP + TRAVEL))
        up(0)
        up(1)
    }

    /** Who owns the row's pointer input besides the message itself. */
    private enum class RowMode { Normal, TextSelecting, Deleted }

    /** Counts the feedback a committed gesture gives. */
    private class RecordingHaptics : HapticFeedback {
        var performed = 0

        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            performed += 1
        }
    }

    private companion object {
        val ROW = messageBubbleRowTestTag(SWIPE_TEST_MESSAGE_ID)
        const val WAIT_MILLIS = 5_000L
        const val LEFT = 90f
        const val RIGHT = 150f
        const val TOP = 10f
        const val TRAVEL = 120f
    }
}
