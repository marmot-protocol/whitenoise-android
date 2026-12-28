package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.hasKnownTranscriptPresentation
import dev.ipf.whitenoise.android.state.isWithheld

/**
 * Remembers the check that lets the transcript paint. It withholds every row until the first page, or the failure that
 * replaces it, has settled: a message accepted during that wait, or the chat-list preview row, would otherwise appear
 * without the history around it (#5880).
 *
 * Paint evaluates the check, so the page's arrival is captured here with the rows being composed. Read during paint
 * instead, it could already be true while the composed rows are still the lone preview.
 */
@Composable
internal fun rememberTranscriptRevealGate(
    controller: ConversationController,
    notificationOpenRequestId: Long,
    initialSearchRevealPending: () -> Boolean,
    initialPresentationCommitted: () -> Boolean,
): () -> Boolean {
    val composedWithHistory = controller.hasPublishedAuthoritativeTimeline
    return {
        composedWithHistory &&
            conversationTranscriptReadyToReveal(
                initialPresentationCommitted = initialPresentationCommitted(),
                notificationOpenRequestId = notificationOpenRequestId,
                transcriptPresentationKnown = controller.hasKnownTranscriptPresentation,
                initialSearchRevealPending = initialSearchRevealPending(),
            )
    }
}

/**
 * The first search landing must settle before revealing its transcript.
 * A notification-routed group also waits for trustworthy sender presentation.
 */
internal fun conversationTranscriptReadyToReveal(
    initialPresentationCommitted: Boolean,
    notificationOpenRequestId: Long,
    transcriptPresentationKnown: Boolean,
    initialSearchRevealPending: Boolean = false,
): Boolean =
    !initialSearchRevealPending &&
        initialPresentationCommitted &&
        (notificationOpenRequestId == 0L || transcriptPresentationKnown)

/**
 * Whether the rows the list rests on may count as read. A first search landing hides them, and it can end before the
 * list has measured the window it loaded, while the layout still names the hidden rows.
 */
internal fun ConversationNavigationState.restingRowsAreReadable(
    viewport: ConversationTimelineViewport,
    timeline: List<TimelineMessage>,
): Boolean = initialSearchReveal == null || (!initialSearchRevealPending && viewport.hasMeasuredTimeline(timeline))

/** Accepts an empty conversation only after its authoritative timeline and route state settle. */
internal fun conversationAuthoritativeEmptyPresentationReady(
    authoritativeEmptyTimeline: Boolean,
    routePresentationSettled: Boolean,
    inviteAcceptanceResolutionPending: Boolean,
): Boolean =
    authoritativeEmptyTimeline &&
        routePresentationSettled &&
        !inviteAcceptanceResolutionPending

/**
 * An empty transcript stays blank while its empty state would be a guess. A notification open holds that copy and
 * unverified sender chrome without flashing a spinner (#2231, #5229). A chat whose hide list cannot be read holds rows
 * it may not show, so neither a loader nor "no messages" would be true (#5909).
 */
internal fun ConversationTranscriptInputs.holdsBlankTranscript(): Boolean =
    controller.isWithheld ||
        (
            notificationOpenRequestId != 0L &&
                !controller.terminalConversationUnavailable &&
                !list.transcriptReadyToReveal
        )

/** The anchored loader is reserved for non-chat-list, non-notification routes when no recovery UI is already shown. */
internal fun ConversationTranscriptInputs.showsAnchoredLoadingOverlay(): Boolean =
    !chatListOpen &&
        notificationOpenRequestId == 0L &&
        !list.transcriptReadyToReveal &&
        !search.transcriptPresentationNeedsRetry &&
        !list.seededTailState.recoveryVisible.value
