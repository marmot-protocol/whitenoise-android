@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.normalizeRelayUrls
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted

/**
 * MDK's relay health for one account while Relays shows it: a status per relay and warnings about the inbox list.
 * [read] is MDK's local answer and never dials; [inboxCheck] asks the inbox relays and returns the answer after it.
 */
@Stable
internal class AccountRelayHealthState(
    private val account: String,
    private val read: suspend () -> AccountRelayHealthFfi,
    private val inboxCheck: suspend () -> AccountRelayHealthFfi,
) {
    var health by mutableStateOf<AccountRelayHealthFfi?>(null)
        private set
    private var requested by mutableStateOf(false)
    var checkFailed by mutableStateOf(false)
        private set

    /** A check this screen asked for is waiting, or MDK reports one running on some relay. */
    val checking: Boolean get() = requested || health?.rows?.any { it.checking } == true

    /** Re-reads MDK's answer; a failed read keeps the last one rather than showing nothing. */
    suspend fun refresh() {
        runCatchingCancellable { read() }.onSuccess { health = it }
    }

    /** Re-reads when MDK says this account's relay health changed. */
    suspend fun onEvent(event: MarmotEventFfi) {
        if (event is MarmotEventFfi.RelayHealthChanged && event.accountLabel == account) refresh()
    }

    /**
     * Checks the inbox relays once. A check MDK is already running is not a failure: its answer arrives as a change
     * event, and the rows say they are checking meanwhile.
     */
    suspend fun check() {
        if (checking) return
        requested = true
        checkFailed = false
        try {
            runCatchingCancellable { inboxCheck() }
                .onSuccess { health = it }
                .onFailure { error ->
                    checkFailed = error !is MarmotKitException.RelayCheckRunning
                    refresh()
                }
        } finally {
            requested = false
        }
    }
}

/**
 * The active account's relay health, made anew for each account or runtime. While the screen is started it reads
 * once and then follows MDK's change events; a new [lists] reads again, because a list edit changes the rows.
 */
@Composable
internal fun rememberAccountRelayHealth(
    appState: WhiteNoiseAppState,
    account: String?,
    lists: AccountRelayListsFfi?,
): AccountRelayHealthState? {
    val holder =
        remember(account, appState.runtimeGeneration) {
            account?.let { ref ->
                AccountRelayHealthState(
                    account = ref,
                    read = { appState.marmotIo { accountRelayHealth(ref) } },
                    inboxCheck = { appState.marmotIo { checkAccountRelays(ref) } },
                )
            }
        }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(holder, lifecycle) {
        val state = holder ?: return@LaunchedEffect
        appState.followEventsWhileStarted(lifecycle) { nextEvent ->
            state.refresh()
            while (nextEvent != null) state.onEvent(nextEvent() ?: break)
        }
    }
    LaunchedEffect(holder, lists) { if (lists != null) holder?.refresh() }
    return holder
}

/** What the Relays list renders from MDK's health, and what its warnings and check do. */
internal data class RelayHealthView(
    val health: AccountRelayHealthFfi,
    val checking: Boolean = false,
    val checkFailed: Boolean = false,
    val onCheck: () -> Unit = {},
    val onAddInbox: () -> Unit = {},
    val onRemoveInbox: (List<String>) -> Unit = {},
)

/** MDK's row for [url], matched on the canonical address so a differently spelled list entry still finds it. */
internal fun AccountRelayHealthFfi.rowFor(url: String): RelayHealthRowFfi? {
    val canonical = canonicalRelay(url)
    return rows.firstOrNull { it.url == url }
        ?: canonical?.let { rows.firstOrNull { row -> canonicalRelay(row.url) == it } }
}

/** The inbox list entries that name any of [urls], as the list spells them, for removing them from the list. */
internal fun inboxEntriesFor(
    lists: AccountRelayListsFfi,
    urls: List<String>,
): List<String> {
    val wanted = urls.toSet() + urls.mapNotNull(::canonicalRelay)
    return lists.inbox.relays.filter { it in wanted || canonicalRelay(it) in wanted }
}

/**
 * The app's canonical address, without the slash of a root address, which names the same relay either way. A slash
 * after a path is kept, because `/inbox` and `/inbox/` are distinct endpoints.
 */
private fun canonicalRelay(url: String): String? =
    normalizeRelayUrls(listOf(url)).singleOrNull()?.let { relay ->
        val root = relay.substringAfter("://").count { it == '/' } == 1
        if (root && relay.endsWith('/')) relay.dropLast(1) else relay
    }
