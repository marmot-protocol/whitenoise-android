package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.os.Looper
import android.speech.tts.TextToSpeech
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
import dev.ipf.whitenoise.android.audio.tts.TtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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
import java.io.File
import java.util.Locale

/**
 * A two-finger swipe down on a production message row drives read-aloud: it starts reading the message, then holds
 * and resumes it. Selection and unspeakable rows leave it alone, the row holds the transcript while two fingers are
 * down, and the swipe never reaches the reply swipe, long press or drag selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class TtsQuickTransportWiringCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = RecordingSpeechEngine()
    private val haptics = RecordingHaptics()
    private val rowEvents = mutableListOf<String>()
    private var lock: TtsQuickTransportViewportLock? = null
    private lateinit var surface: SwipeTestSurface
    private val mode = mutableStateOf(RowMode.Normal)

    /** Swipes start reading this message, then pause and resume it, each through its own controller call. */
    @Test
    fun swipesStartPauseAndResumeReadingTheMessage() {
        val surface = render(speakable = true)

        swipe()
        awaitSpeech(surface)
        assertTrue(engine.spoken.single().contains(SWIPE_TEST_MESSAGE_BODY))
        assertState<TtsState.Speaking>(surface)

        swipe()
        assertState<TtsState.Paused>(surface)

        swipe()
        assertState<TtsState.Speaking>(surface)
        assertEquals(3, haptics.performed)
        assertEquals(emptyList<String>(), rowEvents)
    }

    /** Batch selection, text selection and deletion each take the row's swipe away, even while it is being read. */
    @Test
    fun aRowOwnedBySelectionOrDeletedLeavesPlaybackAlone() {
        val surface = render(speakable = true)
        swipe()
        awaitSpeech(surface)

        listOf(RowMode.Selecting, RowMode.TextSelecting, RowMode.Deleted).forEach { owner ->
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
        val surface = render(speakable = true, media = true)

        swipe()

        composeRule.runOnIdle {
            assertTrue(surface.appState.ttsController.state.value is TtsState.Idle)
            assertEquals(0, haptics.performed)
        }
    }

    /** The row hands the transcript's viewport lock to its detector, which holds it while two fingers are down. */
    @Test
    fun twoFingersOnTheRowHoldTheTranscriptViewport() {
        render(speakable = true)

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

    /**
     * Batch selection turns the detector off. Its selection layer already keeps a swipe from pausing playback, so
     * `aRowOwnedBySelectionOrDeletedLeavesPlaybackAlone` passes without the term, and this reads it.
     */
    @Test
    fun theRowDisablesTheGestureWhileBatchSelecting() {
        val body = source("ui/conversation/messages/MessageBubble.kt")

        assertTrue(
            "selection modes own the row, and a deleted message has nothing to read",
            "enabled = !selectionMode && !textSelectionMode && !deleted," in body,
        )
    }

    /** The detector sits ahead of the reply swipe and long press in the row's modifier chain. */
    @Test
    fun theGestureIsClaimedBeforeTheReplySwipeAndLongPressCanSeeIt() {
        // Order in the modifier chain is the whole reason a two-finger drag
        // does not also swipe-to-reply: the detector has to receive the initial
        // pass first so it can consume from the second finger down. Moving it
        // after either gesture leaves every behaviour test here passing.
        val body = source("ui/conversation/messages/MessageBubble.kt")
        val gesture = body.indexOf(".twoFingerSwipeDown(")
        val replySwipe = body.indexOf("Modifier.directionalSwipe(")
        val longPress = body.indexOf("Modifier.longPressOrVerticalDrag(")

        assertTrue("expected all three gestures on the row", gesture > 0 && replySwipe > 0 && longPress > 0)
        assertTrue("the two-finger detector must come before the reply swipe", gesture < replySwipe)
        assertTrue("the two-finger detector must come before the long press", gesture < longPress)
    }

    /** The conversation remembers one lock against its list and passes it through the timeline row. */
    @Test
    fun theConversationViewportLockReachesEveryMessageRow() {
        val screen = source("ui/conversation/ConversationScreen.kt")
        val timelineRow = source("ui/conversation/TimelineRow.kt")

        assertTrue(
            "the LazyColumn owner must remember the lock against its list state",
            "rememberTtsQuickTransportViewportLock(listState)" in screen,
        )
        assertTrue(
            "the conversation must pass its lock into each timeline row",
            "ttsQuickTransportViewportLock = ttsQuickTransportViewportLock" in screen,
        )
        assertTrue(
            "the timeline row must preserve the conversation-owned lock",
            "ttsQuickTransportViewportLock = ttsQuickTransportViewportLock" in timelineRow,
        )
    }

    /** The row resolves a swipe from the current playback value instead of subscribing to playback while composing. */
    @Test
    fun theRowDoesNotObservePlaybackJustToKnowWhatAGestureWouldMean() {
        // A conversation recomposes constantly while a message is read aloud.
        // Resolving the action from the current value at the moment the gesture
        // fires keeps every bubble out of that.
        val body =
            source("ui/conversation/messages/MessageBubble.kt")
                .functionBody("quickTransportFromTwoFingerSwipe")

        assertTrue(
            "the action must be resolved from the current value",
            "appState.ttsController.state.value" in body,
        )
        assertFalse("the row must not subscribe to playback state", "collectAsState" in body)
    }

    /** The read-aloud holder reads playback state only inside its start, seek and ownership methods. */
    @Test
    fun theReadAloudHolderReadsPlaybackOnlyWhenAnEntryPointRuns() {
        // The bubble's read-aloud starts and seeks live in MessageBubbleReadAloud. Like the swipe resolver, they
        // must read playback state when they run, never subscribe to it while the bubble composes.
        val holder = source("ui/conversation/messages/MessageBubbleReadAloud.kt")
        val stateRead = "ttsController.state"
        val entryPoints =
            listOf(
                "startSpeakAloud",
                "speakFromHere",
                "seekSpeakAloudAt",
                "seekActiveSentence",
                "seekRenderedSentenceOutsideCurrentProjection",
                "ownsActiveReadAloud",
            ).map { holder.functionBody(it) }

        assertFalse("the holder must not subscribe to playback state", "collectAsState" in holder)
        assertFalse(
            "remembering the holder must not read playback state",
            stateRead in holder.functionBody("rememberMessageBubbleReadAloud"),
        )
        assertTrue(
            "owning the active session must be resolved from the current value",
            "appState.ttsController.state.value" in holder.functionBody("ownsActiveReadAloud"),
        )
        assertTrue(
            "every playback state read must sit inside a start, seek or ownership method",
            holder.split(stateRead).size - 1 == entryPoints.sumOf { it.split(stateRead).size - 1 },
        )
    }

    /** Composes one production timeline row inside a transcript that owns a quick-transport viewport lock. */
    private fun render(
        speakable: Boolean,
        media: Boolean = false,
    ): SwipeTestSurface {
        surface = swipeTestSurface(context, reacted = false, mine = false, media = media)
        // Auto-read follows the conversation's live feed; a healthy scripted feed keeps the session running.
        surface.appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = null)),
                group = surface.controller.group,
            ).subscriptions
        surface.appState.ttsController.attachEngine(engine)
        if (speakable) surface.appState.forceUsableTtsResolutionForTests()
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
                                selectionMode = rowMode == RowMode.Selecting,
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

    /** Reads a production source from either the app module or the repository root. */
    private fun source(relativePath: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists)?.motionOwnerSource() ?: error("Missing source file: $relativePath")

    /** Who owns the row's pointer input besides the message itself. */
    private enum class RowMode { Normal, Selecting, TextSelecting, Deleted }

    /** Counts the feedback a committed gesture gives. */
    private class RecordingHaptics : HapticFeedback {
        var performed = 0

        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            performed += 1
        }
    }

    /** Records each utterance and reports success, standing in for the platform engine. */
    private class RecordingSpeechEngine : TtsSpeechEngine {
        val spoken = mutableListOf<String>()

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) = Unit

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) = Unit

        override fun clearCallbacks() = Unit

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += text
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit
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
