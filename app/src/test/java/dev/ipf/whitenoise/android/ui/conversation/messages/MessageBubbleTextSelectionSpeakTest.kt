package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h240dp-mdpi")
@Suppress("LargeClass") // Message-body gestures share one production bubble and native Compose fixture.
class MessageBubbleTextSelectionSpeakTest : MessageBubbleTextGestureFixture() {
    /** The action menu uses the actual frozen text hit through app state and speech preparation. */
    @Test
    fun longPressActionMenuSpeakQueuesThePressedSentence() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        var actionMenuOpen by mutableStateOf(false)

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(
                        item = item,
                        controller = controller,
                        appState = appState,
                        textSelectionMode = false,
                        onTextSelectionModeChange = {},
                        isActionMenuOpen = actionMenuOpen,
                        onActionMenuOpenChange = { actionMenuOpen = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        longPressOnMessageText("Second sentence")
        composeRule.waitForIdle()
        assertTrue(actionMenuOpen)

        composeRule
            .messageAction(app.getString(R.string.read_aloud))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTts(engine, appState)

        assertTrue(
            engine.spoken
                .first()
                .text
                .endsWith("Second sentence."),
        )
    }

    @Test
    fun longPressGutterStillStartsAtMessageTop() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item =
            timelineMessage(
                "First sentence. Second sentence is deliberately long enough to wrap onto another line, " +
                    "leaving a short end.",
            )
        val controller = conversationController(appState)
        var menuOpen by mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {}, menuOpen, { menuOpen = it })
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        val textNode = composeRule.onNodeWithText("First sentence", substring = true, useUnmergedTree = true)
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val line = layout.lineCount - 1
        val lineRight = layout.getLineRight(line)
        assertTrue(layout.size.width - lineRight > 4f)
        val textBounds = textNode.getUnclippedBoundsInRoot()
        val hostBounds = composeRule.onNodeWithTag(MESSAGE_HOST_TAG).getUnclippedBoundsInRoot()
        val gutter =
            Offset(
                textBounds.left.value - hostBounds.left.value + (lineRight + layout.size.width) / 2f,
                textBounds.top.value - hostBounds.top.value +
                    (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f,
            )
        composeRule.onNodeWithTag(MESSAGE_HOST_TAG).performTouchInput {
            down(gutter)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            up()
        }
        composeRule.waitForIdle()
        assertTrue(menuOpen)
        composeRule.messageAction(app.getString(R.string.read_aloud)).performScrollTo().performClick()
        waitForTts(engine, appState)
        assertTrue(
            engine.spoken
                .first()
                .text
                .endsWith("First sentence."),
        )
    }

    @Test
    fun longPressReadAloudReplacesAnAdvancingSessionAtItsPressedSentence() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        var menuOpen by mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {}, menuOpen, { menuOpen = it })
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item).copy(messageIdHex = "previous-session")),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        longPressOnMessageText("Second sentence")
        composeRule.waitForIdle()
        val generation = appState.ttsController.playbackCallbackGeneration()
        engine.complete(0)
        assertEquals(generation, appState.ttsController.playbackCallbackGeneration())
        val submissions = engine.spoken.size
        composeRule.messageAction(app.getString(R.string.read_aloud)).performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            engine.spoken.size > submissions
        }
        assertTrue(engine.spoken[submissions].text.endsWith("Second sentence."))
    }

    @Test
    fun longPressKeepsOriginalSentenceAfterBubbleMovesWithItsMenuOpen() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        var menuOpen by mutableStateOf(false)
        var offset by mutableStateOf(0.dp)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().offset(y = offset).testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {}, menuOpen, { menuOpen = it })
                }
            }
        }
        longPressOnMessageText("Second sentence")
        composeRule.waitForIdle()
        assertTrue(menuOpen)
        composeRule.runOnIdle { offset = 32.dp }
        composeRule.messageAction(app.getString(R.string.read_aloud)).performScrollTo().performClick()
        waitForTts(engine, appState)
        assertTrue(
            engine.spoken
                .first()
                .text
                .endsWith("Second sentence."),
        )
    }

    @Test
    fun preparedAutoReadStartsFromTheAppStateIntegration() =
        runTest {
            val engine = FakeSessionEngine()
            val appState = appStateWithTts(engine)
            val item = timelineMessage("First sentence. Second sentence.")
            val started =
                appState.speakAloudAutoRead(
                    GROUP_ID,
                    listOf(projectedTtsEntry(item)),
                    Locale.US,
                    backgroundPreparation = true,
                )

            assertTrue(
                "state=${appState.ttsController.state.value}; failure=${appState.ttsController.lastStartFailure}",
                started,
            )
            assertTrue(engine.spoken.isNotEmpty())
        }

    @Test
    fun doubleTapMessageTextSeeksToThePressedSentence() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        var actionMenuOpen by mutableStateOf(false)

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(
                        item = item,
                        controller = controller,
                        appState = appState,
                        textSelectionMode = false,
                        onTextSelectionModeChange = {},
                        isActionMenuOpen = actionMenuOpen,
                        onActionMenuOpenChange = { actionMenuOpen = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        doubleTapOnMessageText("First sentence")
        waitForTts(engine, appState)
        val originalSessionId = appState.ttsController.state.value.sessionId
        val submissionsBeforeSeek = engine.spoken.size
        assertTrue(appState.ownsTtsAutoReadSession(GROUP_ID))

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()

        assertFalse(actionMenuOpen)
        assertEquals(null, controller.editingMessageId)
        assertEquals(originalSessionId, appState.ttsController.state.value.sessionId)
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertEquals(submissionsBeforeSeek + 1, engine.spoken.size)
        assertEquals("Second sentence.", engine.spoken.last().text)
    }

    /** Double-tapping your own text while read-aloud is idle opens it for editing instead of starting speech. */
    @Test
    fun doubleTapOwnMessageTextOpensEditWhileReadAloudIsIdle() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = ownTimelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        renderSingleBubble(item, controller, appState)

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()

        assertEquals(item.record.messageIdHex, controller.editingMessageId)
        assertTrue(engine.spoken.isEmpty())
        assertFalse(appState.ownsTtsAutoReadSession(GROUP_ID))
    }

    /** With speech unavailable, double-tapping your own text still opens it for editing. */
    @Test
    fun doubleTapOwnMessageTextEditsWithoutAUsableSpeechEngine() {
        val appState = appStateWithTts(usableTts = false)
        val item = ownTimelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        renderSingleBubble(item, controller, appState)

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()

        assertEquals(item.record.messageIdHex, controller.editingMessageId)
    }

    /** A link in your own message keeps its own activation; double-tapping it never opens the editor. */
    @Test
    fun doubleTapOnALinkInYourOwnMessageDoesNotEdit() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = ownCopy(timelineMessageWithAutolink())
        val controller = conversationController(appState)
        renderSingleBubble(item, controller, appState)

        doubleTapOnMessageText("https://example.com")
        composeRule.waitForIdle()

        assertEquals(null, controller.editingMessageId)
        assertTrue(engine.spoken.isEmpty())
    }

    /** A link tap followed by a nearby text tap already activated the link, so the pair never opens the editor. */
    @Test
    fun linkTapThenAdjacentTextTapInYourOwnMessageDoesNotEdit() {
        val appState = appStateWithTts()
        val item = ownCopy(timelineMessageWithAutolink())
        val controller = conversationController(appState)
        renderSingleBubble(item, controller, appState)
        val linkEnd = messageTextPositionOnHost("https://example.com", charIndex = "https://example.com".length - 1)
        val spaceAfterLink = messageTextPositionOnHost(" now", charIndex = 0)

        // The first tap lands on the link's last glyph, the second on the plain space after it, within touch slop.
        doubleTapAcross(linkEnd, spaceAfterLink)
        composeRule.waitForIdle()

        assertEquals(null, controller.editingMessageId)
    }

    /** Double-tapping the empty width beside your own bubble is not a text gesture and never edits. */
    @Test
    fun doubleTapBesideYourOwnBubbleDoesNotEdit() {
        val appState = appStateWithTts()
        val item = ownTimelineMessage("Short note.")
        val controller = conversationController(appState)
        renderSingleBubble(item, controller, appState)

        doubleTapAt(Offset(4f, messageTextPositionOnHost("Short note").y))
        composeRule.waitForIdle()

        assertEquals(null, controller.editingMessageId)
    }

    /** Text selection mode and read-only chats keep their restrictions: double-tapping your own text never edits. */
    @Test
    fun doubleTapOwnMessageTextDoesNotEditInTextSelectionOrReadOnlyChats() {
        val appState = appStateWithTts()
        val item = ownTimelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        var textSelectionMode by mutableStateOf(true)
        var readOnly by mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(
                        item = item,
                        controller = controller,
                        appState = appState,
                        textSelectionMode = textSelectionMode,
                        onTextSelectionModeChange = { textSelectionMode = it },
                        readOnly = readOnly,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()
        assertEquals(null, controller.editingMessageId)

        composeRule.runOnIdle {
            textSelectionMode = false
            readOnly = true
        }
        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()
        assertEquals(null, controller.editingMessageId)
    }

    /** While this conversation is being read aloud, double-tapping your own text seeks there and does not edit. */
    @Test
    fun doubleTapOwnMessageTextSeeksWhileReadAloudOwnsTheConversation() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = ownTimelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        val started =
            runBlocking {
                appState.speakAloudAutoRead(
                    GROUP_ID,
                    listOf(projectedTtsEntry(item)),
                    Locale.US,
                    backgroundPreparation = true,
                )
            }
        assertTrue(started)
        val originalSessionId = appState.ttsController.state.value.sessionId
        renderSingleBubble(item, controller, appState)

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()

        assertEquals(null, controller.editingMessageId)
        assertEquals(originalSessionId, appState.ttsController.state.value.sessionId)
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
    }

    /** Double tap seeks past the stored Markdown prefix in the full body during active read-aloud. */
    @Test
    fun doubleTapSeeksInsideActiveTruncatedMessageProjection() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.", tokenizedPrefix = "First sentence.")
        val controller = conversationController(appState)
        var actionMenuOpen by mutableStateOf(false)

        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(
                        item = item,
                        controller = controller,
                        appState = appState,
                        textSelectionMode = false,
                        onTextSelectionModeChange = {},
                        isActionMenuOpen = actionMenuOpen,
                        onActionMenuOpenChange = { actionMenuOpen = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        longPressOnMessageText("First sentence")
        composeRule
            .messageAction(app.getString(R.string.read_aloud))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTts(engine, appState)
        val originalSessionId = appState.ttsController.state.value.sessionId

        doubleTapOnMessageText("Second sentence")
        composeRule.waitForIdle()

        assertEquals(originalSessionId, appState.ttsController.state.value.sessionId)
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertEquals("Second sentence.", engine.spoken.last().text)
    }

    @Test
    fun singleLinkTapDuringReadAloudOpensOnlyAfterDoubleTapWindow() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessageWithAutolink()
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item)),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        assertTrue(appState.ownsTtsAutoReadSession(GROUP_ID))
        composeRule.mainClock.autoAdvance = false

        singleTapOnMessageText("https://example.com")
        assertEquals(null, shadowOf(app).nextStartedActivity)
        composeRule.mainClock.advanceTimeBy(
            android.view.ViewConfiguration
                .getDoubleTapTimeout()
                .toLong() + 1L,
        )
        composeRule.waitForIdle()

        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened?.action)
        assertEquals("https://example.com", opened?.dataString)
    }

    @Test
    fun doubleTapOnLinkDuringReadAloudSeeksAndDoesNotOpenLink() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessageWithAutolink()
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item)),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        composeRule.mainClock.autoAdvance = false
        val sessionId = appState.ttsController.state.value.sessionId
        val submissionsBeforeSeek = engine.spoken.size

        doubleTapOnMessageText("https://example.com")
        composeRule.mainClock.advanceTimeBy(
            android.view.ViewConfiguration
                .getDoubleTapTimeout()
                .toLong() + 1L,
        )
        composeRule.waitForIdle()

        assertEquals(null, shadowOf(app).nextStartedActivity)
        assertEquals(sessionId, appState.ttsController.state.value.sessionId)
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertEquals("Read now.", engine.spoken[submissionsBeforeSeek].text)
    }

    @Test
    fun doubleTapLinkOutsideActiveQueueSeeksItsSpokenNeighborWithoutOpening() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessageWithAutolink()
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item).copy(messageIdHex = "outside-window")),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        val sessionId = appState.ttsController.state.value.sessionId
        val submissionsBeforeSeek = engine.spoken.size
        composeRule.mainClock.autoAdvance = false

        doubleTapOnMessageText("https://example.com")
        composeRule.mainClock.advanceTimeBy(
            android.view.ViewConfiguration
                .getDoubleTapTimeout()
                .toLong() + 1L,
        )
        composeRule.waitForIdle()

        composeRule.waitUntil(timeoutMillis = 10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            engine.spoken.size > submissionsBeforeSeek
        }
        assertEquals(null, shadowOf(app).nextStartedActivity)
        assertEquals(sessionId, appState.ttsController.state.value.sessionId)
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertTrue(engine.spoken[submissionsBeforeSeek].text.endsWith("Read now."))
    }

    @Test
    fun doubleTapOtherUnqueuedBubbleSeeksWithoutReplacingPlaybackSession() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item).copy(messageIdHex = "outside-window")),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        val session = appState.ttsController.state.value.sessionId
        val submissions = engine.spoken.size
        doubleTapOnMessageText("Second sentence")
        composeRule.waitUntil(timeoutMillis = 10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            engine.spoken.size > submissions
        }
        assertEquals(session, appState.ttsController.state.value.sessionId)
        assertEquals(
            item.record.messageIdHex,
            appState.ttsController.state.value.passage
                ?.messageIdHex,
        )
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertTrue(engine.spoken[submissions].text.endsWith("Second sentence."))
    }

    @Test
    fun unmappableRenderedTargetDoesNotPauseOrChangeCurrentSpeech() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val entry = projectedTtsEntry(item)
        assertTrue(appState.speakAloudAutoRead(GROUP_ID, listOf(entry), Locale.getDefault()))
        waitForTts(engine, appState)
        val state = appState.ttsController.state.value
        val spoken = engine.spoken.size
        var resolved = false
        assertTrue(
            appState.ttsHistorySession.requestRenderedSentenceSeek(
                item.record.messageIdHex,
                item.record.recordedAt,
                expectedSource = appState.ttsHistorySession.conversationSource.value!!,
                resolveTarget = {
                    dev.ipf.whitenoise.android.audio.tts.TtsRenderedSeekRequest(
                        entry,
                        sentenceIndex = { null },
                        canCommit = {
                            resolved = true
                            true
                        },
                    )
                },
                onCommitted = { error("An unmappable hit must not commit") },
            ),
        )
        composeRule.waitUntil(timeoutMillis = 10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            resolved && appState.ttsHistorySession.edgeState.value == null
        }
        assertEquals(state, appState.ttsController.state.value)
        assertEquals(spoken, engine.spoken.size)
        appState.stopSpeaking()
    }

    @Test
    fun singleTapLinkInUnqueuedBubbleStillOpensDuringPlayback() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessageWithAutolink()
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(projectedTtsEntry(item).copy(messageIdHex = "outside-window")),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        composeRule.mainClock.autoAdvance = false
        singleTapOnMessageText("https://example.com")
        composeRule.mainClock.advanceTimeBy(
            android.view.ViewConfiguration
                .getDoubleTapTimeout()
                .toLong() + 1L,
        )
        composeRule.waitForIdle()
        assertEquals(Intent.ACTION_VIEW, shadowOf(app).nextStartedActivity?.action)
    }

    @Test
    fun doubleTapNonCurrentQueuedBubbleDoesNotRequireAnActiveHighlightProjection() {
        val engine = FakeSessionEngine()
        val appState = appStateWithTts(engine)
        val item = timelineMessage("First sentence. Second sentence.")
        val controller = conversationController(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                    messageBubbleHost(item, controller, appState, false, {})
                }
            }
        }
        val target = projectedTtsEntry(item)
        assertTrue(
            appState.speakAloudAutoRead(
                GROUP_ID,
                listOf(target.copy(messageIdHex = "currently-speaking"), target),
                Locale.getDefault(),
            ),
        )
        waitForTts(engine, appState)
        val session = appState.ttsController.state.value.sessionId
        val submissions = engine.spoken.size
        doubleTapOnMessageText("Second sentence")
        composeRule.waitUntil(timeoutMillis = 10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            engine.spoken.size > submissions
        }
        assertEquals(session, appState.ttsController.state.value.sessionId)
        assertEquals(
            item.record.messageIdHex,
            appState.ttsController.state.value.passage
                ?.messageIdHex,
        )
        assertTrue(engine.spoken[submissions].text.endsWith("Second sentence."))
    }

}
