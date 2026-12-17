package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.common.verticalEdgeFadeOpaqueRange
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsSentenceProjectionSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTtsFollowPolicyTest {
    private val saveableScope = SaverScope { true }

    @Test
    fun directSeekSuppressesExactlyTheSeekTargetThenFollowsNextSentence() {
        val policy = ConversationTtsFollowPolicy()
        val seeked = speaking(sessionId = 1, sentenceIndex = 1)
        policy.observe(seeked, ownsSession = true)
        policy.suppressNextFollowFor(seeked.followTarget())
        assertNull(policy.claimPendingTarget())
        policy.observe(seeked, ownsSession = true)
        assertNull(policy.claimPendingTarget())
        val next = speaking(sessionId = 1, sentenceIndex = 2)
        policy.observe(next, ownsSession = true)
        assertEquals(next.followTarget(), policy.claimPendingTarget())
    }

    @Test
    fun directSeekToCurrentSentenceStillSuppressesItsPendingCycle() {
        val policy = ConversationTtsFollowPolicy()
        val current = speaking(sessionId = 1, sentenceIndex = 0)
        policy.observe(current, ownsSession = true)
        assertEquals(current.followTarget(), policy.claimPendingTarget())
        policy.suppressNextFollowFor(current.followTarget())
        policy.observe(current, ownsSession = true)
        assertNull(policy.claimPendingTarget())
    }

    @Test
    fun directSeekPreservesUserDisabledFollowState() {
        val policy = ConversationTtsFollowPolicy()
        val current = speaking(sessionId = 1, sentenceIndex = 0)
        policy.observe(current, ownsSession = true)
        policy.claimPendingTarget()
        policy.onUserDrag()
        policy.suppressNextFollowFor(current.followTarget())
        assertFalse(policy.isFollowEnabled)
        assertTrue(policy.showResumeAction)
        assertNull(policy.claimPendingTarget())
    }

    @Test
    fun staleSeekSuppressionPreservesADifferentPendingTarget() {
        val policy = ConversationTtsFollowPolicy()
        val pending = speaking(sessionId = 1, sentenceIndex = 2)
        policy.observe(pending, ownsSession = true)
        val stale = speaking(sessionId = 1, sentenceIndex = 1).followTarget()
        policy.suppressNextFollowFor(stale)
        assertEquals(pending.followTarget(), policy.claimPendingTarget())
    }

    @Test
    fun eachSentenceIsClaimedOnceAndWordProgressDoesNotCreateAnotherScroll() {
        val policy = ConversationTtsFollowPolicy()
        val first = speaking(sessionId = 1, sentenceIndex = 0)
        policy.observe(first, ownsSession = true)
        assertEquals(first.followTarget(), policy.claimPendingTarget())
        assertNull(policy.claimPendingTarget())
        policy.observe(
            first.copy(
                passage =
                    first.passage?.copy(visibleWord = listOf(TtsVisibleTextSpan("plain", 0, 5))),
            ),
            ownsSession = true,
        )
        assertNull(policy.claimPendingTarget())
        val second = speaking(sessionId = 1, sentenceIndex = 1)
        policy.observe(second, ownsSession = true)
        assertEquals(second.followTarget(), policy.claimPendingTarget())
    }

    @Test
    fun failedFollowAttemptGetsOneBoundedRetry() {
        val policy = ConversationTtsFollowPolicy()
        val speaking = speaking(sessionId = 1, sentenceIndex = 0)
        val target = speaking.followTarget()
        policy.observe(speaking, ownsSession = true)
        assertEquals(target, policy.claimPendingTarget())
        assertTrue(policy.claimCorrectiveScroll(target))
        assertFalse(policy.claimCorrectiveScroll(target))
        assertTrue(policy.retryFailedFollowAttempt(target))
        assertEquals(target, policy.claimPendingTarget())
        assertTrue(policy.claimCorrectiveScroll(target))
        assertFalse(policy.claimCorrectiveScroll(target))
        assertFalse(policy.retryFailedFollowAttempt(target))
        assertFalse(policy.claimCorrectiveScroll(target))
        policy.observe(speaking, ownsSession = true)
        assertNull(policy.claimPendingTarget())
    }

    @Test
    fun wordProgressDoesNotChangeTheConversationFollowSignal() {
        val sentenceFallback = speaking(sessionId = 1, sentenceIndex = 0)
        val exactWord =
            sentenceFallback.copy(
                passage =
                    sentenceFallback.passage?.copy(visibleWord = listOf(TtsVisibleTextSpan("plain", 0, 5))),
            )
        assertEquals(sentenceFallback.conversationFollowSignal(), exactWord.conversationFollowSignal())
    }

    @Test
    fun reverseSentenceNavigationKeepsOneReverseDecisionAcrossWordCallbacks() {
        val policy = ConversationTtsFollowPolicy()
        val later = speaking(sessionId = 1, sentenceIndex = 2)
        policy.observe(later, ownsSession = true)
        policy.claimPendingRequest()
        val earlier = speaking(sessionId = 1, sentenceIndex = 1)
        policy.observe(earlier, ownsSession = true)
        assertEquals(
            ConversationTtsFollowRequest(
                earlier.followTarget(),
                TtsFollowDirection.Reverse,
                anchorAtTop = false,
            ),
            policy.claimPendingRequest(),
        )
        policy.observe(
            earlier.copy(
                passage =
                    earlier.passage?.copy(visibleWord = listOf(TtsVisibleTextSpan("plain", 0, 5))),
            ),
            ownsSession = true,
        )
        assertNull(policy.claimPendingRequest())
    }

    @Test
    fun reverseMessageNavigationUsesQueueOrderWhenTimestampsTie() {
        val policy = ConversationTtsFollowPolicy()
        policy.observe(
            speaking(sessionId = 1, sentenceIndex = 0, messageIdHex = "later", messageIndex = 2),
            ownsSession = true,
        )
        policy.claimPendingRequest()
        val earlier =
            speaking(sessionId = 1, sentenceIndex = 0, messageIdHex = "earlier", messageIndex = 1)
        policy.observe(earlier, ownsSession = true)
        assertEquals(
            ConversationTtsFollowRequest(
                earlier.followTarget(),
                TtsFollowDirection.Reverse,
                anchorAtTop = false,
            ),
            policy.claimPendingRequest(),
        )
    }

    /** A restored reverse target stays still; playback advancing before observation does not leak Reverse. */
    @Test
    fun restoredReverseTargetKeepsVisibleSentenceStillAndDoesNotLeakWhenPlaybackAdvances() {
        val later = speaking(sessionId = 1, sentenceIndex = 2)
        val earlier = speaking(sessionId = 1, sentenceIndex = 1)
        val rows = listOf(earlier to TtsFollowDirection.Reverse, later to TtsFollowDirection.Forward)
        rows.forEach { (observed, direction) ->
            val policy = ConversationTtsFollowPolicy()
            policy.observe(later, ownsSession = true)
            policy.claimPendingRequest()
            policy.observe(earlier, ownsSession = true)
            assertEquals(TtsFollowDirection.Reverse, policy.claimPendingRequest()?.direction)
            val saved = with(ConversationTtsFollowPolicy.Saver) { saveableScope.save(policy) }!!
            val restored = ConversationTtsFollowPolicy.Saver.restore(saved)!!
            restored.observe(observed, ownsSession = true)
            val restoredRequest = restored.claimPendingRequest()!!
            assertEquals("restored then observed chunk ${observed.chunkIndex}", direction, restoredRequest.direction)
            assertEquals(
                TtsFollowViewportDecision.Stay,
                decide(
                    itemOffset = 0,
                    sentenceTop = 100,
                    sentenceBottom = 900,
                    direction = restoredRequest.direction,
                    anchorAtTop = restoredRequest.anchorAtTop,
                ),
            )
        }
    }

    @Test
    fun restoredQueuePositionStillDetectsReverseMessageNavigation() {
        val policy = ConversationTtsFollowPolicy()
        val later =
            speaking(sessionId = 1, sentenceIndex = 0, messageIdHex = "later", messageIndex = 2)
        policy.observe(later, ownsSession = true)
        policy.claimPendingRequest()
        val saved = with(ConversationTtsFollowPolicy.Saver) { saveableScope.save(policy) }!!
        val restored = ConversationTtsFollowPolicy.Saver.restore(saved)!!
        val earlier =
            speaking(sessionId = 1, sentenceIndex = 0, messageIdHex = "earlier", messageIndex = 1)
        restored.observe(earlier, ownsSession = true)
        assertEquals(TtsFollowDirection.Reverse, restored.claimPendingRequest()?.direction)
    }

    @Test
    fun restoredFollowWithoutActiveTargetRoundTripsFailClosedToForward() {
        val legacyStateWithoutTarget = listOf(1L, true, true)
        val policy = ConversationTtsFollowPolicy.Saver.restore(legacyStateWithoutTarget)!!
        val saved = with(ConversationTtsFollowPolicy.Saver) { saveableScope.save(policy) }!!
        val restored = ConversationTtsFollowPolicy.Saver.restore(saved)!!
        assertTrue(restored.isFollowEnabled)
        assertFalse(restored.requestExplicitReveal())
        val current = speaking(sessionId = 1, sentenceIndex = 1)
        restored.observe(current, ownsSession = true)
        assertEquals(TtsFollowDirection.Forward, restored.claimPendingRequest()?.direction)
    }

    @Test
    fun staleTargetCannotConsumeNewTargetsScrollBudgets() {
        val policy = ConversationTtsFollowPolicy()
        val first = speaking(sessionId = 1, sentenceIndex = 0).followTarget()
        val secondState = speaking(sessionId = 1, sentenceIndex = 1)
        val second = secondState.followTarget()
        policy.observe(speaking(sessionId = 1, sentenceIndex = 0), ownsSession = true)
        policy.claimPendingRequest()
        policy.observe(secondState, ownsSession = true)
        assertFalse(policy.claimPreposition(first))
        assertFalse(policy.claimCorrectiveScroll(first))
        assertTrue(policy.claimPreposition(second))
        assertTrue(policy.claimCorrectiveScroll(second))
        assertFalse(policy.claimPreposition(second))
        assertFalse(policy.claimCorrectiveScroll(second))
    }

    @Test
    fun sentenceLayoutRequiresCompleteCoverageFromCurrentRowInstance() {
        val registry = ConversationTtsSentenceLayoutRegistry()
        val target = speaking(sessionId = 1, sentenceIndex = 0).followTarget()
        val oldRow = Any()
        val currentRow = Any()
        val firstCoverage = TtsSentenceProjectionSegment("a", 0, 5)
        val secondCoverage = TtsSentenceProjectionSegment("b", 5, 10)
        val expected = setOf(firstCoverage, secondCoverage)
        registry.mountRow(target.messageIdHex, oldRow)
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = oldRow,
                renderedLeafId = "a",
                boundsInWindow = Rect(0f, 100f, 100f, 140f),
                coverage = setOf(firstCoverage),
                expectedCoverage = expected,
            ),
        )
        assertNull(registry.completeSentenceBounds(target))
        registry.mountRow(target.messageIdHex, currentRow)
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = oldRow,
                renderedLeafId = "b",
                boundsInWindow = Rect(0f, 140f, 100f, 180f),
                coverage = setOf(secondCoverage),
                expectedCoverage = expected,
            ),
        )
        assertNull(registry.completeSentenceBounds(target))
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = currentRow,
                renderedLeafId = "a",
                boundsInWindow = Rect(0f, 200f, 100f, 240f),
                coverage = setOf(firstCoverage),
                expectedCoverage = expected,
            ),
        )
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = currentRow,
                renderedLeafId = "b",
                boundsInWindow = Rect(0f, 240f, 100f, 280f),
                coverage = setOf(secondCoverage),
                expectedCoverage = expected,
            ),
        )
        assertEquals(Rect(0f, 200f, 100f, 280f), registry.completeSentenceBounds(target))
    }

    @Test
    fun overlayViewportChangesRetainWindowGeometryUntilTheRowMoves() {
        val registry = ConversationTtsSentenceLayoutRegistry()
        val target = speaking(sessionId = 1, sentenceIndex = 0).followTarget()
        val row = Any()
        val coverage = setOf(TtsSentenceProjectionSegment("plain", 0, 10))
        registry.mountRow(target.messageIdHex, row)
        registry.updateViewportBounds(Rect(0f, 0f, 100f, 1_000f))
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = row,
                renderedLeafId = "plain",
                boundsInWindow = Rect(0f, 300f, 100f, 400f),
                coverage = coverage,
                expectedCoverage = coverage,
            ),
        )
        assertEquals(Rect(0f, 300f, 100f, 400f), registry.completeSentenceBounds(target))
        registry.updateViewportBounds(Rect(0f, 100f, 100f, 1_000f))
        assertEquals(Rect(0f, 300f, 100f, 400f), registry.completeSentenceBounds(target))
        registry.report(
            ConversationTtsSentenceLayoutReport(
                target = target,
                rowInstance = row,
                renderedLeafId = "plain",
                boundsInWindow = Rect(0f, 400f, 100f, 500f),
                coverage = coverage,
                expectedCoverage = coverage,
            ),
        )
        assertEquals(Rect(0f, 400f, 100f, 500f), registry.completeSentenceBounds(target))
    }

    /** A paint top of 100 px under a 28 px fade is not yet revealed to speech; the opaque edge is 128 px. */
    @Test
    fun aSentenceAtThePaintTopIsNotRevealedUnderASettledFade() {
        val opaque = checkNotNull(verticalEdgeFadeOpaqueRange(heightPx = 900f, topFadePx = 28f, bottomFadePx = 60f))
        val speech = Rect(0f, 100f + opaque.start, 100f, 100f + opaque.endInclusive)
        val registry = ConversationTtsSentenceLayoutRegistry()
        val target = speaking(sessionId = 1, sentenceIndex = 0).followTarget()
        val row = Any()
        val coverage = setOf(TtsSentenceProjectionSegment("plain", 0, 10))
        registry.mountRow(target.messageIdHex, row)
        registry.updateViewportBounds(speech)
        listOf(100f to true, 128f to false).forEach { (top, needsReveal) ->
            registry.report(
                ConversationTtsSentenceLayoutReport(
                    target = target,
                    rowInstance = row,
                    renderedLeafId = "plain",
                    boundsInWindow = Rect(0f, top, 100f, top + 40f),
                    coverage = coverage,
                    expectedCoverage = coverage,
                ),
            )
            assertEquals(128f, speech.top)
            assertEquals("a sentence at $top px", needsReveal, registry.needsReveal(target))
            assertEquals(!needsReveal, ttsSentenceWasRevealed(registry.completeSentenceBounds(target), speech))
        }
    }

    @Test
    fun followRelevantTransitionsChangeTheConversationFollowSignal() {
        val firstSentence = speaking(sessionId = 1, sentenceIndex = 0)
        assertNotEquals(firstSentence.conversationFollowSignal(), paused(firstSentence).conversationFollowSignal())
        assertNotEquals(
            firstSentence.conversationFollowSignal(),
            speaking(sessionId = 1, sentenceIndex = 1).conversationFollowSignal(),
        )
        assertNotEquals(
            firstSentence.conversationFollowSignal(),
            TtsState.Idle(sessionId = 1).conversationFollowSignal(),
        )
    }

    /** Verifies recheckViewport gates paused targets behind allowPaused while keeping visible sentences unanchored. */
    @Test
    fun recheckViewportRespectsAllowPausedAndPreservesAnchorAtTop() {
        val policy = ConversationTtsFollowPolicy()
        val live = speaking(sessionId = 1, sentenceIndex = 1)
        val pausedState = paused(live)
        policy.observe(live, ownsSession = true)
        policy.claimPendingRequest()

        // Speaking recheck schedules a non-top-anchored reveal.
        assertTrue(policy.recheckViewport(allowPaused = false))
        assertEquals(false, policy.claimPendingRequest()?.anchorAtTop)

        // Paused target is ignored when allowPaused is false, and rechecked without top-anchor when true.
        policy.observe(pausedState, ownsSession = true)
        assertFalse(policy.recheckViewport(allowPaused = false))
        assertNull(policy.claimPendingRequest())

        assertTrue(policy.recheckViewport(allowPaused = true))
        val pausedRecheck = requireNotNull(policy.claimPendingRequest())
        assertEquals(pausedState.followTarget(), pausedRecheck.target)
        assertFalse(pausedRecheck.anchorAtTop)
        assertTrue(policy.isCurrentTarget(pausedRecheck.target))
        policy.onFollowSucceeded(pausedRecheck.target)

        // An active explicit reveal keeps pendingAnchorAtTop = true across a viewport recheck.
        assertTrue(policy.requestExplicitReveal())
        assertTrue(policy.recheckViewport(allowPaused = false))
        assertTrue(requireNotNull(policy.claimPendingRequest()).anchorAtTop)
    }

    /**
     * Verifies a paused viewport recheck stays non-top-anchored across subsequent observe() calls
     * and interrupted-request restoration instead of flipping into an explicit top-anchored reveal.
     */
    @Test
    fun pausedRecheckViewportKeepsAnchorAtTopFalseAcrossObserveAndInterruptedRestore() {
        val policy = ConversationTtsFollowPolicy()
        val live = speaking(sessionId = 1, sentenceIndex = 1)
        val pausedState = paused(live)
        policy.observe(live, ownsSession = true)
        policy.claimPendingRequest()
        policy.observe(pausedState, ownsSession = true)

        assertTrue(policy.recheckViewport(allowPaused = true))
        // Follow effect re-observes paused state right before claiming the pending request.
        policy.observe(pausedState, ownsSession = true)
        val claimed = requireNotNull(policy.claimPendingRequest())
        assertEquals(pausedState.followTarget(), claimed.target)
        assertFalse("observe() must not flip paused recheck to anchorAtTop", claimed.anchorAtTop)

        // Mid-flight cancellation restores the paused recheck while keeping anchorAtTop = false.
        policy.restoreInterruptedRequest(claimed.target)
        val restored = requireNotNull(policy.claimPendingRequest())
        assertEquals(claimed.target, restored.target)
        assertFalse("restoreInterruptedRequest() must keep paused recheck unanchored", restored.anchorAtTop)

        policy.onFollowSucceeded(restored.target)
        assertFalse(policy.isCurrentTarget(restored.target))
    }

    /** Verifies direct user drag takes precedence over paused viewport rechecks and interrupted-request restore. */
    @Test
    fun userDragTakesPrecedenceOverRecheckViewportAndInterruptedRestore() {
        val policy = ConversationTtsFollowPolicy()
        val live = speaking(sessionId = 1, sentenceIndex = 0)
        policy.observe(live, ownsSession = true)
        val claimed = requireNotNull(policy.claimPendingRequest())

        policy.onUserDrag()
        assertFalse(policy.isFollowEnabled)
        assertTrue(policy.showResumeAction)
        assertFalse(policy.recheckViewport(allowPaused = false))
        assertFalse(policy.recheckViewport(allowPaused = true))
        policy.restoreInterruptedRequest(claimed.target)
        assertNull(policy.claimPendingRequest())
    }

    /** Verifies Preparing state gates pending claims, target eligibility, and viewport rechecks until ready. */
    @Test
    fun awaitingPreparedPassageGatesRecheckAndPendingClaims() {
        val policy = ConversationTtsFollowPolicy()
        val live = speaking(sessionId = 1, sentenceIndex = 0)
        policy.observe(live, ownsSession = true)
        val target = requireNotNull(policy.claimPendingTarget())

        policy.observe(TtsState.Preparing(live), ownsSession = true)
        assertFalse(policy.isCurrentTarget(target))
        assertFalse(policy.recheckViewport(allowPaused = false))
        assertFalse(policy.recheckViewport(allowPaused = true))
        assertNull(policy.claimPendingRequest())

        val next = speaking(sessionId = 1, sentenceIndex = 1)
        policy.observe(next, ownsSession = true)
        assertEquals(next.followTarget(), policy.claimPendingTarget())
    }

    /** Verifies provisionalFollowOffset places offscreen tall messages near their sentence in both layout orders. */
    @Test
    fun provisionalFollowOffsetEstimatesTallRowsInReversedAndForwardLayouts() {
        val first = ConversationTtsFollowTarget(1L, "m1", 0, 10, "p1", 1uL)
        val middle = first.copy(sentenceIndex = 5)
        val last = first.copy(sentenceIndex = 9)

        // Missing or compact measured heights always stay at offset 0.
        assertEquals(0, provisionalFollowOffset(viewportSize = 800, measuredItemHeightPx = null, target = first))
        assertEquals(0, provisionalFollowOffset(viewportSize = 800, measuredItemHeightPx = 600, target = middle))

        // Reversed layout: offset 0 is the row bottom, height - viewport + beforeContentPadding is the row top.
        assertEquals(2_200, provisionalFollowOffset(800, 3_000, first, reverseLayout = true))
        assertEquals(700, provisionalFollowOffset(800, 3_000, middle, reverseLayout = true))
        assertEquals(0, provisionalFollowOffset(800, 3_000, last, reverseLayout = true))
        assertEquals(
            411,
            provisionalFollowOffset(800, 1_200, first, reverseLayout = true, beforeContentPadding = 11),
        )

        // Forward layout: offset 0 is the row top, clamped to height - viewport.
        assertEquals(0, provisionalFollowOffset(800, 3_000, first, reverseLayout = false))
        assertEquals(1_500, provisionalFollowOffset(800, 3_000, middle, reverseLayout = false))
        assertEquals(2_200, provisionalFollowOffset(800, 3_000, last, reverseLayout = false))
    }

    /** Verifies explicit user navigation scroll reasons suspend follow while passive/follow scrolls do not. */
    @Test
    fun explicitNavigationScrollReasonsSuspendReadAloudFollow() {
        listOf(
            ConversationScrollReason.Reply,
            ConversationScrollReason.Mention,
            ConversationScrollReason.Search,
            ConversationScrollReason.JumpToNewest,
            ConversationScrollReason.UnreadStart,
            ConversationScrollReason.UnreadTail,
        ).forEach { reason ->
            assertTrue("$reason should suspend follow", reason.suspendsReadAloudFollow)
        }
        listOf(
            ConversationScrollReason.ReadAloudFollow,
            ConversationScrollReason.NewMessage,
            ConversationScrollReason.ImeTransition,
            ConversationScrollReason.ViewportChange,
            ConversationScrollReason.FocusMessage,
        ).forEach { reason ->
            assertFalse("$reason must not suspend follow", reason.suspendsReadAloudFollow)
        }
    }

    private fun decide(
        itemOffset: Int,
        sentenceTop: Int,
        sentenceBottom: Int,
        direction: TtsFollowDirection = TtsFollowDirection.Forward,
        anchorAtTop: Boolean = false,
    ): TtsFollowViewportDecision =
        TtsFollowViewport.decide(
            viewportStart = 0,
            viewportEnd = 1_000,
            itemOffset = itemOffset,
            sentenceTop = sentenceTop,
            sentenceBottom = sentenceBottom,
            direction = direction,
            anchorAtTop = anchorAtTop,
        )

    private fun speaking(
        sessionId: Long,
        sentenceIndex: Int,
        messageIdHex: String = "m1",
        messageIndex: Int = 0,
        messageCount: Int = 3,
    ): TtsState.Speaking =
        TtsState.Speaking(
            sessionId = sessionId,
            chunkIndex = sentenceIndex,
            chunkCount = 3,
            messageIndex = messageIndex,
            messageCount = messageCount,
            sentenceIndexWithinMessage = sentenceIndex,
            sentenceCountWithinMessage = 3,
            messagePreview = "preview",
            passage =
                TtsPassage(
                    messageIdHex = messageIdHex,
                    sentenceIndex = sentenceIndex,
                    projectionId = "projection-1",
                    timelineAt = 42uL,
                ),
        )

    private fun paused(speaking: TtsState.Speaking): TtsState.Paused =
        TtsState.Paused(
            sessionId = speaking.sessionId,
            chunkIndex = speaking.chunkIndex,
            chunkCount = speaking.chunkCount,
            messageIndex = speaking.messageIndex,
            messageCount = speaking.messageCount,
            sentenceIndexWithinMessage = speaking.sentenceIndexWithinMessage,
            sentenceCountWithinMessage = speaking.sentenceCountWithinMessage,
            messagePreview = speaking.messagePreview,
            passage = speaking.passage,
        )

    private fun TtsState.followTarget(): ConversationTtsFollowTarget =
        checkNotNull(passage).let { passage ->
            ConversationTtsFollowTarget(
                sessionId = sessionId,
                messageIdHex = passage.messageIdHex,
                sentenceIndex = passage.sentenceIndex,
                sentenceCount = sentenceCountWithinMessage,
                projectionId = passage.projectionId,
                timelineAt = passage.timelineAt,
            )
        }
}
