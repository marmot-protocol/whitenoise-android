package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Whether [account] has been told that its receiving relays are missing. [watchReceivingRelays] then does not hide
 * that again for another minute. Keep it where it outlives the control that shows the warning.
 */
@Composable
internal fun rememberRelaysOverdue(account: String?) = rememberSaveable(account) { mutableStateOf(false) }

/**
 * Reports the receiving relays of [account] to [onState], for a screen that asks for a missing inbox list.
 *
 * Chats opens before a new account's lists are published (#6094), so a missing list is read again while setup is
 * unfinished. For the first minute that counts as [SupportRelayState.Loading]. MDK can give up on setup and still call
 * it unfinished, so after that minute, or at once when [overdue] is set, the list is reported as missing. Reading goes
 * on even then, so a late setup clears the warning. Nothing is read while the screen of [lifecycle] is not visible.
 *
 * A missing list sets [overdue] and only a usable one clears it, so a failed read in between does not restart the wait.
 *
 * The setup state is read before the lists, so lists published in between are never reported as missing.
 */
internal suspend fun watchReceivingRelays(
    account: String,
    loadRelayLists: suspend (String) -> AccountRelayListsFfi?,
    isPublishingSetup: suspend (String) -> Boolean,
    lifecycle: Lifecycle,
    overdue: MutableState<Boolean>,
    onState: (SupportRelayState) -> Unit,
) {
    /** Reads the lists once. A failed read counts as unavailable. */
    suspend fun read() = supportRelayState(runCatchingCancellable { loadRelayLists(account) }.getOrNull())

    /** Remembers a warning that is given or settled, and passes [state] on. */
    fun report(state: SupportRelayState) {
        if (state == SupportRelayState.Missing) overdue.value = true
        if (state == SupportRelayState.Configured) overdue.value = false
        onState(state)
    }

    var state = read()
    var waitedMillis = if (overdue.value) ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS else 0L
    var pauseMillis = FIRST_SETUP_PAUSE_MILLIS
    while (state == SupportRelayState.Missing) {
        val publishing = isPublishingSetup(account)
        state = read()
        if (!publishing || state != SupportRelayState.Missing) break
        report(if (waitedMillis < ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS) SupportRelayState.Loading else state)
        delay(pauseMillis)
        waitedMillis += pauseMillis
        pauseMillis = (pauseMillis * 2).coerceAtMost(LONGEST_SETUP_PAUSE_MILLIS)
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
    }
    report(state)
}

private const val FIRST_SETUP_PAUSE_MILLIS = 500L
private const val LONGEST_SETUP_PAUSE_MILLIS = 8_000L
