package dev.ipf.whitenoise.android.state

/**
 * Captured media-upload session epoch owned by one [ConversationController].
 * Advances only by a single step when an early-opened cross-account notification
 * controller survives account activation.
 */
internal class ConversationMediaSessionEpoch(
    initialEpoch: Long,
) {
    var value: Long = initialEpoch
        private set

    /** Adopts [activatedEpoch] only when it is the exact single step after [expectedPreviousEpoch]. */
    fun adoptActivated(
        expectedPreviousEpoch: Long,
        activatedEpoch: Long,
    ): Boolean {
        if (value != expectedPreviousEpoch || activatedEpoch != expectedPreviousEpoch + 1L) {
            return false
        }
        value = activatedEpoch
        return true
    }
}

/** Current media-upload session epoch owned by this controller. */
internal val ConversationController.mediaUploadSessionEpoch: Long
    get() = mediaUploadSession.value

/** Advances this controller's media upload session by one step when early-open activation lands. */
internal fun ConversationController.adoptActivatedMediaUploadSessionEpoch(
    expectedPreviousEpoch: Long,
    activatedEpoch: Long,
): Boolean = mediaUploadSession.adoptActivated(expectedPreviousEpoch, activatedEpoch)
