package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationInitialEntryStateTest {
    /** The retained surface exposes the same recovery state to a fresh composition. */
    @Test
    fun stalledHistorySurvivesReentryAndRetryLetsTheAnchorSettle() {
        val surface = ConversationSurfaceState()
        val entry = ConversationInitialEntryState(awaitingAuthoritativeTimeline = false, surfaceState = surface)
        val position = ConversationSeededTailState(initialTimelineAnchored = false, initialCommitted = true)
        assertFalse(entry.prepareBackfill(false, false, false))
        entry.startLoad()
        assertTrue(entry.prepareBackfill(false, false, false))

        entry.finishBackfill(ConversationInitialTimelineBackfillResult.NoProgress, position)
        assertFalse(position.initialTimelineAnchored.value)
        val reopened = ConversationInitialEntryState(awaitingAuthoritativeTimeline = false, surfaceState = surface)
        assertTrue(reopened.backfillStalled)

        reopened.retryBackfill()
        assertEquals(1L, reopened.backfillRetryGeneration)
        assertFalse(reopened.backfillStalled)
        assertFalse(entry.backfillStalled)
        reopened.finishBackfill(ConversationInitialTimelineBackfillResult.Exhausted, position)
        assertTrue(position.initialTimelineAnchored.value)
    }

    /** Saved restoration keeps its retry until the invite takes over the transcript. */
    @Test
    fun savedViewportKeepsItsOwnBackfillAndInviteClearsItsStall() {
        val entry =
            ConversationInitialEntryState(
                awaitingAuthoritativeTimeline = false,
                surfaceState = ConversationSurfaceState(),
            )
        entry.startLoad()
        entry.reportSavedBackfillStall(true)

        assertFalse(
            entry.prepareBackfill(hasInitialPosition = true, inviteBlocksHistory = false, hasRenderableRows = false),
        )
        assertTrue(entry.backfillStalled)
        assertFalse(
            entry.prepareBackfill(hasInitialPosition = true, inviteBlocksHistory = true, hasRenderableRows = false),
        )
        assertFalse(entry.backfillStalled)
    }

    /** Finding a visible row clears the retry and leaves positioning to the viewport owner. */
    @Test
    fun renderableBackfillLeavesThePositionForViewportAlignment() {
        val entry =
            ConversationInitialEntryState(
                awaitingAuthoritativeTimeline = false,
                surfaceState = ConversationSurfaceState(),
            )
        val position = ConversationSeededTailState(initialTimelineAnchored = false, initialCommitted = true)
        entry.finishBackfill(ConversationInitialTimelineBackfillResult.NoProgress, position)
        entry.finishBackfill(ConversationInitialTimelineBackfillResult.Renderable, position)

        assertFalse(entry.backfillStalled)
        assertFalse(position.initialTimelineAnchored.value)
    }

    /** The first visible tail uses the authoritative row for subsequent follow. */
    @Test
    fun reconciledSeedBaselinesTailFollowBeforeReleasingTheAnchor() {
        val entry =
            ConversationInitialEntryState(
                awaitingAuthoritativeTimeline = true,
                surfaceState = ConversationSurfaceState(),
            )
        val position = ConversationSeededTailState(initialTimelineAnchored = false, initialCommitted = false)
        position.recoveryVisible.value = true
        var baselineCommits = 0

        repeat(2) {
            entry.commitSeededTail(position) {
                assertFalse(position.initialTimelineAnchored.value)
                baselineCommits += 1
            }
        }

        assertEquals(1, baselineCommits)
        assertFalse(entry.awaitsAuthoritativeTail)
        assertTrue(position.initialTimelineAnchored.value)
        assertTrue(position.committed.value)
        assertFalse(position.recoveryVisible.value)
    }
}
