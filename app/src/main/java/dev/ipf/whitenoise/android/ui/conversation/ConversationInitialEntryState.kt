package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.isWithheld
import kotlinx.coroutines.flow.first

/** First-open loading and recovery. The surface retains a stalled backfill when its composition leaves. */
@Stable
internal class ConversationInitialEntryState(
    awaitingAuthoritativeTimeline: Boolean,
    surfaceState: ConversationSurfaceState,
) {
    var loadStarted by mutableStateOf(false)
        private set
    var awaitsAuthoritativeTail by mutableStateOf(awaitingAuthoritativeTimeline)
        private set
    var backfillStalled by surfaceState.initialTimelineBackfillNoProgress
        private set
    var backfillRetryGeneration by mutableLongStateOf(0L)
        private set

    /** Opens the initial load gate once the screen enters composition. */
    fun startLoad() {
        loadStarted = true
    }

    /** Dismisses the backfill error and restarts the matching initial history effect. */
    fun retryBackfill() {
        backfillStalled = false
        requestBackfillRetry()
    }

    /** Restarts initial history after the controller retries a full-screen load failure. */
    fun requestBackfillRetry() {
        backfillRetryGeneration += 1L
    }

    /** Receives the result from backfill owned by saved viewport restoration. */
    fun reportSavedBackfillStall(stalled: Boolean) {
        backfillStalled = stalled
    }

    /** Clears a stale stall and decides if first-open history still needs to page. */
    fun prepareBackfill(
        hasInitialPosition: Boolean,
        inviteBlocksHistory: Boolean,
        hasRenderableRows: Boolean,
    ): Boolean {
        if (hasRenderableRows || inviteBlocksHistory) backfillStalled = false
        return loadStarted && !hasInitialPosition && !inviteBlocksHistory && !hasRenderableRows
    }

    /** An exhausted window settles without a row, while a renderable window still needs positioning. */
    fun finishBackfill(
        result: ConversationInitialTimelineBackfillResult,
        position: ConversationSeededTailState,
    ) {
        when (result) {
            ConversationInitialTimelineBackfillResult.Exhausted -> {
                backfillStalled = false
                position.initialTimelineAnchored.value = true
            }
            ConversationInitialTimelineBackfillResult.Renderable -> backfillStalled = false
            ConversationInitialTimelineBackfillResult.NoProgress -> backfillStalled = true
            ConversationInitialTimelineBackfillResult.Failed,
            ConversationInitialTimelineBackfillResult.NotReady,
            ConversationInitialTimelineBackfillResult.Superseded,
            -> Unit
        }
    }

    /** Commits measured tail alignment and releases a seed that was waiting for real history. */
    fun commitSeededTail(
        position: ConversationSeededTailState,
        onAuthoritativeTail: () -> Unit,
    ) {
        position.recoveryVisible.value = false
        position.committed.value = true
        if (awaitsAuthoritativeTail) {
            awaitsAuthoritativeTail = false
            onAuthoritativeTail()
            position.initialTimelineAnchored.value = true
        }
    }

    /** The empty transcript can present once the authoritative window and route have settled. */
    fun authoritativeEmptyReady(
        controller: ConversationController,
        hasRenderableRows: Boolean,
    ): Boolean =
        conversationAuthoritativeEmptyPresentationReady(
            authoritativeEmptyTimeline =
                loadStarted &&
                    controller.hasPublishedAuthoritativeTimeline &&
                    !hasRenderableRows &&
                    !controller.hasMoreBefore &&
                    !controller.hasMoreAfterTimeline &&
                    !controller.isLoadingPage &&
                    !controller.isLoading,
            routePresentationSettled =
                controller.error == null &&
                    !controller.terminalConversationUnavailable &&
                    !controller.group.pendingConfirmation,
            inviteAcceptanceResolutionPending = controller.inviteAcceptanceResolutionPending,
        )
}

/** Pages past windows with no renderable rows before the first viewport position is chosen. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
internal fun ConversationInitialBackfillEffect(
    controller: ConversationController,
    entry: ConversationInitialEntryState,
    position: ConversationSeededTailState,
    hasSavedViewport: Boolean,
    latestRenderableId: String?,
) {
    val currentController by rememberUpdatedState(controller)
    LaunchedEffect(
        controller,
        entry.loadStarted,
        controller.inviteBlocksHistory,
        controller.timeline.isEmpty(),
        latestRenderableId,
        entry.backfillRetryGeneration,
    ) {
        // Wait inside the effect so its own page request cannot restart it. A withheld window has rows it may not
        // show yet, so paging past it would only leave the chat at its oldest history (#5909).
        snapshotFlow { controller.isLoading || controller.isLoadingPage || controller.isWithheld }.first { !it }
        val shouldPage =
            entry.prepareBackfill(
                hasInitialPosition = position.initialTimelineAnchored.value || hasSavedViewport,
                inviteBlocksHistory = controller.inviteBlocksHistory,
                hasRenderableRows = latestRenderableId != null,
            )
        if (!shouldPage) return@LaunchedEffect

        val isCurrent = { currentController === controller && !controller.inviteBlocksHistory }
        val result =
            backfillInitialConversationTimeline(
                snapshot = controller::initialTimelineBackfillSnapshot,
                loadOlder = controller::loadOlderTimelinePage,
                isCurrent = isCurrent,
            )
        if (isCurrent()) entry.finishBackfill(result, position)
    }
}
