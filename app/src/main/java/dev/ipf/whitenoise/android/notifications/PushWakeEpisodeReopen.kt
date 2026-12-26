package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.content.SharedPreferences

/**
 * Set when a wake, unlock or network return arrived while a spent episode was cooling down. It owes one new episode
 * after the cooldown, and only these external edges set it, so a device that keeps failing never re-arms itself.
 */
internal const val KEY_WAKE_REOPEN_REQUESTED = "push_wake_reopen_requested"

/** True while a spent episode owes one new episode to a wake or lifecycle edge that arrived during its cooldown. */
internal fun PushTokenStore.pushWakeReopenRequested(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        preferences.getBoolean(KEY_WAKE_REOPEN_REQUESTED, false)
    }

/** True when a pending wake can still be served: attempts remain, or an edge during the cooldown owes a new episode. */
internal fun PushTokenStore.pushWakeRecoveryOwed(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        pushWakeCatchUpPending() && (pushWakeAttempts() < PUSH_WAKE_MAX_ATTEMPTS || pushWakeReopenRequested())
    }

/**
 * Admits the episode for an external wake or lifecycle edge, in [editor] and under the caller's [PushTokenStore.LOCK].
 * The edge refills the workers' hand-off budget. A spent episode reopens at once after its cooldown, and during it the
 * edge records the owed reopen.
 */
internal fun PushTokenStore.admitSpentPushWakeEpisodeLocked(
    editor: SharedPreferences.Editor,
    nowMs: Long,
) {
    editor.remove(KEY_WAKE_HANDOFFS)
    if (pushWakeAttempts() < PUSH_WAKE_MAX_ATTEMPTS) return
    if (pushWakeRetryDelay(nowMs) == 0L) {
        editor.clearPushWakeEpisode()
    } else {
        editor.putBoolean(KEY_WAKE_REOPEN_REQUESTED, true)
    }
}

/** True once a spent episode's cooldown has ended and an edge during that cooldown asked for a new episode. */
internal fun PushTokenStore.pushWakeReopenDue(nowMs: Long): Boolean =
    synchronized(PushTokenStore.LOCK) {
        pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS && pushWakeReopenRequested() && pushWakeRetryDelay(nowMs) == 0L
    }

/**
 * Reopens a spent episode once its cooldown has ended, but only when an edge during that cooldown asked for it.
 * The new episode gets the full four-attempt budget. Returns false only when the reopen fails to persist.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.reopenRequestedPushWakeEpisode(nowMs: Long): Boolean =
    synchronized(PushTokenStore.LOCK) {
        if (!pushWakeReopenDue(nowMs)) return@synchronized true
        preferences.edit().clearPushWakeEpisode().commit()
    }

/** Ends the episode in this editor: its attempts, its backoff or cooldown, any reopen it owes and its hand-offs. */
internal fun SharedPreferences.Editor.clearPushWakeEpisode(): SharedPreferences.Editor {
    remove(KEY_WAKE_HANDOFFS)
    remove(KEY_WAKE_ATTEMPTS)
    remove(KEY_WAKE_RETRY_AT)
    remove(KEY_WAKE_REOPEN_REQUESTED)
    return this
}
