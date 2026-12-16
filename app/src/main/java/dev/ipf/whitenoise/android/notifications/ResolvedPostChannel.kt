package dev.ipf.whitenoise.android.notifications

/** Resolved Android notification channel and its effective quiet state for one post pass. */
internal data class ResolvedPostChannel(
    val channelId: String,
    val quiet: Boolean,
)

/**
 * Hands [heldAlert] back when this channel makes no noise, so a silent card does not take the audible alert from
 * the next message. Committing a released claim later does nothing.
 */
internal fun ResolvedPostChannel.releasingRingWhenQuiet(heldAlert: NotificationAlertReservation?): ResolvedPostChannel {
    if (quiet) heldAlert?.release()
    return this
}
