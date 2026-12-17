package dev.ipf.whitenoise.android.ui.conversation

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
