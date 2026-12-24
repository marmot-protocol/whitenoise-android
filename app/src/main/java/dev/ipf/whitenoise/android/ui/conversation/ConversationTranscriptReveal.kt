package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.hasKnownTranscriptPresentation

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

/** Accepts an empty conversation only after its authoritative timeline and route state settle. */
internal fun conversationAuthoritativeEmptyPresentationReady(
    authoritativeEmptyTimeline: Boolean,
    routePresentationSettled: Boolean,
    inviteAcceptanceResolutionPending: Boolean,
): Boolean =
    authoritativeEmptyTimeline &&
        routePresentationSettled &&
        !inviteAcceptanceResolutionPending

/** The anchored loader is reserved for non-chat-list, non-notification routes when no recovery UI is already shown. */
internal fun ConversationTranscriptInputs.showsAnchoredLoadingOverlay(): Boolean =
    !chatListOpen &&
        notificationOpenRequestId == 0L &&
        !list.transcriptReadyToReveal &&
        !search.transcriptPresentationNeedsRetry &&
        !list.seededTailState.recoveryVisible.value
