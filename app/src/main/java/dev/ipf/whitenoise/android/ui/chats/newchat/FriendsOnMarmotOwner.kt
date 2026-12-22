package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.work.WorkManager
import androidx.work.await
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.maintenanceAccountRefs
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owns per-account discovery and ready badges for the lifetime of the app runtime. Main thread only. */
@Suppress("TooManyFunctions") // Scheduling, publication and teardown share the same account fences and locks.
internal class FriendsOnMarmotOwner(
    private val appState: WhiteNoiseAppState,
) {
    private var runtime by mutableStateOf(appState.marmotOrNull(), referentialEqualityPolicy())
    private val accounts = mutableMapOf<AccountKey, AccountDiscovery>()
    private val retiring = mutableSetOf<AccountKey>()
    private val requests = FriendsOnMarmotRequests(appState.appContext)
    private val scheduling = Mutex()

    /** Shares one discovery and readiness projection between the Worker and all screens for this account. */
    fun forAccount(accountRef: String): FriendsOnMarmotDiscovery? {
        val runtime = runtime ?: return null
        if (runtime !== appState.marmotOrNull()) return null
        val account = appState.accounts.firstOrNull { it.label == accountRef } ?: return null
        if (account.unlinked || accountRef !in appState.maintenanceAccountRefs(listOf(account))) return null
        val key = AccountKey(accountRef, account.accountIdHex)
        if (key in retiring) return null
        return accounts
            .getOrPut(key) {
                AccountDiscovery(
                    FriendsOnMarmotDiscovery(
                        reader =
                            AppStateFollowAvailabilityReader(
                                appState,
                                accountRef,
                                runtime,
                                expectedAccountId = account.accountIdHex,
                            ),
                        scope = appState.mutationsScope,
                        cleanup = FollowAvailabilityCleanup(appState.mutationsScope, accountRef),
                        readyPeople =
                            ReadyPeopleSource(accountRef, account.accountIdHex) { appState.relationshipRevision },
                        requestWork = { discovery, retry -> request(key, discovery, retry) },
                        currentAccount = { current(key) && appState.marmotOrNull() === runtime },
                    ),
                )
            }.discovery
    }

    /** Stale runtime, unread inventory and account teardown all prevent native admission and result publication. */
    private fun current(key: AccountKey): Boolean =
        key !in retiring &&
            runtime != null &&
            runtime === appState.marmotOrNull() &&
            appState.authoritativeAccounts.value.orEmpty().any { account ->
                account.label == key.label &&
                    account.accountIdHex == key.id &&
                    !account.unlinked &&
                    key.label in appState.maintenanceAccountRefs(listOf(account))
            }

    /** Also fences a screen callback whose discovery instance has been replaced. */
    private fun current(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
    ): Boolean = accounts[key]?.discovery === discovery && current(key)

    /** Reuses an authorized pending request and allocates a fresh token only for a first check or terminal retry. */
    @Suppress("TooGenericExceptionCaught") // A scheduler failure leaves a recovery receipt for the next explicit visit.
    private fun request(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        retry: Boolean,
    ) {
        appState.mutationsScope.launch {
            scheduling.withLock {
                if (!current(key, discovery)) return@withLock
                val saved = requests.read(key.scope)
                if (!current(key, discovery)) return@withLock
                val request =
                    when {
                        saved == null -> FriendsOnMarmotRequest.new()
                        saved.pendingToken != null || !retry -> saved
                        else -> FriendsOnMarmotRequest.new()
                    }
                if (request != saved) requests.write(key.scope, request)
                if (!current(key, discovery)) return@withLock
                discovery.restore(request)
                if (request.pendingToken != null) {
                    try {
                        FriendsOnMarmotWorker.enqueue(workManager(), key.scope, request.token)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the receipt on disk so reopening can retry scheduling the same request.
                        discovery.restore(request.copy(phase = FriendsOnMarmotRequestPhase.Failed))
                    }
                }
            }
        }
    }

    /** Revalidates the installed account and serializes its Worker attempts after a cold or warm bootstrap. */
    suspend fun continueWork(
        scopeKey: String,
        token: String,
        attempt: Int,
    ): FriendsOnMarmotWorkResult {
        reconcile()
        val summaries = appState.authoritativeAccounts.value
        if (summaries == null || appState.marmotOrNull() == null) {
            return retryBootstrap(scopeKey, token, attempt)
        }
        val key =
            summaries
                .map { AccountKey(it.label, it.accountIdHex) }
                .firstOrNull { it.scope == scopeKey }
        val discovery = key?.let { forAccount(it.label) }
        return if (key == null || discovery == null) {
            discardWork(scopeKey, token)
        } else {
            accounts.getValue(key).execution.withLock { execute(key, discovery, token, attempt) }
        }
    }

    /** Retires the old receipt only if no newer authorized request has replaced it. */
    private suspend fun discardWork(
        scopeKey: String,
        token: String,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            if (requests.read(scopeKey)?.pendingToken == token) requests.write(scopeKey, null)
            FriendsOnMarmotWorkResult.Finished
        }

    /** Keeps a matching request pending when the runtime or account inventory cannot yet be read. */
    private suspend fun retryBootstrap(
        scopeKey: String,
        token: String,
        attempt: Int,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            val saved = requests.read(scopeKey)
            if (saved?.pendingToken != token) return@withLock FriendsOnMarmotWorkResult.Finished
            retryUnavailable(scopeKey, saved, attempt)
        }

    /** Called with scheduling owned. An unread account inventory never proves that an account was removed. */
    private suspend fun retryUnavailable(
        scopeKey: String,
        saved: FriendsOnMarmotRequest,
        attempt: Int,
    ): FriendsOnMarmotWorkResult {
        if (attempt < MAX_RECOVERY_ATTEMPTS) return FriendsOnMarmotWorkResult.Retry
        requests.write(scopeKey, saved.copy(phase = FriendsOnMarmotRequestPhase.Failed))
        return FriendsOnMarmotWorkResult.Finished
    }

    /** Marks a live request running before its first native call so later attempts reuse its original start time. */
    private suspend fun execute(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        token: String,
        attempt: Int,
    ): FriendsOnMarmotWorkResult {
        val canAttempt = attempt < MAX_RECOVERY_ATTEMPTS
        val canRun = canAttempt && appState.network.hasActiveNetwork()
        val request =
            scheduling.withLock {
                val saved = requests.read(key.scope)
                if (saved?.pendingToken != token) return FriendsOnMarmotWorkResult.Finished
                if (appState.authoritativeAccounts.value == null) return retryUnavailable(key.scope, saved, attempt)
                if (!current(key, discovery)) return FriendsOnMarmotWorkResult.Finished
                if (canRun && saved.phase == FriendsOnMarmotRequestPhase.Queued) {
                    requests.write(key.scope, saved.copy(phase = FriendsOnMarmotRequestPhase.Running))
                }
                saved
            }
        val phase =
            when {
                canRun -> {
                    val resuming = request.phase == FriendsOnMarmotRequestPhase.Running
                    discovery.runScheduled(request.startedAt, resuming)
                }
                canAttempt -> FriendsOnMarmotPhase.Waiting
                else -> FriendsOnMarmotPhase.Failed
            }
        return finishWork(key, discovery, request, phase, attempt)
    }

    /** Publishes or retries the outcome only while the same request and account still own the check. */
    private suspend fun finishWork(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        request: FriendsOnMarmotRequest,
        phase: FriendsOnMarmotPhase,
        attempt: Int,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            val saved = requests.read(key.scope)
            if (saved?.pendingToken != request.token) return@withLock FriendsOnMarmotWorkResult.Finished
            if (appState.authoritativeAccounts.value == null) {
                return@withLock retryUnavailable(key.scope, saved, attempt)
            }
            if (!current(key, discovery)) return@withLock FriendsOnMarmotWorkResult.Finished
            val interrupted =
                phase == FriendsOnMarmotPhase.Failed &&
                    attempt < MAX_RECOVERY_ATTEMPTS &&
                    !appState.network.hasActiveNetwork()
            if (phase == FriendsOnMarmotPhase.Waiting || interrupted || phase == FriendsOnMarmotPhase.Idle) {
                discovery.restore(saved)
                return@withLock retryUnavailable(key.scope, saved, attempt)
            }
            val completed =
                request.copy(
                    phase =
                        if (phase == FriendsOnMarmotPhase.Done) {
                            FriendsOnMarmotRequestPhase.Done
                        } else {
                            FriendsOnMarmotRequestPhase.Failed
                        },
                )
            requests.write(key.scope, completed)
            discovery.restore(completed)
            FriendsOnMarmotWorkResult.Finished
        }

    /** Retires disk-only work as well as a visible discovery before sign-out or wipe proceeds. */
    suspend fun forget(accountRef: String) {
        val identities =
            appState.accounts
                .filter { it.label == accountRef }
                .map { AccountKey(it.label, it.accountIdHex) }
        retire((accounts.keys.filter { it.label == accountRef } + identities).toSet())
    }

    /** Retires everyone on runtime replacement. A wipe on the same runtime retires only that account. */
    suspend fun reconcile() {
        val currentRuntime = appState.marmotOrNull()
        if (runtime !== currentRuntime) {
            val replacing = runtime != null
            val known = if (replacing) appState.accounts.map { AccountKey(it.label, it.accountIdHex) } else emptyList()
            val stale = (accounts.keys + known).toSet()
            runtime = currentRuntime
            retire(stale)
            return
        }
        val summaries = appState.authoritativeAccounts.value ?: return
        val eligible = appState.maintenanceAccountRefs(summaries).toSet()
        val identities =
            summaries
                .filter { !it.unlinked && it.label in eligible }
                .associate { it.label to it.accountIdHex }
        retire(accounts.keys.filter { identities[it.label] != it.id }.toSet())
    }

    /** Removes authorization before cancelling the scheduler and waiting for native cleanup. */
    private suspend fun retire(keys: Set<AccountKey>) {
        val newlyRetiring = keys.filter(retiring::add)
        val retired =
            newlyRetiring.associateWith { accounts.remove(it)?.discovery?.also(FriendsOnMarmotDiscovery::retire) }
        try {
            scheduling.withLock {
                for (key in newlyRetiring) {
                    if (requests.read(key.scope) == null) continue
                    requests.write(key.scope, null)
                    workManager().cancelAllWorkByTag(FriendsOnMarmotWorker.workTag(key.scope)).await()
                }
                retired.values.forEach { it?.awaitCleanup() }
            }
        } finally {
            retiring.removeAll(newlyRetiring.toSet())
        }
    }

    private fun workManager() = WorkManager.getInstance(appState.appContext)

    private class AccountDiscovery(
        val discovery: FriendsOnMarmotDiscovery,
        val execution: Mutex = Mutex(),
    )

    private data class AccountKey(
        val label: String,
        val id: String,
    ) {
        val scope = sha256Hex("follow-availability\u0000$label\u0000$id")
    }
}

private const val MAX_RECOVERY_ATTEMPTS = 4
