package dev.ipf.whitenoise.android.state

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Retry only if expiry was due and the recorder still reports that the invitation is recording. */
private const val RECORDING_EXPIRY_RETRY_MS = 60_000L

/**
 * Sleeps until the recording deadline. Rechecks wall time on a clock change or device wake because a coroutine
 * delay may pause during deep sleep. Once armed, a clock signal only interrupts the wait, never an expiry in flight.
 */
internal suspend fun DiagnosticsInvitation.awaitUnansweredRecordingExpiry(
    context: Context,
    expire: suspend () -> Unit,
) {
    val wakeups = Channel<Unit>(Channel.CONFLATED)
    val receiver =
        object : BroadcastReceiver() {
            /** Wakes the current wait so it can read the new wall time. */
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                wakeups.trySend(Unit)
            }
        }
    val filter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_SCREEN_ON) }
    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    try {
        while (recording) {
            val due = recordingDue()
            if (due) expire()
            val remaining = recordingRemainingMs() ?: break
            val waitMs = if (due) RECORDING_EXPIRY_RETRY_MS else remaining.coerceAtLeast(1L)
            withTimeoutOrNull(waitMs) { wakeups.receive() }
        }
    } finally {
        context.unregisterReceiver(receiver)
        wakeups.close()
    }
}
