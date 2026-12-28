package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager.IMPORTANCE_LOW
import android.app.NotificationManager.IMPORTANCE_NONE

/**
 * Resolved Android notification channel for one post pass. [quiet] is a channel the user lowered to low importance or
 * below, so its card is written silently. [soundless] is a channel with no sound and no vibration, such as Agent
 * completions by default: it makes no noise of its own but keeps its heads-up banner, so its card is written as a
 * normal post.
 */
internal data class ResolvedPostChannel(
    val channelId: String,
    val quiet: Boolean,
    val soundless: Boolean = false,
)

/** Applies platform quietness and permits a redacted alert only on a still-existing expected channel. */
internal fun resolvedPostChannel(
    channelId: String,
    channel: NotificationChannel?,
    alertOnlyOnExistingChannelId: String?,
    forceQuiet: Boolean,
): ResolvedPostChannel {
    val missingAlertChannel = alertOnlyOnExistingChannelId != null && channel?.id != alertOnlyOnExistingChannelId
    val lowered = channel != null && channel.importance in IMPORTANCE_NONE..IMPORTANCE_LOW
    return ResolvedPostChannel(
        channelId = channelId,
        quiet = forceQuiet || missingAlertChannel || lowered,
        soundless = channel != null && channel.sound == null && !channel.shouldVibrate(),
    )
}

/** True when a post on this channel cannot ring, so it must not hold the account's audible alert. */
private val ResolvedPostChannel.cannotRing: Boolean get() = quiet || soundless

/**
 * Hands [heldAlert] back when this channel cannot ring, so a silent card does not take the audible alert from the
 * next message. Committing a released claim later does nothing.
 */
internal fun ResolvedPostChannel.releasingRingWhenQuiet(heldAlert: NotificationAlertReservation?): ResolvedPostChannel {
    if (cannotRing) heldAlert?.release()
    return this
}

/**
 * The alert claim the card write still holds: none once [releasingRingWhenQuiet] handed it back. Passing the
 * released claim on would make the write treat the card as superseded and build it silent, which would drop the
 * heads-up banner of a soundless channel.
 */
internal fun ResolvedPostChannel.heldRing(heldAlert: NotificationAlertReservation?): NotificationAlertReservation? {
    val released = cannotRing
    return heldAlert?.takeUnless { released }
}
