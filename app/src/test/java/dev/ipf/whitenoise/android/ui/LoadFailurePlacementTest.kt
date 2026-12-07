package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.chatsControllerSource
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.ConversationSearchPageDirection
import dev.ipf.whitenoise.android.state.conversationLoadFailureEdge
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.common.loadFailurePlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LoadFailurePlacementTest {
    @Test
    fun placementFollowsFailureAndRetainedContent() {
        listOf(
            Triple(false, false, LoadFailurePlacement.None),
            Triple(false, true, LoadFailurePlacement.None),
            Triple(true, false, LoadFailurePlacement.FullScreen),
            Triple(true, true, LoadFailurePlacement.Inline),
        ).forEach { (failure, content, expected) ->
            assertEquals("failure=$failure content=$content", expected, loadFailurePlacement(failure, content))
        }
    }

    /** Places page failures at the edge owned by the failed pagination direction. */
    @Test
    fun pagingFailureStaysAtTheAffectedTimelineEdge() {
        assertEquals(
            ConversationLoadFailureEdge.TOP,
            conversationLoadFailureEdge(true, ConversationSearchPageDirection.OLDER),
        )
        assertEquals(
            ConversationLoadFailureEdge.BOTTOM,
            conversationLoadFailureEdge(true, ConversationSearchPageDirection.NEWER),
        )
        assertEquals(
            ConversationLoadFailureEdge.TOP,
            conversationLoadFailureEdge(false, ConversationSearchPageDirection.NEWER),
        )
    }

    /** Rekeys both failed subscriptions while preserving already loaded chat content. */
    @Test
    fun terminalRetryRekeysBothSubscriptionLifecyclesAndPreservesChats() {
        val sourceCandidates =
            listOf(
                File("src/main/java/dev/ipf/whitenoise/android"),
                File("app/src/main/java/dev/ipf/whitenoise/android"),
            )
        val sourceRoot = sourceCandidates.first(File::isDirectory)
        val controllers = chatsControllerSource() + "\n" + conversationControllerSource()
        val shell = File(sourceRoot, "ui/navigation/MainShell.kt").motionOwnerSource()

        assertTrue(controllers.countOccurrences("terminalLoadFailure = true") >= 2)
        assertTrue(controllers.countOccurrences("retryGeneration += 1L") >= 2)
        assertTrue("chatsController.retryGeneration" in shell)
        assertTrue("ownedController.retryGeneration" in shell)
        assertTrue("preserveLoadedContent = chatsController.retryGeneration > 0L" in shell)
    }

    /** Startup failure releases anchoring while preserving the shared paint, accessibility, and telemetry barriers. */
    @Test
    fun optimisticRowStartupFailureCompletesTheAccessibilityRevealBarrier() {
        val sourceCandidates =
            listOf(
                File("src/main/java/dev/ipf/whitenoise/android"),
                File("app/src/main/java/dev/ipf/whitenoise/android"),
            )
        val sourceRoot = sourceCandidates.first(File::isDirectory)
        val controllers = conversationControllerSource()
        val screen = File(sourceRoot, "ui/conversation/ConversationScreen.kt").motionOwnerSource()
        val failureResolutionStart = "private fun ConversationController.discardInitialTimelineSeedForFailure"
        val failureResolutionEnd = "private fun ConversationController.publishAuthoritativeEmptyInitialTimeline"
        val seededReconciliationStart = "val seededTailAlignmentReady ="
        val seededReconciliationEnd = "// The reversed transcript keeps its newest row"
        val transcriptVisibilityStart = "val transcriptVisibilityCommitted by"
        val transcriptVisibilityEnd = "// First-frame completion waits"
        assertUniqueOrderedWindow(controllers, failureResolutionStart, failureResolutionEnd)
        assertUniqueOrderedWindow(screen, seededReconciliationStart, seededReconciliationEnd)
        assertUniqueOrderedWindow(screen, transcriptVisibilityStart, transcriptVisibilityEnd)
        val failureResolution =
            controllers
                .substringAfter(failureResolutionStart)
                .substringBefore(failureResolutionEnd)
        val seededReconciliation =
            screen
                .substringAfter(seededReconciliationStart)
                .substringBefore(seededReconciliationEnd)
        val transcriptVisibilityOwner =
            screen
                .substringAfter(transcriptVisibilityStart)
                .substringBefore(transcriptVisibilityEnd)

        assertTrue("publishTimelineFromIndexes()" in failureResolution)
        assertTrue("hasPublishedAuthoritativeTimeline = true" in failureResolution)
        assertTrue("hasPreparedInitialPresentation = true" in failureResolution)
        assertTrue("initialTimelineAnchored = true" in seededReconciliation)
        assertTrue("initialTimelineAnchored = initialTimelineAnchored" in transcriptVisibilityOwner)
        assertTrue("seededTailAlignmentCommitted = seededTailAlignmentCommitted" in transcriptVisibilityOwner)
        assertTrue(
            "transcriptVisibilityCommitted || acceptedSendRevealedTranscript || authoritativeEmptyPresentationReady," in
                screen,
        )
        assertTrue(".withheldTranscriptSemantics(withheld = !transcriptReadyToReveal)" in screen)
    }

    /** Ensures terminal open cancels its foreground sweep sibling before returning. */
    @Test
    fun terminalConversationOpenStopsItsForegroundSweepSibling() {
        val sourceCandidates =
            listOf(
                File("src/main/java/dev/ipf/whitenoise/android"),
                File("app/src/main/java/dev/ipf/whitenoise/android"),
            )
        val sourceRoot = sourceCandidates.first(File::isDirectory)
        val runStart =
            conversationControllerSource()
                .substringAfter("internal suspend fun ConversationController.runStart(account: String)")
                .substringBefore("private fun ConversationController.discardInitialTimelineSeedForFailure")

        assertTrue("val foregroundSweepJob = launch" in runStart)
        assertTrue("foregroundSweepJob.cancel()" in runStart)
    }

    /** Rejects missing, duplicated, or inverted source windows before substring assertions run. */
    private fun assertUniqueOrderedWindow(
        source: String,
        start: String,
        end: String,
    ) {
        assertEquals(1, source.countOccurrences(start))
        assertEquals(1, source.countOccurrences(end))
        assertTrue(source.indexOf(start) < source.indexOf(end))

}
