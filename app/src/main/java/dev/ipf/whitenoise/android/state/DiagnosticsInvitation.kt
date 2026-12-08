package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job

/** How long a new install keeps diagnostic logs on the device while the person has not been asked yet. */
internal const val DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS = 24L * 60 * 60 * 1000

/** How long a ready account uses the app before the chat list asks, unless a conversation exists sooner. */
internal const val DIAGNOSTICS_INVITATION_ASK_DELAY_MS = 5L * 60 * 1000

/** How often a running process rechecks the recording window; a coroutine delay pauses while the device sleeps. */
internal const val DIAGNOSTICS_INVITATION_EXPIRY_CHECK_MS = 60L * 1000

/**
 * The deferred diagnostics question for a new install.
 *
 * A new install records diagnostic logs on this device only, with upload off, and asks later from the chat list
 * instead of interrupting sign up. Sharing then uploads what is still on the device. Declining, dismissing, or
 * 24 hours without an answer stop recording and delete those logs. Usage analytics is never collected before an
 * explicit grant; MDK keeps that receipt. These are host presentation flags and never authorize an upload.
 */
internal class DiagnosticsInvitation(
    private val preferences: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Whether the install still owes the person the deferred question. */
    var pending by mutableStateOf(preferences.contains(STARTED_KEY))
        private set

    /** When this install first reached a ready account while the question was pending. */
    var readyAtMs by mutableStateOf(preferences.getLong(READY_KEY, 0L).takeIf { it > 0L })
        private set

    /** The chat-list card asked the startup owner to open the diagnostics sheet. Not persisted. */
    var openRequested by mutableStateOf(false)

    /** Logs recorded before an answer still need deleting, retried after a failed deletion. */
    val purgePending: Boolean get() = preferences.getBoolean(PURGE_KEY, false)

    /** Whether logs are being kept on the device, unshared, while the question is pending. */
    val recording: Boolean get() = pending && !preferences.getBoolean(EXPIRED_KEY, false)

    /** When unanswered local recording ends, or null when it is not running. */
    val recordingDeadlineMs: Long?
        get() =
            if (recording) preferences.getLong(STARTED_KEY, 0L) + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS else null

    /** Wall-clock time left in unanswered recording, or null when it is not running. */
    fun recordingRemainingMs(): Long? = recordingDeadlineMs?.let { it - now() }

    /** The in-process watch that ends unanswered recording on time. Not persisted. */
    var expiryWatch: Job? = null

    /** Unanswered recording has run its window. A clock moved backwards also ends it rather than extending it. */
    fun recordingDue(): Boolean {
        if (!recording) return false
        val elapsed = now() - preferences.getLong(STARTED_KEY, 0L)
        return elapsed !in 0 until DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
    }

    /** Starts unshared local recording for a new install that has never answered. */
    fun start() {
        check(
            preferences
                .edit()
                .putLong(STARTED_KEY, now())
                .remove(EXPIRED_KEY)
                .remove(READY_KEY)
                .commit(),
        ) { "Could not save diagnostics invitation" }
        pending = true
        readyAtMs = null
    }

    /** Ends unanswered recording; the question stays pending, but sharing now starts fresh. */
    fun expire() {
        check(
            preferences
                .edit()
                .putBoolean(EXPIRED_KEY, true)
                .putBoolean(PURGE_KEY, true)
                .commit(),
        ) {
            "Could not save diagnostics invitation expiry"
        }
    }

    /** Adds the answer to [editor]; a decline marks the unshared logs for deletion. Call [settled] after commit. */
    fun settleInto(
        editor: SharedPreferences.Editor,
        shared: Boolean,
    ): SharedPreferences.Editor {
        if (!pending) return editor
        return editor
            .remove(STARTED_KEY)
            .remove(EXPIRED_KEY)
            .remove(READY_KEY)
            .putBoolean(PURGE_KEY, !shared)
    }

    /** Publishes a committed [settleInto]. */
    fun settled() {
        pending = preferences.contains(STARTED_KEY)
        readyAtMs = null
    }

    /** The unshared logs were deleted. */
    fun purged() {
        preferences.edit().remove(PURGE_KEY).commit()
    }

    /** Remembers the first ready account so the chat list can wait a few minutes before asking. */
    fun noteReady() {
        if (!pending || readyAtMs != null) return
        val at = now()
        if (preferences.edit().putLong(READY_KEY, at).commit()) readyAtMs = at
    }

    /** Whether the chat list may ask now: after a conversation exists, or after a few minutes of use. */
    fun askable(
        hasConversations: Boolean,
        nowMs: Long = now(),
    ): Boolean {
        val ready = readyAtMs ?: return false
        return pending && (hasConversations || nowMs - ready >= DIAGNOSTICS_INVITATION_ASK_DELAY_MS)
    }

    /** Milliseconds until [askable] turns true by time alone, or null when it never will. */
    fun askDelayRemainingMs(nowMs: Long = now()): Long? {
        val ready = readyAtMs?.takeIf { pending } ?: return null
        return (ready + DIAGNOSTICS_INVITATION_ASK_DELAY_MS - nowMs).coerceAtLeast(0L)
    }

    companion object {
        const val STARTED_KEY = "diagnostics_invitation_started_ms"
        const val EXPIRED_KEY = "diagnostics_invitation_recording_expired"
        const val READY_KEY = "diagnostics_invitation_ready_ms"
        const val PURGE_KEY = "diagnostics_invitation_purge_pending"
    }
}
