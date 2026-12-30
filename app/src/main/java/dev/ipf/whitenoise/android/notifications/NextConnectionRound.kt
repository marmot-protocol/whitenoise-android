package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pushWakeRecoveryAllowed
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Tells a kept connection's retry loop when to stop waiting: a start command in [starts], or [receiverActive] turning
 * true, because the receiver also reconnects without the loop. The next round then clears the warning (#6352).
 */
internal class NextConnectionRound(
    private val starts: Channel<Unit>,
    private val receiverActive: StateFlow<Boolean>,
) {
    private var activeWhenRoundEnded = false

    /** A round serves every start delivered before it. */
    fun onRoundStarted() {
        starts.tryReceive()
    }

    /** A receiver that was already active when a round failed is no reason for another round. */
    fun onRoundEnded() {
        activeWhenRoundEnded = receiverActive.value
    }

    /** Suspends until the next start, or until a receiver that was down after the last round is up. */
    suspend fun await() {
        val recovered = receiverActive.dropWhile { it && activeWhenRoundEnded }.filter { it }.map { }
        merge(starts.receiveAsFlow(), recovered).first()
    }
}

/**
 * Runs one round of attempts within the recovery lifetime that is current when it starts. Removing an account ends
 * that lifetime, so a round that kept an earlier one could never start the runtime for the accounts left (#6352).
 */
internal suspend fun NotificationRuntimeSupervisor.superviseConnectionRound(
    appState: WhiteNoiseAppState,
    trigger: ForegroundStartTrigger,
    startRuntime: suspend () -> Boolean,
    onAttemptFailed: (attempt: Int, retryDelayMillis: Long?, failureClass: String) -> Unit = { _, _, _ -> },
): NotificationRuntimeSupervisionOutcome {
    val recoveryGeneration = appState.notificationRuntimeRecoveryGeneration()
    return superviseAttempt(
        recoveryAllowed = {
            appState.notificationRuntimeRecoveryAllowed(recoveryGeneration) &&
                (trigger != ForegroundStartTrigger.PushWake || appState.pushWakeRecoveryAllowed())
        },
        startRuntime = startRuntime,
        onAttemptFailed = onAttemptFailed,
    )
}
