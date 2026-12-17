package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.audio.tts.SessionHarness
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsSentenceProjectionSegment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsSentenceExposureTest {
    private val viewport = Rect(0f, 100f, 300f, 600f)

    @Test
    fun unavailableClippedAndOffscreenSentencesAlwaysOfferRecovery() {
        assertTrue(ttsSentenceNeedsReveal(null, viewport))
        assertTrue(ttsSentenceNeedsReveal(Rect(0f, 80f, 300f, 120f), viewport))
        assertTrue(ttsSentenceNeedsReveal(Rect(0f, 580f, 300f, 640f), viewport))
        assertTrue(ttsSentenceNeedsReveal(Rect(0f, 700f, 300f, 740f), viewport))
        assertFalse(ttsSentenceNeedsReveal(Rect(0f, 120f, 300f, 160f), viewport))
    }

    @Test
    fun anOversizedSentenceCanRevealItsBeginningWithoutAnImpossibleFullFit() {
        assertTrue(ttsSentenceWasRevealed(Rect(0f, 100f, 300f, 1_000f), viewport))
        assertFalse(ttsSentenceWasRevealed(Rect(0f, 90f, 300f, 1_000f), viewport))
        assertTrue(ttsSentenceNeedsReveal(Rect(0f, 100f, 300f, 1_000f), viewport))
    }

    @Test
    fun aFailedFollowDoesNotHideResumeOrTakeManualScrollOwnership() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakMappedConversation()
            val policy = ConversationTtsFollowPolicy()
            val handle = ConversationTtsFollowHandle(policy)
            policy.observe(harness.controller.state.value, true)
            val target = requireNotNull(policy.claimPendingTarget())
            assertTrue(policy.retryFailedFollowAttempt(target))
            policy.claimPendingTarget()
            assertFalse(policy.retryFailedFollowAttempt(target))
            assertTrue(policy.isFollowEnabled)
            assertTrue(handle.showResumeAction)
            policy.onUserDrag()
            assertFalse(policy.isFollowEnabled)
            assertTrue(handle.showResumeAction)
        }

    @Test
    fun repeatedExplicitRevealIsObservableEvenForTheSamePausedTarget() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakMappedConversation()
            harness.controller.pause()
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, true)
            val before = harness.spokenTexts().size
            assertTrue(policy.requestExplicitReveal())
            val revision = policy.requestRevision
            val first = requireNotNull(policy.claimPendingRequest())
            policy.onFollowSucceeded(first.target)
            assertTrue(policy.requestExplicitReveal())
            assertTrue(policy.requestRevision > revision)
            assertEquals(first.target, policy.claimPendingRequest()?.target)
            assertEquals(before, harness.spokenTexts().size)
        }

    @Test
    fun identicalPlacementReportsDoNotInvalidateExposureAgain() {
        val layouts = ConversationTtsSentenceLayoutRegistry()
        val row = Any()
        val target = ConversationTtsFollowTarget(1L, "m1", 0, 1, "projection", 1uL)
        layouts.mountRow("m1", row)
        val report =
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = row,
                renderedLeafId = "b0/n0",
                boundsInWindow = Rect(0f, 120f, 300f, 160f),
                coverage = emptySet(),
                expectedCoverage = emptySet(),
            )
        layouts.report(report)
        val firstRevision = layouts.revision
        repeat(10) { layouts.report(report.copy()) }
        assertEquals(firstRevision, layouts.revision)
        layouts.report(report.copy(boundsInWindow = report.boundsInWindow.translate(0f, 40f)))
        assertTrue(layouts.revision > firstRevision)
    }

    /** Verifies per-message LRU eviction keeps two recent targets and ignores stale-session reports. */
    @Test
    fun advancingSentenceBoundsRegistryCacheWithoutDroppingConcurrentTargets() {
        val layouts = ConversationTtsSentenceLayoutRegistry()
        val row = Any()
        layouts.mountRow("m1", row)
        val first = ConversationTtsFollowTarget(1L, "m1", 0, 10, "projection", 1uL)
        val second = ConversationTtsFollowTarget(1L, "m1", 1, 10, "projection", 1uL)
        val third = ConversationTtsFollowTarget(1L, "m1", 2, 10, "projection", 1uL)
        val seg0 = TtsSentenceProjectionSegment("b0", 0, 5)
        val seg1 = TtsSentenceProjectionSegment("b0", 6, 11)
        val seg2 = TtsSentenceProjectionSegment("b0", 12, 17)
        val bounds0 = Rect(0f, 120f, 300f, 150f)
        val bounds1 = Rect(0f, 160f, 300f, 190f)
        val bounds2 = Rect(0f, 200f, 300f, 230f)

        layouts.report(ConversationTtsSentenceLayoutReport(first, row, "b0", bounds0, setOf(seg0), setOf(seg0)))
        layouts.report(ConversationTtsSentenceLayoutReport(second, row, "b0", bounds1, setOf(seg1), setOf(seg1)))
        assertEquals(bounds0, layouts.completeSentenceBounds(first))
        assertEquals(bounds1, layouts.completeSentenceBounds(second))

        // Third sentence evicts the oldest (first) while keeping the two most recent targets intact.
        layouts.report(ConversationTtsSentenceLayoutReport(third, row, "b0", bounds2, setOf(seg2), setOf(seg2)))
        assertEquals(null, layouts.completeSentenceBounds(first))
        assertEquals(bounds1, layouts.completeSentenceBounds(second))
        assertEquals(bounds2, layouts.completeSentenceBounds(third))

        // A stale report with distinct bounds from an earlier session is ignored and does not bump revision.
        val newerSession = ConversationTtsFollowTarget(2L, "m1", 0, 10, "projection", 1uL)
        layouts.report(ConversationTtsSentenceLayoutReport(newerSession, row, "b0", bounds0, setOf(seg0), setOf(seg0)))
        val revisionAfterNewer = layouts.revision
        val staleBounds = Rect(0f, 320f, 300f, 350f)
        layouts.report(ConversationTtsSentenceLayoutReport(first, row, "b0", staleBounds, setOf(seg0), setOf(seg0)))
        assertEquals(revisionAfterNewer, layouts.revision)
        assertEquals(null, layouts.completeSentenceBounds(first))
        assertEquals(bounds0, layouts.completeSentenceBounds(newerSession))
    }

    /** Verifies interrupted requests reset per-target claims so restored reveals do not burn retries. */
    @Test
    fun pausedExplicitRevealSurvivesViewportRecheckAndInterruptedCancellation() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakMappedConversation()
            harness.controller.pause()
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, true)
            assertTrue(policy.requestExplicitReveal())
            val claimed = requireNotNull(policy.claimPendingRequest())
            assertTrue(claimed.anchorAtTop)
            assertTrue(policy.claimPreposition(claimed.target))
            assertTrue(policy.claimCorrectiveScroll(claimed.target))

            // Interrupted cancellation restores the pending reveal and clears preposition/corrective claims.
            policy.restoreInterruptedRequest(claimed.target)
            val restored = requireNotNull(policy.claimPendingRequest())
            assertEquals(claimed.target, restored.target)
            assertTrue(restored.anchorAtTop)
            assertTrue(policy.claimPreposition(restored.target))
            assertTrue(policy.claimCorrectiveScroll(restored.target))

            // Viewport recheck also preserves paused explicit reveals.
            assertTrue(policy.recheckViewport())
            val rechecked = requireNotNull(policy.claimPendingRequest())
            assertEquals(claimed.target, rechecked.target)
            assertTrue(rechecked.anchorAtTop)
        }

    /** Verifies a paused attachment reader can still re-reveal after a viewport change clips the sentence. */
    @Test
    fun pausedReaderRechecksViewportWhenClippedAfterPriorReveal() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakMappedConversation()
            harness.controller.pause()
            val policy = ConversationTtsFollowPolicy()
            policy.observe(harness.controller.state.value, true)
            assertTrue(policy.requestExplicitReveal())
            val initial = requireNotNull(policy.claimPendingRequest())
            policy.onFollowSucceeded(initial.target)

            assertFalse(policy.recheckViewport())
            assertTrue(policy.recheckViewport(allowPaused = true))
            val recheck = requireNotNull(policy.claimPendingRequest())
            assertEquals(initial.target, recheck.target)
            assertFalse(recheck.anchorAtTop)
            assertTrue(policy.isCurrentTarget(recheck.target))
        }

    /** The controller only publishes renderer passages for entries with actual text coordinates. */
    private fun SessionHarness.speakMappedConversation() {
        val entry = entry("m1")
        speakEntries(
            listOf(
                entry.copy(
                    projectionId = "projection",
                    visibleLeaves = mapOf("b0/n0" to entry.text),
                    spokenTextSpans =
                        listOf(
                            TtsSpokenTextSpan(
                                TtsTextRange(0, entry.text.length),
                                TtsVisibleTextSpan("b0/n0", 0, entry.text.length),
                            ),
                        ),
                ),
            ),
        )
    }
}
