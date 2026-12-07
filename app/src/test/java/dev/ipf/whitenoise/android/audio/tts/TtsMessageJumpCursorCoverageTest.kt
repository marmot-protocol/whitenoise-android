package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #4376: a read-aloud message jump carries the message it was chosen on, and the controller checks that cursor under
 * the lock that commits the move. Speech that finishes between the choice and the jump turns the jump into a no-op
 * instead of a skip past the next message; a cursor that still matches moves once and still pages at an edge.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TtsMessageJumpCursorCoverageTest {
    @Test
    fun aNextMessageJumpChosenBeforeSpeechAdvancedLeavesPlaybackAndHistoryAlone() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1", "m2")
            harness.pager.newerPages.addLast(listOf(harness.record("m3")))
            harness.speakConversation("m1", "m2")
            val chosenOn = harness.cursor()

            harness.finishSpeaking()
            advanceUntilIdle()
            val spoken = harness.engine.spoken.size
            val newerLoads = harness.pager.loadNewerCalls
            harness.session.nextMessage(chosenOn)
            advanceUntilIdle()

            assertEquals("playback stays on the message that took over", 1, harness.messageIndex())
            assertEquals("nothing is restarted or skipped", spoken, harness.engine.spoken.size)
            assertEquals("the edge after it is not paged", newerLoads, harness.pager.loadNewerCalls)
            assertNull(harness.session.edgeState.value)
            assertEquals(listOf("m1", "m2"), harness.controller.queuedMessageIds())
        }

    @Test
    fun aPreviousMessageJumpChosenBeforeSpeechAdvancedLeavesPlaybackAlone() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m1", "m2", "m3")
            harness.finishSpeaking()
            val chosenOn = harness.cursor()

            harness.finishSpeaking()
            advanceUntilIdle()
            val spoken = harness.engine.spoken.size
            val olderLoads = harness.pager.loadOlderCalls
            harness.session.previousMessage(chosenOn)
            advanceUntilIdle()

            assertEquals(2, harness.messageIndex())
            assertEquals(spoken, harness.engine.spoken.size)
            assertEquals(olderLoads, harness.pager.loadOlderCalls)
            assertNull(harness.session.edgeState.value)
        }

    @Test
    fun theControllerRejectsAStaleCursorInBothDirections() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m1", "m2", "m3")
            val chosenOn = harness.cursor()
            harness.finishSpeaking()
            val before = harness.controller.state.value

            assertNull(harness.controller.skipNextMessageFrom(chosenOn, deferAtEdge = true))
            assertNull(harness.controller.skipPreviousMessageFrom(chosenOn, deferAtEdge = true))
            assertEquals(before, harness.controller.state.value)
        }

    @Test
    fun aMatchingCursorMovesExactlyOneMessageEachWay() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m1", "m2", "m3")

            var spoken = harness.engine.spoken.size
            harness.session.nextMessage(harness.cursor())
            advanceUntilIdle()
            assertEquals(1, harness.messageIndex())
            assertTrue(
                "m2 starts",
                harness.engine.spoken
                    .drop(spoken)
                    .any { "Text m2." in it.text },
            )

            spoken = harness.engine.spoken.size
            harness.session.previousMessage(harness.cursor())
            advanceUntilIdle()
            assertEquals(0, harness.messageIndex())
            assertTrue(
                "m1 starts again",
                harness.engine.spoken
                    .drop(spoken)
                    .any { "Text m1." in it.text },
            )
        }

    @Test
    fun aMatchingCursorAtTheNewerEdgePagesOnce() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1")
            harness.pager.newerPages.addLast(listOf(harness.record("m2")))
            harness.speakConversation("m1")

            harness.session.nextMessage(harness.cursor())
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadNewerCalls)
            assertEquals(listOf("m1", "m2"), harness.controller.queuedMessageIds())
            assertEquals(1, harness.messageIndex())
        }

    @Test
    fun aMatchingCursorAtTheOlderEdgePagesOnce() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m3")
            harness.pager.olderPages.addLast(listOf(harness.record("m1"), harness.record("m2")))
            harness.speakConversation("m3")

            harness.session.previousMessage(harness.cursor())
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2", "m3"), harness.controller.queuedMessageIds())
            assertEquals(1, harness.messageIndex())
        }

    @Test
    fun theTransportMenuAndHistorySessionCarryTheCursorToTheLockedCheck() {
        val bar = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/TtsTransportBar.kt")
        assertTrue(
            "Previous message hands over the message the menu was chosen on",
            "onPreviousMessage = { if (canJumpMessage()) onPreviousMessage(TtsMessageCursor.of(state)) }" in bar,
        )
        assertTrue(
            "Next message hands over the message the menu was chosen on",
            "onNextMessage = { if (canJumpMessage()) onNextMessage(TtsMessageCursor.of(state)) }" in bar,
        )
        assertTrue(
            "the bar routes both jumps through the history session",
            "onPreviousMessage = { chosenOn -> appState.ttsHistorySession.previousMessage(chosenOn) }" in bar &&
                "onNextMessage = { chosenOn -> appState.ttsHistorySession.nextMessage(chosenOn) }" in bar,
        )

        val session = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsHistorySession.kt")
        assertTrue("controller.skipNextMessageFrom(from, defer)" in session.functionBody("nextMessage"))
        assertTrue("controller.skipPreviousMessageFrom(from, defer)" in session.functionBody("previousMessage"))

        val cursor = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsMessageCursor.kt")
        for (jump in listOf("skipNextMessageFrom", "skipPreviousMessageFrom")) {
            val body =
                cursor
                    .substringAfter("fun TtsController.$jump(")
                    .substringBefore("\n\n")
                    .replace(Regex("\\s+"), " ")
            assertTrue(
                "$jump checks the cursor under the controller lock that speech completion holds",
                "synchronized(this) { if (expected?.matches(state.value) == false) null else" in body,
            )
        }
        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsController.kt")
        for (locked in listOf("fun skipNextMessage(", "fun skipPreviousMessage(", "private fun onDone(")) {
            assertTrue(
                "$locked holds the controller monitor the cursor check uses",
                controller.substringBefore(locked).trimEnd().endsWith("@Synchronized"),
            )
        }
    }

    private fun SessionHarness.cursor(): TtsMessageCursor = TtsMessageCursor.of(controller.state.value)

    private fun SessionHarness.messageIndex(): Int = (controller.state.value as TtsState.Speaking).messageIndex

    /**
     * The speech engine finishes the utterance of the message being read, the way a completion callback would. Later
     * messages may already be submitted ahead of it, so this is the newest submission of the current message.
     */
    private fun SessionHarness.finishSpeaking() {
        val current = controller.queuedMessageIds()[messageIndex()]
        val utterance = engine.spoken.indexOfLast { "Text $current." in it.text }
        check(utterance >= 0) { "no utterance for $current" }
        engine.complete(utterance)
    }
}
