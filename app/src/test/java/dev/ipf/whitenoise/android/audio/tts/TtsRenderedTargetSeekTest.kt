package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekResolver
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TtsRenderedTargetSeekTest {
    private fun seekTest(block: suspend TestScope.(SessionHarness) -> Unit) =
        runTest { block(SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))) }

    private fun SessionHarness.seekRendered(
        id: String,
        timelineAt: ULong,
        expectedSource: TtsConversationSource = session.conversationSource.value!!,
        onCommitted: () -> Unit = {},
        resolveTarget: suspend () -> TtsRenderedSeekRequest?,
    ): Boolean = session.requestRenderedSentenceSeek(id, timelineAt, expectedSource, resolveTarget, onCommitted)

    @Test
    fun finalUtteranceCanFinishWhileRenderedSeekPreparesWithoutLosingItsIntent() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val session = harness.state.sessionId
            val preparation = CompletableDeferred<Unit>()
            val committed = CompletableDeferred<Unit>()
            assertTrue(
                harness.seekRendered("m2", 2uL, onCommitted = { committed.complete(Unit) }) {
                    preparation.await()
                    request(harness, "m2")
                },
            )
            runCurrent()
            harness.engine.complete(0)
            runCurrent()
            assertEquals(session, harness.state.sessionId)
            assertFalse(harness.state is TtsState.Idle)
            preparation.complete(Unit)
            committed.await()
            assertEquals(session, harness.state.sessionId)
            assertEquals("m2", harness.state.passage?.messageIdHex)
            assertEquals(1, harness.state.sentenceIndexWithinMessage)
            harness.engine.completeLast()
            runCurrent()
            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun replacementKeepsSessionWhenFinalUtteranceCompletesDuringOldProjectionCancellation() =
        runTest {
            val harness =
                SessionHarness(
                    this,
                    UnconfinedTestDispatcher(testScheduler),
                    preparationDispatcher = StandardTestDispatcher(testScheduler),
                )
            harness.speakConversation("m1")
            val sessionId = harness.state.sessionId
            val source = harness.session.conversationSource.value!!
            val oldGate = CompletableDeferred<Unit>()
            var cancellationCompletedSpeech = false
            assertTrue(
                harness.seekRendered(
                    "m2",
                    2uL,
                    expectedSource = source,
                    onCommitted = { error("The cancelled projection must not commit") },
                ) {
                    try {
                        oldGate.await()
                        request(harness, "m2")
                    } finally {
                        // Unconfined cancellation runs this callback before replacement re-arms.
                        harness.engine.complete(0)
                        cancellationCompletedSpeech = true
                    }
                },
            )
            val committed = CompletableDeferred<Unit>()
            assertTrue(
                harness.seekRendered("m3", 3uL, expectedSource = source, onCommitted = { committed.complete(Unit) }) {
                    request(harness, "m3")
                },
            )
            committed.await()
            assertTrue(cancellationCompletedSpeech)
            assertEquals(sessionId, harness.state.sessionId)
            assertEquals("m3", harness.state.passage?.messageIdHex)
            harness.engine.completeLast()
            runCurrent()
            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun renderedHitInstallsSecondRepeatedSentenceInTheSameSession() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val session = harness.state.sessionId
            assertTrue(harness.controller.installRenderedSeekTarget(request(harness, "m2"), session) { true })
            assertEquals(session, harness.state.sessionId)
            assertEquals("m2", harness.state.passage?.messageIdHex)
            assertEquals(1, harness.state.sentenceIndexWithinMessage)
        }

    @Test
    fun staleSourceLeavesOriginalCursorAndSpeechUntouched() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val state = harness.state
            val spoken = harness.spokenTexts()
            assertFalse(
                harness.controller.installRenderedSeekTarget(
                    request(harness, "m2", canCommit = { false }),
                    state.sessionId,
                ) { true },
            )
            assertEquals(state, harness.state)
            assertEquals(spoken, harness.spokenTexts())
        }

    @Test
    fun pausedSeekKeepsExistingDirectSeekPlaybackIntent() =
        seekTest { harness ->
            harness.speakConversation("m1")
            harness.controller.pause()
            val session = harness.state.sessionId
            val focusRequests = harness.focus.acquires
            assertTrue(harness.controller.installRenderedSeekTarget(request(harness, "m2"), session) { true })
            assertEquals(session, harness.state.sessionId)
            assertTrue(harness.state is TtsState.Speaking)
            assertEquals(focusRequests + 1, harness.focus.acquires)
        }

    @Test
    fun newerIntentCancelsOlderProjectionBeforeItCanReachPlayback() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val state = harness.state
            val gate = CompletableDeferred<Unit>()
            var oldProjectionFinished = false
            assertTrue(
                harness.seekRendered("m2", 2uL, onCommitted = { error("An unresolved target must not commit") }) {
                    gate.await()
                    oldProjectionFinished = true
                    null
                },
            )
            runCurrent()
            harness.seekRendered("m3", 3uL) { null }
            advanceUntilIdle()
            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(oldProjectionFinished)
            assertEquals(state.sessionId, harness.state.sessionId)
            assertEquals(listOf("m1"), harness.queuedIds)
        }

    @Test
    fun unresolvedRenderedTapSettlesAnInterruptedEdgeWalk() =
        seekTest { harness ->
            harness.loadTimeline("m1")
            harness.addNewerPage("m2")
            val pageGate = harness.gateNewerLoad()
            harness.speakConversation("m1")
            harness.session.nextMessage()
            runCurrent()
            assertTrue(harness.edgeState is TtsHistoryEdgeState.Loading)
            harness.seekRendered("m3", 3uL) { null }
            advanceUntilIdle()
            harness.engine.complete(0)
            advanceUntilIdle()
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(null, harness.edgeState)
            pageGate.complete(Unit)
            advanceUntilIdle()
            // Finishing speech releases the queue; the cancelled page must not resurrect it.
            assertTrue(harness.queuedIds.isEmpty())
            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun foreignConversationCannotCancelOrReplaceTheActiveSession() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val state = harness.state
            val owner = harness.session.conversationSource.value!!
            val foreignOwners =
                listOf(owner.copy(accountRef = "another-account"), owner.copy(groupIdHex = "another-group"))
            for (foreignOwner in foreignOwners) {
                assertFalse(
                    harness.seekRendered(
                        "m2",
                        2uL,
                        expectedSource = foreignOwner,
                        onCommitted = { error("A foreign conversation must not commit") },
                    ) { error("A foreign conversation must not project a target") },
                )
            }
            assertEquals(state, harness.state)
            assertEquals(null, harness.edgeState)
        }

    @Test
    fun transportNavigationCancelsPendingRenderedProjection() =
        seekTest { harness ->
            harness.speakEntry("m1", sentences = 2)
            val gate = CompletableDeferred<Unit>()
            var projectionFinished = false
            harness.seekRendered("m2", 2uL, onCommitted = { error("An unresolved target must not commit") }) {
                gate.await()
                projectionFinished = true
                null
            }
            runCurrent()
            harness.session.nextSentence()
            advanceUntilIdle()
            assertEquals(1, harness.state.sentenceIndexWithinMessage)
            assertEquals(null, harness.edgeState)
            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(projectionFinished)
        }

    @Test
    fun transportAtFirstSentenceCancelsDeferralWithoutMovingTheCursor() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val gate = CompletableDeferred<Unit>()
            harness.seekRendered("m2", 2uL, onCommitted = { error("A cancelled target must not commit") }) {
                gate.await()
                null
            }
            runCurrent()
            harness.session.previousSentence()
            runCurrent()
            assertEquals(0, harness.state.sentenceIndexWithinMessage)
            // Previous at the first sentence still attempts the existing older-history edge.
            assertEquals(TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older), harness.edgeState)
            harness.engine.completeLast()
            runCurrent()
            assertTrue(harness.state is TtsState.Idle)
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun unmappableRenderedSeekDoesNotLoseALiveArrivalDuringPreparation() =
        seekTest { harness ->
            harness.loadTimeline("m1")
            harness.speakConversation("m1")
            val gate = CompletableDeferred<Unit>()
            harness.seekRendered("unmapped", 0uL, onCommitted = { error("An unmapped request cannot commit") }) {
                gate.await()
                null
            }
            runCurrent()
            assertTrue(harness.edgeState is TtsHistoryEdgeState.Loading)
            harness.loadRecord("m2")
            assertTrue(harness.session.allowsLiveAppend())
            assertTrue(harness.controller.appendSpeech(harness.entry("m2"), Locale.US))
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            // This fixture has no rendered spans, so passage is deliberately null.
            val state = harness.state
            assertTrue(state is TtsState.Speaking)
            assertEquals(0, state.messageIndex)
            assertEquals(0, state.sentenceIndexWithinMessage)
            assertEquals("Text m1.", state.messagePreview)
            assertEquals(null, harness.edgeState)
        }

    @Test
    fun stalledRenderedProjectionRetainsAResumableCursorAtTheDeadline() =
        seekTest { harness ->
            harness.speakConversation("m1")
            val sessionId = harness.state.sessionId
            val gate = CompletableDeferred<Unit>()
            assertTrue(
                harness.seekRendered("m2", 2uL, onCommitted = { error("A timed-out projection must not commit") }) {
                    gate.await()
                    request(harness, "m2")
                },
            )
            runCurrent()
            harness.engine.complete(0)
            runCurrent()
            assertTrue(harness.state is TtsState.Preparing)
            advanceTimeBy(4_999)
            runCurrent()
            assertTrue(harness.state is TtsState.Preparing)
            advanceTimeBy(1)
            runCurrent()
            val retained = harness.state
            assertTrue(retained is TtsState.Paused)
            assertEquals(sessionId, retained.sessionId)
            assertEquals(listOf("m1"), harness.queuedIds)
            assertEquals(null, harness.edgeState)
            assertEquals(1, harness.engine.spoken.size)
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(retained, harness.state)
            assertEquals(1, harness.engine.spoken.size)
            harness.controller.resume()
            assertTrue(harness.state is TtsState.Speaking)
            harness.engine.completeLast()
            assertTrue(harness.state is TtsState.Idle)
        }

    private fun request(
        harness: SessionHarness,
        id: String,
        canCommit: () -> Boolean = { true },
    ): TtsRenderedSeekRequest {
        val original = harness.entry(id, sentences = 2).copy(text = "Repeat. Repeat.")
        val entry =
            original.copy(
                projectionId = "rendered-$id",
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(
                            TtsTextRange(0, original.text.length),
                            TtsVisibleTextSpan("plain", 0, original.text.length),
                        ),
                    ),
                visibleLeaves = mapOf("plain" to original.text),
            )
        return TtsRenderedSeekRequest(
            entry,
            sentenceIndex = { prepared ->
                val hit = PreparedRenderedHit("plain", entry.text, entry.text.lastIndexOf("Repeat"))
                (PreparedSeekResolver.resolve(prepared, hit) as? PreparedSeekTarget.Sentence)?.ordinal
            },
            canCommit = canCommit,
        )
    }
}
