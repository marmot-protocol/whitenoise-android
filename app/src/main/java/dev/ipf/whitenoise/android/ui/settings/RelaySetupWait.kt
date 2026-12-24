package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.chats.LocalChatRelayNotices
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Whether the active account has been told that its receiving relays are missing. [watchReceivingRelays] then does not
 * hide that again for another minute.
 *
 * The shell keeps it for each account above its routes, so opening a chat or Settings does not lose it, and Chats and
 * Support agree. It is not saved with a screen: a restored value could belong to another account. Without a shell it
 * lives as long as the caller.
 */
@Composable
internal fun rememberRelaysOverdue(appState: WhiteNoiseAppState): MutableState<Boolean> {
    val account = appState.activeAccountRef
    val local = remember(appState, account) { mutableStateOf(false) }
    return LocalChatRelayNotices.current?.forAccount(account, appState.runtimeGeneration)?.relaysOverdue ?: local
}

/**
 * Reports the receiving relays of [account] to [onState], for a screen that asks for a missing inbox list.
 *
 * Chats opens before a new account's lists are published (#6094), so a missing list is read again while setup is
 * unfinished. For the first minute that counts as [SupportRelayState.Loading]. MDK can give up on setup and still call
 * it unfinished, so after that minute, or at once when [overdue] is set, the list is reported as missing. Reading goes
 * on even then, so a late setup clears the warning. Nothing is read while the screen of [lifecycle] is not visible.
 *
 * A missing list sets [overdue] and only a usable one clears it. A failed read says nothing about the lists: while
 * [overdue] is set the list stays missing and is read again at the same pace, until a read succeeds. Without that
 * warning a failed read is [SupportRelayState.Unavailable] and ends the wait.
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
    var waitedMillis = 0L
    var pauseMillis = FIRST_SETUP_PAUSE_MILLIS
    while (state.needsAnotherRead(overdue.value)) {
        val publishing = isPublishingSetup(account)
        state = read()
        // Setup that is over ends the wait only once a read shows what it left behind.
        val setupEnded = !publishing && state != SupportRelayState.Unavailable
        if (setupEnded || !state.needsAnotherRead(overdue.value)) break
        val quiet = !overdue.value && waitedMillis < ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS
        report(if (quiet) SupportRelayState.Loading else SupportRelayState.Missing)
        delay(pauseMillis)
        waitedMillis += pauseMillis
        pauseMillis = (pauseMillis * 2).coerceAtMost(LONGEST_SETUP_PAUSE_MILLIS)
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
    }
    report(state)
}

/** A missing list can still arrive, and a read that failed once the account was [warned] must not end the warning. */
private fun SupportRelayState.needsAnotherRead(warned: Boolean): Boolean =
    this == SupportRelayState.Missing || (warned && this == SupportRelayState.Unavailable)

private const val FIRST_SETUP_PAUSE_MILLIS = 500L
private const val LONGEST_SETUP_PAUSE_MILLIS = 8_000L
