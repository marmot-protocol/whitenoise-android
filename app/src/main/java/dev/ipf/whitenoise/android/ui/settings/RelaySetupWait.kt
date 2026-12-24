package dev.ipf.whitenoise.android.ui.settings

import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Reports the receiving relays of [account] to [onState], for a screen that asks for a missing inbox list.
 *
 * Chats opens before a new account's lists are published (#6094), so a missing list is read again while setup is
 * unfinished. For the first minute that counts as [SupportRelayState.Loading]. MDK can give up on setup and still call
 * it unfinished, so after that minute, or at once with [alreadyWaited], the list is reported as missing. Reading goes
 * on even then, so a late setup clears the warning. Nothing is read while the screen of [lifecycle] is not visible.
 *
 * The setup state is read before the lists, so lists published in between are never reported as missing.
 */
internal suspend fun watchReceivingRelays(
    account: String,
    loadRelayLists: suspend (String) -> AccountRelayListsFfi?,
    isPublishingSetup: suspend (String) -> Boolean,
    lifecycle: Lifecycle,
    alreadyWaited: Boolean,
    onState: (SupportRelayState) -> Unit,
) {
    /** Reads the lists once. A failed read counts as unavailable. */
    suspend fun read() = supportRelayState(runCatchingCancellable { loadRelayLists(account) }.getOrNull())

    var state = read()
    var waitedMillis = if (alreadyWaited) ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS else 0L
    var pauseMillis = FIRST_SETUP_PAUSE_MILLIS
    while (state == SupportRelayState.Missing) {
        val publishing = isPublishingSetup(account)
        state = read()
        if (!publishing || state != SupportRelayState.Missing) break
        onState(if (waitedMillis < ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS) SupportRelayState.Loading else state)
        delay(pauseMillis)
        waitedMillis += pauseMillis
        pauseMillis = (pauseMillis * 2).coerceAtMost(LONGEST_SETUP_PAUSE_MILLIS)
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
    }
    onState(state)
}

private const val FIRST_SETUP_PAUSE_MILLIS = 500L
private const val LONGEST_SETUP_PAUSE_MILLIS = 8_000L
