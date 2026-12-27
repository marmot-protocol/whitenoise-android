@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayLivenessFfi
import dev.ipf.marmotkit.RelayLivenessSubscription
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canonicalRelayForHealth
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/** How often Relays re-reads health while a check it did not start is running; that check may end without an event. */
private const val BACKGROUND_CHECK_POLL_MS = 2_000L

/** How long Relays waits before reopening a liveness stream that ended or failed to open. */
private const val LIVENESS_RETRY_MS = 2_000L

private val sharedRelayWarningMutations =
    WeakHashMap<WhiteNoiseAppState, MutableMap<String, Mutex>>()

/**
 * Returns the queue that runs one account label's warning dismissals and restores in tap order, shared across Relays
 * remounts in [appState].
 */
private fun relayWarningMutations(
    appState: WhiteNoiseAppState,
    account: String,
): Mutex =
    synchronized(sharedRelayWarningMutations) {
        sharedRelayWarningMutations
            .getOrPut(appState) { mutableMapOf() }
            .getOrPut(account) { Mutex() }
    }

/**
 * MDK's relay health for one account while Relays shows it: a status per relay and warnings about the inbox list.
 * [read] is MDK's local answer and never dials; [inboxCheck] asks the inbox relays and returns the answer after it.
 * [dismissWarning] and [restoreWarnings] change which warnings MDK reports as dismissed and return its new answer.
 */
@Stable
internal class AccountRelayHealthState(
    val account: String,
    private val read: suspend () -> AccountRelayHealthFfi,
    private val inboxCheck: suspend () -> AccountRelayHealthFfi,
    private val dismissWarning: suspend (AccountRelayWarningFfi) -> AccountRelayHealthFfi = { read() },
    private val restoreWarnings: suspend () -> AccountRelayHealthFfi = { read() },
    private val warningMutations: Mutex = Mutex(),
) {
    var health by mutableStateOf<AccountRelayHealthFfi?>(null)
        private set
    private var initialReadSettled by mutableStateOf(false)
    private var requested by mutableStateOf(false)
    var checkFailed by mutableStateOf(false)
        private set

    // Advances on every read and every check answer, so a read that resumes after a newer answer drops its own.
    private var answer = 0L
    private var activeRefresh: CompletableDeferred<Unit>? = null

    /** True once an initial health read has succeeded or failed, or health was populated by another action. */
    val settled: Boolean get() = health != null || initialReadSettled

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
            runCatchingCancellable { read() }
                .onSuccess { if (answer == started) health = it }
                .also { if (answer == started) initialReadSettled = true }
        } finally {
            if (activeRefresh === gate) activeRefresh = null
            gate.complete(Unit)
        }
    }

    /**
     * Dismisses [warning] in MDK, which keeps it dismissed until its snooze ends, its severity rises or its relays
     * change. A refused or stale dismissal re-reads, so the screen shows what MDK reports now.
     */
    suspend fun dismiss(warning: AccountRelayWarningFfi) = answerWith { dismissWarning(warning) }

    /** Brings back every warning dismissed for this account; a failure re-reads what MDK reports now. */
    suspend fun restoreDismissed() = answerWith { restoreWarnings() }

    /**
     * Shows the health [call] returns over any read still in flight; a failed call re-reads instead. Calls run one at a
     * time per account across Relays remounts, so a slow earlier answer cannot replace a newer one.
     */
    private suspend fun answerWith(call: suspend () -> AccountRelayHealthFfi) =
        warningMutations.withLock {
            runCatchingCancellable { call() }
                .onSuccess {
                    answer++
                    health = it
                }.onFailure { refresh(forceNew = true) }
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
                    refresh(forceNew = true)
                }.onFailure { error ->
                    checkFailed = error !is MarmotKitException.RelayCheckRunning
                    refresh(forceNew = true)
                }
        } finally {
            requested = false
        }
    }

    /** Checks the inbox relays after their list changed. A check still running covers the old one, so it ends first. */
    suspend fun checkAgain() {
        snapshotFlow { checking }.first { !it }
        check()
    }
}

/**
 * What the Relays list renders from this state and what [repair] can do about the warnings; null until MDK's first
 * answer. The check only informs this page, so it runs on the page's [scope]. Dismissing and restoring warnings run on
 * [mutations], which outlives the page: they wait for each other, and leaving must not drop one still waiting.
 */
internal fun AccountRelayHealthState.view(
    scope: CoroutineScope,
    mutations: CoroutineScope,
    repair: RelayRepairState?,
): RelayHealthView? =
    health?.let { health ->
        RelayHealthView(
            health = health,
            checking = checking,
            checkFailed = checkFailed,
            onCheck = { scope.launch { check() } },
            repair = repair?.proposal?.mode,
            repairHeldBack = repair?.heldBack == true,
            onFixSetup = { repair?.open() },
            onDismissWarning = { warning -> mutations.launch { dismiss(warning) } },
            onRestoreWarnings = { mutations.launch { restoreDismissed() } },
        )
    }

/** Who asked for a warning change. Labels can be reused after sign-out, so the identity and runtime count too. */
private data class RelayWarningOwner(
    val label: String,
    val accountIdHex: String?,
    val runtime: MarmotInterface?,
)

/**
 * Runs a queued warning change only while [owner]'s identity is still signed in under its label on its runtime.
 * Wiping another account does not stop it. A refusal fails like a refused write, so the screen re-reads.
 */
private suspend fun <T> WhiteNoiseAppState.relayWarningWrite(
    owner: RelayWarningOwner,
    write: suspend MarmotInterface.() -> T,
): T =
    marmotIo {
        val stillOwns =
            this === owner.runtime &&
                accounts.any {
                    it.label == owner.label && it.accountIdHex == owner.accountIdHex && it.isSignedInSigningAccount()
                }
        check(stillOwns) { "Relay warning owner changed" }
        write()
    }

/**
 * The active account's relay health, made anew for each account or runtime. Reads native state and follows its
 * change events while started. This observer never checks relays over the network.
 */
@Composable
internal fun rememberRelayHealthEvents(
    appState: WhiteNoiseAppState,
    account: String?,
): AccountRelayHealthState? {
    val runtime = appState.marmotOrNull()
    val identity = appState.accounts.firstOrNull { it.label == account }?.accountIdHex
    val holder =
        remember(appState, account, appState.runtimeGeneration, identity, runtime) {
            account?.let { ref ->
                val owner = RelayWarningOwner(ref, identity, runtime)
                AccountRelayHealthState(
                    account = ref,
                    read = { appState.marmotIo { accountRelayHealth(ref) } },
                    inboxCheck = { appState.marmotIo { checkAccountRelays(ref) } },
                    dismissWarning = { warning ->
                        appState.relayWarningWrite(owner) {
                            dismissRelayWarning(ref, warning.kind, warning.affectedRelaysFingerprint)
                        }
                    },
                    restoreWarnings = { appState.relayWarningWrite(owner) { clearDismissedRelayWarnings(ref) } },
                    warningMutations = relayWarningMutations(appState, ref),
                )
            }
        }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(holder, lifecycle) {
        val state = holder ?: return@LaunchedEffect
        appState.followEventsWhileStarted(
            lifecycle,
            matches = { it is MarmotEventFfi.RelayHealthChanged && it.accountLabel == state.account },
        ) { nextEvent ->
            state.refresh(forceNew = false)
            while (nextEvent != null) state.onEvent(nextEvent() ?: break)
        }
    }
    return holder
}

/** Adds row liveness, check progress and list-edit updates for the full Relays screen. */
@Composable
internal fun rememberAccountRelayHealth(
    appState: WhiteNoiseAppState,
    account: String?,
    lists: AccountRelayListsFfi?,
): AccountRelayHealthState? {
    val holder = rememberRelayHealthEvents(appState, account)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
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
internal suspend fun WhiteNoiseAppState.followRelayLivenessWhileStarted(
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

/**
 * What the Relays list renders from MDK's health, and what its warnings and check do. [repair] is whether MDK can fix
 * the warnings itself, and null while it has not said so or [repairHeldBack] says why it isn't offered.
 */
internal data class RelayHealthView(
    val health: AccountRelayHealthFfi,
    val checking: Boolean = false,
    val checkFailed: Boolean = false,
    val onCheck: () -> Unit = {},
    val repair: RelayRepairModeFfi? = null,
    val repairHeldBack: Boolean = false,
    val onFixSetup: () -> Unit = {},
    val onDismissWarning: (AccountRelayWarningFfi) -> Unit = {},
    val onRestoreWarnings: () -> Unit = {},
)

/** MDK's row for [url], matched on the canonical address so a differently spelled list entry still finds it. */
internal fun AccountRelayHealthFfi.rowFor(url: String): RelayHealthRowFfi? {
    val canonical = canonicalRelayForHealth(url)
    return rows.firstOrNull { it.url == url }
        ?: canonical?.let { rows.firstOrNull { row -> canonicalRelayForHealth(row.url) == it } }
}
