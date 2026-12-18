package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.audio.heldUntilReleased
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Session-level pagination behavior against the real controller, queue, and
 * chunker — only the speech engine and the conversation pager are fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TtsHistorySessionTest {
    /** Older-edge sentence navigation lands on the preceding message's final sentence. */
    @Test
    fun previousSentencePagesOlderAndTargetsTheLastLogicalSentence() =
        runSessionTest { harness ->
            harness.loadRecord("m2", sentences = 2)
            harness.addOlderSentencePage("m1", sentences = 3)
            harness.speakEntry("m2", sentences = 2)

            harness.session.previousSentence()
            advanceUntilIdle()

            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            val state = harness.speakingState
            assertEquals(0, state.messageIndex)
            assertEquals(2, state.sentenceIndexWithinMessage)
            assertTrue(harness.spokenTexts().any { it == "Nm1: More m1 3." })
        }

    /** Newer-edge sentence navigation pages once and targets the next message's first sentence. */
    @Test
    fun nextSentencePagesNewerAndTargetsTheFirstLogicalSentence() =
        runSessionTest { harness ->
            harness.loadRecord("m1", sentences = 2)
            harness.addNewerSentencePage("m2", sentences = 3)
            harness.speakEntry("m1", sentences = 2)

            harness.session.nextSentence()
            assertEquals(1, harness.state.sentenceIndexWithinMessage)
            harness.session.nextSentence()
            advanceUntilIdle()

            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            val state = harness.speakingState
            assertEquals(1, state.messageIndex)
            assertEquals(0, state.sentenceIndexWithinMessage)
            assertTrue(harness.spokenTexts().any { it == "Nm2: Text m2." })
        }

    @Test
    fun conversationSourceUsesThePlaybackSessionAndClearsAtItsTerminalBoundary() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.speakConversation("m1")

            assertEquals(
                TtsConversationSource(
                    accountRef = "account",
                    groupIdHex = "group",
                    sessionId = harness.state.sessionId,
                ),
                harness.session.conversationSource.value,
            )

            harness.controller.stop()
            runCurrent()

            assertNull(harness.session.conversationSource.value)
        }

    @Test
    fun previousMessageAtHeadSpeaksTheNearestOlderSpeakableFromTheLoadedTimeline() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m3")

            harness.session.previousMessage()
            assertEquals(TtsHistoryEdgeState.Loading(TtsHistoryDirection.Older), harness.edgeState)
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m1", "m2", "m3"), harness.queuedIds)
            val state = harness.speakingState
            assertEquals(1, state.messageIndex)
            assertEquals(3, state.messageCount)
            assertEquals("Nm2: Text m2.", harness.lastSpokenTexts(2).first())
            assertEquals(0, harness.pager.loadOlderCalls)
        }

    @Test
    fun previousMessagePagesOlderWhenTheLoadedWindowIsExhausted() =
        runSessionTest { harness ->
            harness.loadTimeline("m3")
            harness.addOlderPage("m1", "m2")
            harness.speakConversation("m3")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2", "m3"), harness.queuedIds)
            assertEquals(1, harness.speakingState.messageIndex)
        }

    @Test
    fun previousMessageSkipsUnspeakableRecordsAcrossMultiplePages() =
        runSessionTest { harness ->
            harness.loadTimeline("m4")
            harness.addUnspeakableOlderPage("u3")
            harness.addOlderPage("m2")
            harness.speakConversation("m4")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(2, harness.pager.loadOlderCalls)
            assertEquals(listOf("m2", "m4"), harness.queuedIds)
            assertEquals("Nm2: Text m2.", harness.lastSpokenTexts(2).first())
        }

    @Test
    fun trueBeginningOfHistoryRestartsTheFirstMessageWithoutErrorOrCompletion() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.speakConversation("m1")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Speaking)
            assertEquals(0, harness.state.chunkIndex)
        }

    @Test
    fun trueEndOfHistoryCompletesTheSessionNaturally() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.speakConversation("m1")

            harness.session.nextMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Idle)
        }

    @Test
    fun nextMessageAtTailPagesNewerAndSpeaksTheTarget() =
        runSessionTest { harness ->
            harness.loadTimeline("m1")
            harness.addNewerPage("m2", "m3")
            harness.speakConversation("m1")

            harness.session.nextMessage()
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadNewerCalls)
            assertEquals(listOf("m1", "m2", "m3"), harness.queuedIds)
            assertEquals(1, harness.speakingState.messageIndex)
            assertEquals("Nm2: Text m2.", harness.lastSpokenTexts(2).first())
        }

    @Test
    fun failedEdgeLoadKeepsTheCursorAndTheNextTapRetriesOnlyThatRequest() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.pager.failNextOlderLoads = 1
            harness.speakConversation("m2")
            val stateBefore = harness.state

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older), harness.edgeState)
            assertEquals(stateBefore, harness.state)
            assertEquals(1, harness.pager.loadOlderCalls)
            assertEquals(listOf("m2"), harness.queuedIds)

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(2, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
        }

    @Test
    fun edgeTapsWhileLoadingCoalesceIntoASingleRequest() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")

            repeat(3) { harness.session.previousMessage() }
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
        }

    @Test
    fun aTapWhileAPageJobIsGenuinelyInFlightStartsNoSecondJob() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")
            val gate = harness.gateOlderLoad()

            harness.session.previousMessage()
            // The job is now suspended INSIDE loadOlder, not merely scheduled —
            // a second tap here exercises the concurrent-jobs guard for real.
            runCurrent()
            assertEquals(1, harness.pager.loadOlderCalls)
            harness.session.previousMessage()
            runCurrent()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(1, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2"), harness.queuedIds)
            assertEquals(0, harness.speakingState.messageIndex)
        }

    @Test
    fun stopMidLoadCancelsThePageJobAndDropsItsCompletion() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")

            harness.session.previousMessage()
            harness.controller.stop()
            harness.session.onSessionCleared()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.queuedIds.isEmpty())
        }

    @Test
    fun aNewManualStartMidLoadInvalidatesTheStaleCompletion() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")
            harness.session.previousMessage()

            harness.speakConversation("m9")
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m9"), harness.queuedIds)
        }

    @Test
    fun anInvalidationWhileTheJobIsMidFlightLeavesItsLateCompletionInert() =
        runSessionTest { harness ->
            // The anchor is missing from the loaded window and unrecoverable,
            // so the walk would end in a retryable failure — but a new manual
            // start lands while the job is mid-flight, so that late failure
            // belongs to a dead generation and must not surface.
            harness.loadTimeline("t1")
            harness.speakConversation("m2")
            harness.pager.onEnsureLoaded = { harness.speakConversation("m9") }

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m9"), harness.queuedIds)
            assertTrue(harness.state is TtsState.Speaking)
        }

    /** Proves invalidation cannot replace the queue during accepted edge settlement. */
    @Test
    fun invalidationWaitsForAtomicEdgeSettlementBeforeReplacingTheQueue() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")
            val invalidationEntered = CountDownLatch(1)
            val invalidationFinished = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            val invalidator = AtomicReference<Thread>()
            try {
                harness.session.settlementAwaiterForTests = {
                    executor.submit {
                        invalidator.set(Thread.currentThread())
                        invalidationEntered.countDown()
                        harness.session.onSessionCleared()
                        harness.speakConversation("m9")
                        invalidationFinished.countDown()
                    }
                    invalidationEntered.awaitSignal()
                    assertTrue(
                        "queue replacement must wait until accepted settlement finishes",
                        heldUntilReleased(invalidator.get(), invalidationFinished),
                    )
                }

                harness.session.previousMessage()
                advanceUntilIdle()
                invalidationFinished.awaitSignal()

                assertEquals(listOf("m9"), harness.queuedIds)
                assertTrue(harness.state is TtsState.Speaking)
            } finally {
                harness.session.settlementAwaiterForTests = null
                executor.shutdownNow()
            }
        }

    @Test
    fun naturalCompletionDetachesTheSessionWithoutAnExplicitClear() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            // Queue tail m1 is not the timeline tail, so the session starts
            // detached — only the completion collector can restore appends.
            harness.speakConversation("m1")
            advanceUntilIdle()
            assertFalse(harness.session.allowsLiveAppend())

            harness.completeAllSpeaking()
            assertTrue(harness.state is TtsState.Idle)
            advanceUntilIdle()

            assertTrue(harness.session.allowsLiveAppend())
            harness.session.nextMessage()
            advanceUntilIdle()
            assertEquals(0, harness.pager.loadNewerCalls)
        }

    @Test
    fun pausedEdgeNavigationRepositionsSilentlyAndSpeaksOnResume() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m2")
            harness.controller.pause()
            val spokenBefore = harness.engine.spoken.size

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            val paused = harness.pausedState
            assertEquals(0, paused.messageIndex)
            assertEquals(2, paused.messageCount)
            assertEquals(spokenBefore, harness.engine.spoken.size)

            harness.controller.resume()

            assertEquals("Nm1: Text m1.", harness.lastSpokenTexts(2).first())
        }

    @Test
    fun pagingAwayFromTheLiveTailRefusesLiveAppends() =
        runSessionTest { harness ->
            val queued = (11..60).map { "m%02d".format(it) }
            val older = (1..10).map { "m%02d".format(it) }
            harness.loadTimeline(*(older + queued).toTypedArray())
            harness.speakConversation(*queued.toTypedArray())
            assertTrue(harness.session.allowsLiveAppend())
            harness.loadRecord("m61")
            assertTrue(harness.session.allowsLiveAppend())
            assertTrue(harness.controller.appendSpeech(harness.entry("m61"), Locale.US))

            harness.session.previousMessage()
            advanceUntilIdle()

            // 51 queued + 10 older overflows the window cap and evicts the
            // newest tail, detaching the session from the live edge.
            assertEquals(TTS_HISTORY_WINDOW_MAX_MESSAGES, harness.queuedIds.size)
            assertEquals("m01", harness.queuedIds.first())
            assertFalse(harness.session.allowsLiveAppend())
        }

    @Test
    fun aTimelineWindowTrimIsNotMistakenForALiveArrival() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m1", "m2", "m3")
            assertTrue(harness.session.allowsLiveAppend())

            // Paging the chat older replaces the subscription window and trims
            // the newest rows — the window's new last id is an OLD message.
            harness.pager.loaded.removeAll { it.messageIdHex == "m3" }
            harness.pager.loaded.add(0, harness.record("m0"))

            assertFalse(harness.session.allowsLiveAppend())
        }

    @Test
    fun aGenuineArrivalKeepsAppendsFlowingAndAdvancesTheKnownTail() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m1", "m2")

            harness.loadRecord("m3")
            assertTrue(harness.session.allowsLiveAppend())

            // The verified tail moved to m3, so a trim dropping m3 now refuses.
            harness.pager.loaded.removeAll { it.messageIdHex == "m3" }
            assertFalse(harness.session.allowsLiveAppend())
        }

    @Test
    fun aLocalOnlyTailIsNeverTrackedAsTheLiveTimelineTail() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            // An in-flight send sits at the window tail under a temp id that
            // disappears once its projection lands.
            harness.loadLocalOnlyRow("temp1")
            harness.speakConversation("m1", "m2")

            harness.pager.loaded.removeAll { it.messageIdHex == "temp1" }
            harness.loadRecord("m3")

            assertTrue(harness.session.allowsLiveAppend())

            // The tracked tail advanced onto the arrival, so a trim of it refuses.
            harness.pager.loaded.removeAll { it.messageIdHex == "m3" }
            assertFalse(harness.session.allowsLiveAppend())
        }

    @Test
    fun appendsAreRefusedWhileAnEdgeLoadOwnsTheWindow() =
        runSessionTest { harness ->
            harness.loadTimeline("m2")
            harness.addOlderPage("m1")
            harness.speakConversation("m2")
            val gate = harness.gateOlderLoad()

            harness.session.previousMessage()
            assertFalse(harness.session.allowsLiveAppend())
            assertTrue(harness.session.liveAppendDeferred)
            var settled = false
            val waiter =
                launch {
                    harness.session.edgeState.first { !harness.session.liveAppendDeferred }
                    settled = true
                }
            runCurrent()
            assertFalse(settled)

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(harness.session.allowsLiveAppend())
            assertFalse(harness.session.liveAppendDeferred)
            assertTrue(settled)
            waiter.join()
        }

    @Test
    fun cappedBacklogStartBeginsDetachedAndTheNewerEdgeReachesTheRemainder() =
        runSessionTest { harness ->
            val ids = (1..60).map { "m%02d".format(it) }.toTypedArray()
            harness.loadTimeline(*ids)
            harness.speakConversation(*ids)
            assertEquals(TTS_AUTO_READ_MAX_MESSAGES, harness.queuedIds.size)

            // The queue tail is unread #50, not the live tail — an arrival must
            // not splice mid-history where it would strand #51..N forever.
            assertFalse(harness.session.allowsLiveAppend())
            harness.loadRecord("m61")
            assertFalse(harness.session.allowsLiveAppend())

            repeat(50) { harness.session.nextMessage() }
            advanceUntilIdle()

            assertEquals("Text m51.", harness.speakingState.messagePreview)
            assertEquals("m60", harness.queuedIds.last())
        }

    @Test
    fun anUncappedBacklogStartStaysAttachedToTheLiveTail() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2", "m3")
            harness.speakConversation("m1", "m2", "m3")

            assertTrue(harness.session.allowsLiveAppend())
        }

    @Test
    fun ordinaryBoundedAutoReadStopsAtItsCapWithoutPaginating() =
        runSessionTest { harness ->
            val ids = (1..60).map { "m%02d".format(it) }.toTypedArray()
            harness.loadTimeline(*ids)
            harness.speakConversation(*ids)

            assertEquals(TTS_AUTO_READ_MAX_MESSAGES, harness.queuedIds.size)
            harness.completeAllSpeaking()

            assertTrue(harness.state is TtsState.Idle)
            assertEquals(0, harness.pager.loadOlderCalls)
            assertEquals(0, harness.pager.loadNewerCalls)
        }

    @Test
    fun aMissingConversationControllerFailsRetryablyInsteadOfCompleting() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            harness.speakConversation("m2")
            harness.pagerAvailable = false
            val stateBefore = harness.state

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older), harness.edgeState)
            assertEquals(stateBefore, harness.state)
        }

    @Test
    fun anAnchorOlderThanTheLoadedWindowRecoversByPagingOlder() =
        runSessionTest { harness ->
            // The chat was scrolled newer while listening: the window moved
            // past the anchor, which now sits in unloaded older history.
            harness.loadTimeline("m5", "m6")
            harness.addOlderPage("m2", "m3", "m4")
            harness.speakConversation("m3")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(listOf("m2", "m3"), harness.queuedIds)
            assertEquals("Text m2.", harness.speakingState.messagePreview)
        }

    @Test
    fun anAnchorNewerThanTheLoadedWindowRecoversByPagingNewer() =
        runSessionTest { harness ->
            // The chat was scrolled older while listening: only paging NEWER
            // can bring the window back to the anchor.
            harness.loadTimeline("m1", "m2")
            harness.addNewerPage("m3", "m4", "m5")
            harness.speakConversation("m5")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertTrue(harness.pager.loadNewerCalls >= 1)
            assertEquals(0, harness.pager.loadOlderCalls)
            assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), harness.queuedIds)
            assertEquals("Text m4.", harness.speakingState.messagePreview)
        }

    @Test
    fun anUnrecoverableAnchorFailsRetryably() =
        runSessionTest { harness ->
            harness.loadTimeline("t1")
            harness.speakConversation("m2")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older), harness.edgeState)
            assertEquals(listOf("m2"), harness.queuedIds)
        }

    @Test
    fun anArrivalDuringANewerEdgeWalkNeverYieldsAFalseReattachment() =
        runSessionTest { harness ->
            harness.loadTimeline("m1", "m2")
            // Detached start: the queue holds m1 while the timeline tail is m2.
            harness.speakConversation("m1")
            var reattached = false
            val waiter =
                backgroundScope.launch {
                    harness.session.edgeState.first {
                        !harness.session.liveAppendDeferred &&
                            harness.session.allowsLiveAppend(reconciledNativeWindow = true)
                    }
                    reattached = true
                }
            runCurrent()
            harness.pager.onProjectSpeakable = { id ->
                if (id == "m2") {
                    harness.loadRecord("m3")
                    harness.pager.onProjectSpeakable = null
                }
            }

            harness.session.nextMessage()
            advanceUntilIdle()

            // The arrival landed between the walk and the apply: the final
            // window may not hold it, so the session must stay detached.
            assertFalse(harness.session.allowsLiveAppend())
            runCurrent()
            assertFalse(reattached)

            harness.session.nextMessage()
            advanceUntilIdle()
            runCurrent()

            assertEquals(listOf("m1", "m2", "m3"), harness.queuedIds)
            assertTrue(harness.session.allowsLiveAppend())
            assertTrue(reattached)
            waiter.join()
        }

    @Test
    fun aLongRunOfUnspeakableHistorySilentlyStopsAtThePageBound() =
        runSessionTest { harness ->
            harness.loadTimeline("m9")
            harness.speakConversation("m9")
            repeat(7) { page -> harness.addUnspeakableOlderPage("u$page") }
            val stateBefore = harness.state

            harness.session.previousMessage()
            advanceUntilIdle()

            assertNull(harness.edgeState)
            assertEquals(6, harness.pager.loadOlderCalls)
            assertEquals(listOf("m9"), harness.queuedIds)
            assertEquals(stateBefore, harness.state)
        }

    @Test
    fun oneEdgeRequestCapsHowManyRecordsItTriesToProject() =
        runSessionTest { harness ->
            harness.pager.loaded += (1..250).map { harness.unspeakableRecord("u%03d".format(it)) }
            harness.loadTimeline("m999")
            harness.speakConversation("m999")

            harness.session.previousMessage()
            advanceUntilIdle()

            assertEquals(200, harness.pager.projectSpeakableCalls)
            // Exhausting the cap reads exactly like the end of nearby history:
            // no error state, no window change, the first message restarts.
            assertNull(harness.edgeState)
            assertEquals(listOf("m999"), harness.queuedIds)
            assertTrue(harness.state is TtsState.Speaking)
            assertEquals(0, harness.state.chunkIndex)
        }
}
