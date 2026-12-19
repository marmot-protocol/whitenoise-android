@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayLivenessFfi
import dev.ipf.marmotkit.RelayLivenessSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.normalizeRelayUrls
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/** How often Relays re-reads health while a check it did not start is running; that check may end without an event. */
private const val BACKGROUND_CHECK_POLL_MS = 2_000L

/** How long Relays waits before reopening a liveness stream that ended or failed to open. */
private const val LIVENESS_RETRY_MS = 2_000L

/** Latest relay lists and health cached per `(appState, accountRef, runtimeGeneration)` for instant drill-down. */
private data class CachedRelaySession(
    val lists: AccountRelayListsFfi? = null,
    val health: AccountRelayHealthFfi? = null,
)

private val relaySessionCacheLock = Any()
private val relaySessionCache = WeakHashMap<WhiteNoiseAppState, MutableMap<Pair<String, Int>, CachedRelaySession>>()

/** Returns the cached relay lists for [accountRef] and [runtimeGeneration], or null if not yet loaded. */
internal fun cachedAccountRelayLists(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): AccountRelayListsFfi? {
    if (accountRef == null) return null
    return synchronized(relaySessionCacheLock) {
        relaySessionCache[appState]?.get(accountRef to runtimeGeneration)?.lists
    }
}

/** Stores [lists] for [accountRef] and [runtimeGeneration] so drill-down routes render on the first frame. */
internal fun cacheAccountRelayLists(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
    lists: AccountRelayListsFfi,
) {
    if (accountRef == null) return
    synchronized(relaySessionCacheLock) {
        val entries = relaySessionCache.getOrPut(appState) { mutableMapOf() }
        val key = accountRef to runtimeGeneration
        entries[key] = (entries[key] ?: CachedRelaySession()).copy(lists = lists)
    }
}

/** Returns the cached relay health for [accountRef] and [runtimeGeneration], or null if not yet loaded. */
internal fun cachedAccountRelayHealth(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): AccountRelayHealthFfi? {
    if (accountRef == null) return null
    return synchronized(relaySessionCacheLock) {
        relaySessionCache[appState]?.get(accountRef to runtimeGeneration)?.health
    }
}

/** Stores [health] for [accountRef] and [runtimeGeneration] so drill-down routes render status on the first frame. */
internal fun cacheAccountRelayHealth(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
    health: AccountRelayHealthFfi,
) {
    if (accountRef == null) return
    synchronized(relaySessionCacheLock) {
        val entries = relaySessionCache.getOrPut(appState) { mutableMapOf() }
        val key = accountRef to runtimeGeneration
        entries[key] = (entries[key] ?: CachedRelaySession()).copy(health = health)
    }
}

/**
 * MDK's relay health for one account while Relays shows it: a status per relay and warnings about the inbox list.
 * [read] is MDK's local answer and never dials; [inboxCheck] asks the inbox relays and returns the answer after it.
 */
@Stable
internal class AccountRelayHealthState(
    val account: String,
    private val read: suspend () -> AccountRelayHealthFfi,
    private val inboxCheck: suspend () -> AccountRelayHealthFfi,
    initialHealth: AccountRelayHealthFfi? = null,
    private val onHealthUpdated: (AccountRelayHealthFfi) -> Unit = {},
) {
    var health by mutableStateOf(initialHealth)
        private set
    private var requested by mutableStateOf(false)
    var checkFailed by mutableStateOf(false)
        private set

    // Advances on every read and every check answer, so a read that resumes after a newer answer drops its own.
    private var answer = 0L
    private var activeRefresh: CompletableDeferred<Unit>? = null

    /** A check this screen asked for is waiting, or MDK reports one running on some relay. */
    val checking: Boolean get() = requested || backgroundChecking

    /** MDK reports a check running that this screen did not ask for, such as the worker's automatic one. */
    val backgroundChecking: Boolean get() = !requested && health?.rows?.any { it.checking } == true

    /**
     * Re-reads MDK's answer; a failed read keeps the last one, and a newer read or check answer wins.
     * When [forceNew] is false and another read is already in flight, this call joins it instead of issuing a
     * duplicate simultaneous FFI read.
     */
    suspend fun refresh(forceNew: Boolean = true) {
        if (!forceNew) {
            activeRefresh?.let { inFlight ->
                inFlight.await()
                return
            }
        }
        val gate = CompletableDeferred<Unit>()
        activeRefresh = gate
        val started = ++answer
        try {
            runCatchingCancellable { read() }.onSuccess {
                if (answer == started) {
                    health = it
                    onHealthUpdated(it)
                }
            }
        } finally {
            if (activeRefresh === gate) activeRefresh = null
            gate.complete(Unit)
        }
    }

    /** Re-reads when MDK says this account's relay health changed. */
    suspend fun onEvent(event: MarmotEventFfi) {
        if (event is MarmotEventFfi.RelayHealthChanged && event.accountLabel == account) refresh(forceNew = true)
    }

    /**
     * Re-reads once for the stream's opening snapshot, then after each later snapshot from [next] until the stream
     * ends. Connection changes reach MDK's liveness stream, not its health events, and the health read carries each
     * relay's current liveness. A relay that connected after the last read but before the stream opened shows up
     * only in that opening snapshot, which [next] may not deliver.
     */
    suspend fun followLiveness(next: suspend () -> List<RelayLivenessFfi>?) {
        refresh(forceNew = false)
        while (next() != null) refresh(forceNew = true)
    }

    /**
     * Re-reads every [pollMs] while a check this screen did not start is running. A check whose verdict matches the
     * last one ends without a health event, so without this the rows would keep saying they are checking.
     */
    suspend fun settleBackgroundCheck(pollMs: Long = BACKGROUND_CHECK_POLL_MS) {
        while (backgroundChecking) {
            delay(pollMs)
            refresh(forceNew = true)
        }
    }

    /**
     * Checks the inbox relays once. A check MDK is already running is not a failure: its answer arrives as a change
     * event, and the rows say they are checking meanwhile. A successful answer is read again, because it drops any
     * read already in flight, and that read may carry a connection that changed while the check ran.
     */
    suspend fun check() {
        if (checking) return
        requested = true
        checkFailed = false
        try {
            runCatchingCancellable { inboxCheck() }
                .onSuccess {
                    answer++
                    health = it
                    onHealthUpdated(it)
                    refresh(forceNew = true)
                }.onFailure { error ->
                    checkFailed = error !is MarmotKitException.RelayCheckRunning
                    refresh(forceNew = true)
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
    val runtimeGeneration = appState.runtimeGeneration
    val holder =
        remember(account, runtimeGeneration) {
            account?.let { ref ->
                AccountRelayHealthState(
                    account = ref,
                    read = { appState.marmotIo { accountRelayHealth(ref) } },
                    inboxCheck = { appState.marmotIo { checkAccountRelays(ref) } },
                    initialHealth = cachedAccountRelayHealth(appState, ref, runtimeGeneration),
                    onHealthUpdated = { cacheAccountRelayHealth(appState, ref, runtimeGeneration, it) },
                )
            }
        }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(holder, lifecycle) {
        val state = holder ?: return@LaunchedEffect
        appState.followEventsWhileStarted(lifecycle) { nextEvent ->
            state.refresh(forceNew = false)
            while (nextEvent != null) state.onEvent(nextEvent() ?: break)
        }
    }
    LaunchedEffect(holder, lifecycle) {
        val state = holder ?: return@LaunchedEffect
        appState.followRelayLivenessWhileStarted(state.account, lifecycle, state::followLiveness)
    }
    val backgroundChecking = holder?.backgroundChecking == true
    LaunchedEffect(holder, lifecycle, backgroundChecking) {
        if (backgroundChecking) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { holder?.settleBackgroundCheck() }
    }
    val previousLists = remember(holder) { arrayOf(lists) }
    LaunchedEffect(holder, lists) {
        val prior = previousLists[0]
        previousLists[0] = lists
        if (lists != null && lists != prior) {
            holder?.refresh(forceNew = prior != null)
        }
    }
    return holder
}

/**
 * Hands [follow] the next-snapshot read of [account]'s relay liveness stream while [lifecycle] is started, and opens
 * the stream again after it ends or fails to open. The subscription is always released off the main thread.
 */
private suspend fun WhiteNoiseAppState.followRelayLivenessWhileStarted(
    account: String,
    lifecycle: Lifecycle,
    follow: suspend (next: suspend () -> List<RelayLivenessFfi>?) -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            // Kept inside the IO block, so a stop that lands while the open returns still releases it below.
            var subscription: RelayLivenessSubscription? = null
            try {
                runCatchingCancellable { marmotIo { subscription = subscribeRelayLiveness(account) } }
                subscription?.let { opened ->
                    runCatchingCancellable { follow { withContext(Dispatchers.IO) { opened.next() } } }
                }
            } finally {
                subscription?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { it.destroy() } } }
            }
            delay(LIVENESS_RETRY_MS)
        }
    }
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
