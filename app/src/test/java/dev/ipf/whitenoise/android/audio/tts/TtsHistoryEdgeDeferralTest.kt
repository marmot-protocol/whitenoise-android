package dev.ipf.whitenoise.android.audio.tts

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * A read-aloud session whose final chunk finishes while a history page is still
 * in flight: the queue parks that terminal instead of ending, and each way the
 * request can settle resolves it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TtsHistoryEdgeDeferralTest {
    private fun TestScope.settleGatedNextMessage(
        harness: SessionHarness,
        onParked: () -> Unit = {},
    ) {
        val gate = harness.gateNewerLoad()
        harness.session.nextMessage()
        // The job is suspended INSIDE loadNewer, so the queue genuinely
        // runs out of chunks while the page is still in flight.
        runCurrent()
        harness.engine.complete(0)
        onParked()
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun aFinalUtteranceFinishingDuringANewerPageLoadPlaysTheLoadedTarget() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.addNewerPage("m2")
            harness.speakConversation("m1")

            settleGatedNextMessage(harness) {
                assertTrue(harness.state is TtsState.Speaking)
                assertEquals(0, harness.focus.releases)
            }

            assertNull(harness.edgeState)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertEquals(1, harness.speakingState.messageIndex)
            assertEquals("Nm2: Text m2.", harness.lastSpokenText())
            assertEquals(0, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalCompletesNaturallyWhenTheEdgeReachesTheEndOfHistory() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            // The page arrives but holds nothing speakable, so the walk ends on
            // a genuine end of history.
            harness.addUnspeakableNewerPage("u1")
            harness.speakConversation("m1")

            settleGatedNextMessage(harness) { assertTrue(harness.state is TtsState.Speaking) }

            assertNull(harness.edgeState)
            // The request survived the terminal chunk and reached its verdict.
            assertTrue(harness.pager.newerPages.isEmpty())
            val state = harness.state as TtsState.Idle
            assertEquals(1, state.messageIndex)
            assertEquals(1, state.messageCount)
            assertEquals(1, state.chunkCount)
            // Natural completion, not a replay: one utterance, from the queue's
            // first generation, so no restart ran before or after the settle.
            assertEquals(listOf("Nm1: Text m1."), harness.spokenTexts())
            assertEquals(listOf(1L), harness.spokenGenerations())
            assertEquals(1, harness.focus.releases)
            assertTrue(harness.session.allowsLiveAppend())
        }

    @Test
    fun aNewerEdgeTapCompletesTheSessionWhenHistoryRunsOutMidMessage() =
        runSessionTest { harness ->
            harness.loadRecord("m1", sentences = 3)
            harness.speakEntry("m1", sentences = 3)

            // Nothing parks — the tap alone has to end the session, exactly as
            // an undeferred tap at the tail always did.
            harness.session.nextMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(3, harness.engine.spoken.size)
            assertEquals(1, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalAtTheOlderEdgeRestartsTheFirstMessageWhenHistoryRunsOut() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2", "m3")
            harness.addUnspeakableOlderPage("u1")
            harness.speakConversation("m1", "m2", "m3")
            val gate = harness.gateOlderLoad()

            harness.session.previousMessage()
            runCurrent()
            // The whole window plays out while the page is in flight, so by
            // settle time the cursor sits on the window's LAST message.
            repeat(3) { harness.engine.complete(it) }
            gate.complete(Unit)
            advanceUntilIdle()

            // The older edge keeps its own pre-paging semantics: the tap
            // restarts the first message rather than stepping back from
            // wherever playback drifted to.
            assertNull(harness.edgeState)
            val state = harness.speakingState
            assertEquals(0, state.chunkIndex)
            assertEquals(0, state.messageIndex)
            assertEquals(listOf("Nm1: Text m1.", "Nm2: Text m2.", "Nm3: Text m3."), harness.lastSpokenTexts(3))
            assertEquals(listOf(1L, 1L, 1L, 2L, 2L, 2L), harness.spokenGenerations())
            assertEquals(0, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalPausesAndKeepsARetryableCursorWhenTheEdgeLoadFails() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.addNewerPage("m2")
            harness.pager.failNextNewerLoads = 1
            harness.speakConversation("m1")

            settleGatedNextMessage(harness)

            assertEquals(TtsHistoryEdgeState.Failed(TtsHistoryDirection.Newer), harness.edgeState)
            // The parked chunk was already spoken, so a failed load has nothing
            // left to play: it pauses on the retryable cursor and hands audio
            // focus back instead of suppressing other apps in silence.
            assertEquals(pausedTts(0, 1, 0, 1, "Text m1."), harness.state)
            assertEquals(listOf("m1"), harness.queuedIds)
            assertEquals(1, harness.focus.releases)
            assertEquals(1, harness.engine.spoken.size)

            harness.session.nextMessage()
            advanceUntilIdle()

            // Re-tapping pages again and repositions, like any paused
            // navigation: playback picks the target up on resume.
            assertNull(harness.edgeState)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertEquals(pausedTts(1, 2, 1, 2, "Text m2.", messageProgressGeneration = 2L), harness.state)

            harness.controller.resume()

            assertEquals(1, harness.speakingState.messageIndex)
            assertEquals("Nm2: Text m2.", harness.lastSpokenText())
        }

    @Test
    fun aParkedTerminalCompletesWhenTheEdgeRequestStopsAtItsPageBound() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            repeat(7) { page -> harness.addUnspeakableNewerPage("u$page") }
            harness.speakConversation("m1")

            settleGatedNextMessage(harness)

            assertNull(harness.edgeState)
            assertEquals(6, harness.pager.loadNewerCalls)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(1, harness.engine.spoken.size)
            assertEquals(1, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalCompletesWhenTheLoadedTargetTurnsOutUnspeakable() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m1")
            // The record projects, but to nothing sayable, so the window
            // extension is refused and the park has nothing left to play.
            harness.pager.speakableTextById["m2"] = " "

            harness.session.nextMessage()
            harness.engine.complete(0)
            assertTrue(harness.state is TtsState.Speaking)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(1, harness.engine.spoken.size)
            assertEquals(1, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalRetainsSessionWhenTargetMutatesDuringInitialProjection() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m1")
            // Target mutates/revokes during initial suspended projection: walk returns StaleCandidates -> Retained.
            harness.pager.onProjectSpeakable = { id ->
                if (id == "m2") {
                    val idx = harness.pager.loaded.indexOfFirst { it.messageIdHex == "m2" }
                    if (idx >= 0) {
                        harness.pager.loaded[idx] = harness.pager.loaded[idx].copy(invalidated = true)
                    }
                }
            }

            harness.session.nextMessage()
            harness.engine.complete(0)
            assertTrue(harness.state is TtsState.Speaking)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(
                "stale initial projection must settle Retained (Paused) instead of completing Idle",
                harness.state is TtsState.Paused,
            )
            assertEquals(listOf("m1"), harness.queuedIds)
            assertEquals(1, harness.engine.spoken.size)
        }

    @Test
    fun aParkedTerminalRetainsSessionWhenTargetBecomesStaleDuringOffLockPreparation() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m1")
            // Target mutates AFTER walk Found + off-lock preparation, right before applyFoundHistoryExtension.
            harness.session.settlementAwaiterForTests = {
                val idx = harness.pager.loaded.indexOfFirst { it.messageIdHex == "m2" }
                if (idx >= 0) {
                    harness.pager.loaded[idx] = harness.pager.loaded[idx].copy(invalidated = true)
                }
            }

            harness.session.nextMessage()
            harness.engine.complete(0)
            assertTrue(harness.state is TtsState.Speaking)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(
                "stale off-lock preparation must settle Retained (Paused) instead of completing Idle",
                harness.state is TtsState.Paused,
            )
            assertEquals(listOf("m1"), harness.queuedIds)
            assertEquals(1, harness.engine.spoken.size)
        }

    @Test
    fun anEdgeResolveLandingAfterTheQueueStoppedResurrectsNothing() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m1")
            // Stopping from inside the walk models an audio-focus surrender:
            // the queue is gone while the session's own clear is still queued
            // behind this job, so the resolve really does run against it.
            harness.pager.onProjectSpeakable = { harness.controller.stop() }

            harness.session.nextMessage()
            harness.engine.complete(0)
            assertTrue(harness.state is TtsState.Speaking)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.queuedIds.isEmpty())
            assertEquals(1, harness.engine.spoken.size)
            // The stop released focus, the stale resolve must not release again.
            assertEquals(1, harness.focus.releases)
        }

    @Test
    fun aLiveArrivalAfterAFailedEdgeLoadQueuesBehindThePausedCursor() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.addNewerPage("m2")
            harness.pager.failNextNewerLoads = 1
            harness.speakConversation("m1")

            settleGatedNextMessage(harness)

            // The failed request retained the cursor, so appends are allowed
            // again — and land on a session the failure left paused.
            assertTrue(harness.session.allowsLiveAppend())
            assertTrue(harness.controller.appendSpeech(harness.entry("m3"), Locale.US))
            assertEquals(pausedTts(0, 2, 0, 2, "Text m1."), harness.state)
            assertEquals(1, harness.engine.spoken.size)

            harness.controller.resume()

            assertEquals(listOf("Nm1: Text m1.", "Nm3: Text m3."), harness.lastSpokenTexts(2))
            harness.engine.complete(1)
            harness.engine.complete(2)

            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun aMultiSentenceTerminalParksOnlyAfterItsLastSentence() =
        runSessionTest { harness ->
            harness.loadRecord("m1", sentences = 3)
            harness.addNewerPage("m2")
            harness.speakEntry("m1", sentences = 3)
            val gate = harness.gateNewerLoad()

            harness.session.nextMessage()
            runCurrent()
            harness.engine.complete(0)
            harness.engine.complete(1)
            // Progress has to reach the last sentence: parking a chunk early
            // would strand it, reporting sentence 2 of 3 while 3 plays.
            assertEquals(2, harness.state.sentenceIndexWithinMessage)
            harness.engine.complete(2)
            assertTrue(harness.state is TtsState.Speaking)

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("Nm1: Text m1.", "More m1 2.", "More m1 3.", "Nm2: Text m2."), harness.spokenTexts())
            assertEquals(1, harness.speakingState.messageIndex)
            assertEquals(0, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalAtTheNewerSentenceEdgePlaysTheLoadedTarget() =
        runSessionTest { harness ->
            harness.loadRecord("m1", sentences = 2)
            harness.addNewerPage("m2")
            harness.speakEntry("m1", sentences = 2)
            val gate = harness.gateNewerLoad()

            // Tapped on the last sentence, so this is a genuine newer crossing.
            harness.engine.complete(0)
            harness.session.nextSentence()
            runCurrent()
            harness.engine.complete(1)
            assertTrue(harness.state is TtsState.Speaking)

            gate.complete(Unit)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertEquals("Nm2: Text m2.", harness.lastSpokenText())
            assertEquals(0, harness.focus.releases)
        }

    @Test
    fun aParkedTerminalAtTheOlderSentenceEdgeLandsOnTheLoadedLastSentence() =
        runSessionTest { harness ->
            harness.loadRecord("m2", sentences = 2)
            harness.addOlderSentencePage("m1", sentences = 2)
            harness.speakEntry("m2", sentences = 2)
            val gate = harness.gateOlderLoad()

            harness.session.previousSentence()
            runCurrent()
            harness.engine.complete(0)
            harness.engine.complete(1)
            assertTrue(harness.state is TtsState.Speaking)

            gate.complete(Unit)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            // A previous-sentence tap lands on the loaded message's LAST
            // sentence, not its first.
            assertEquals(
                speakingTts(
                    1,
                    4,
                    0,
                    2,
                    "Text m1. More m1 2.",
                    sentenceIndex = 1,
                    sentenceCount = 2,
                    messageProgressGeneration = 2L,
                ),
                harness.state,
            )
            assertEquals("Nm1: More m1 2.", harness.engine.spoken[2].text)
            assertEquals(0, harness.focus.releases)
        }
}
