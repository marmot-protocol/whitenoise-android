package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.work.WorkManager
import androidx.work.await
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.appStateDebug
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import dev.ipf.whitenoise.android.ui.onboarding.setup.resolveSetupEligibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.TimeUnit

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

    // Guarded by scheduling so a failed removal can be retried after preferences changed in memory.
    private val pendingRetirements = mutableSetOf<String>()

    /** Shares one discovery and readiness projection between the Worker and all screens for this account. */
    fun forAccount(accountRef: String): FriendsOnMarmotDiscovery? {
        val runtime = runtime ?: return null
        if (runtime !== appState.marmotOrNull()) return null
        val account = appState.authoritativeAccounts.value?.firstOrNull { it.label == accountRef } ?: return null
        val key = AccountKey(accountRef, account.accountIdHex)
        if (!current(key)) return null
        return accounts
            .getOrPut(key) {
                val reader = AppStateFollowAvailabilityReader(appState, accountRef, runtime, account.accountIdHex)
                AccountDiscovery(
                    reader = reader,
                    discovery =
                        FriendsOnMarmotDiscovery(
                            reader = reader,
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
        runtime != null &&
            runtime === appState.marmotOrNull() &&
            setupEligibility(key) == true

    /** Setup readiness and linked-account ownership are independent. */
    private fun AccountSummaryFfi.isLinkedSigningAccount() = !unlinked && isSignedInSigningAccount()

    /** Explicit retirement blocks admission while the account is still visible. */
    private fun teardownBlocks(key: AccountKey): Boolean {
        val suppression = appState.accountSession.teardownSuppression
        return key in retiring || suppression.isSuppressed(key.label)
    }

    /** A null cached setup result is an unresolved read for an otherwise admissible account. */
    private fun setupEligibility(key: AccountKey): Boolean? {
        val account =
            appState.authoritativeAccounts.value?.firstOrNull { it.label == key.label && it.accountIdHex == key.id }
                ?: return false
        if (!account.isLinkedSigningAccount() || teardownBlocks(key)) return false
        return appState.accountSetup.eligibilityState.setupEligibility(account)
    }

    /** Also fences a screen callback whose discovery instance has been replaced. */
    private fun current(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
    ): Boolean = accounts[key]?.discovery === discovery && current(key)

    /** Rejoins pending work and renews a completed check if its cached rows need checking again. */
    private fun request(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        retry: Boolean,
    ) {
        appState.mutationsScope.launch {
            val renewable = if (retry) null else renewableCompletedRequest(key, discovery)
            scheduling.withLock {
                if (!current(key, discovery)) return@withLock
                runCatchingException {
                    val saved = requests.read(key.scope)
                    if (!current(key, discovery)) return@withLock
                    val request =
                        when {
                            saved == null -> FriendsOnMarmotRequest.new()
                            saved.pendingToken != null -> saved
                            retry || saved == renewable -> FriendsOnMarmotRequest.new()
                            else -> saved
                        }
                    // A failed commit may leave only the in-memory preference updated. Recommit before enqueueing.
                    if (request.pendingToken != null) requests.write(key.scope, request)
                    if (!current(key, discovery)) return@withLock
                    discovery.restore(request)
                    if (request.pendingToken != null) {
                        FriendsOnMarmotWorker.enqueue(workManager(), key.scope, request.token)
                    }
                }.onFailure {
                    if (current(key, discovery)) discovery.showRequestFailure()
                }
            }
        }
    }

    /** Reads cached pages without holding the scheduler lock. The caller must recheck the returned receipt. */
    private suspend fun renewableCompletedRequest(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
    ): FriendsOnMarmotRequest? {
        if (!current(key, discovery)) return null
        // The serialized admission read below will publish a storage failure if it persists.
        val saved = runCatchingException { requests.read(key.scope) }.getOrNull()
        if (saved?.phase != FriendsOnMarmotRequestPhase.Done || !current(key, discovery)) return null
        val reader = accounts.getValue(key).reader
        val needsCheck =
            runCatchingException {
                withContext(Dispatchers.Default) {
                    val now = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())
                    val rows = reader.pageAll()
                    val expired =
                        rows.any { row ->
                            row.state == FollowAvailabilityStateFfi.UNKNOWN &&
                                row.checkedAt != null &&
                                row.hasExpiredAnswerAt(now.toULong())
                        }
                    if (expired) return@withContext true
                    val previous = saved.unansweredFingerprint ?: return@withContext false
                    val summary =
                        summarizeFollowAvailability(
                            rows,
                            saved.startedAt,
                            retainExpiredNegativesAtSec = now,
                            captureUnanswered = true,
                        )
                    summary.needsCheck > 0 && summary.unansweredFingerprint != previous
                }
            }.getOrDefault(false)
        return saved.takeIf { needsCheck }
    }

    /** Revalidates the installed account and serializes its Worker attempts after a cold or warm bootstrap. */
    suspend fun continueWork(
        scopeKey: String,
        token: String,
    ): FriendsOnMarmotWorkResult {
        // A bounded bootstrap wait can end while native start still runs; the receipt waits for its result.
        if (!appState.nativeStart.isFinished()) return FriendsOnMarmotWorkResult.Retry
        reconcile(recoverPending = false)
        val summaries = appState.authoritativeAccounts.value
        if (summaries == null || appState.marmotOrNull() == null) {
            return retryRecovery(scopeKey, token) {
                appState.marmotOrNull() == null || appState.authoritativeAccounts.value == null
            }
        }
        val account = summaries.firstOrNull { AccountKey(it.label, it.accountIdHex).scope == scopeKey }
        return if (account == null || !account.isLinkedSigningAccount()) {
            finishUnadmittedWork(scopeKey, token)
        } else {
            val key = AccountKey(account.label, account.accountIdHex)
            val setupResult = if (setupEligibility(key) == null) recoverSetupForWork(key, account, token) else null
            setupResult ?: run {
                val discovery = forAccount(key.label)
                val owned = accounts[key]?.takeIf { it.discovery === discovery }
                if (owned == null) {
                    finishUnadmittedWork(scopeKey, token)
                } else {
                    owned.execution.withLock { execute(key, owned.discovery, token) }
                }
            }
        }
    }

    /** Retries an unresolved setup read only while the same receipt, runtime and roster own the work. */
    private suspend fun recoverSetupForWork(
        key: AccountKey,
        account: AccountSummaryFfi,
        token: String,
    ): FriendsOnMarmotWorkResult? {
        val owner = appState.captureHostPerformanceRuntimeOwner() ?: return FriendsOnMarmotWorkResult.Retry
        val summaries = appState.authoritativeAccounts.value ?: return FriendsOnMarmotWorkResult.Retry
        val generation = appState.accountListLifetime.capture()
        val currentOwner = {
            appState.ownsHostPerformanceRuntimeOwner(owner) &&
                appState.accountListLifetime.isCurrent(generation) &&
                appState.authoritativeAccounts.value === summaries &&
                !teardownBlocks(key)
        }
        val saved = scheduling.withLock { requests.read(key.scope) }
        if (saved?.pendingToken != token) return FriendsOnMarmotWorkResult.Finished
        if (!currentOwner()) return FriendsOnMarmotWorkResult.Retry
        if (setupEligibility(key) != null) return null
        val setupEpoch = appState.accountSetup.eligibilityState.invalidationEpoch
        val resolved = appState.accountSetup.resolveSetupEligibility(account, stillCurrent = currentOwner)
        if (!currentOwner()) return FriendsOnMarmotWorkResult.Retry
        if (resolved != null) return null
        return retryRecovery(key.scope, token) {
            currentOwner() &&
                setupEligibility(key) == null &&
                appState.accountSetup.eligibilityState.invalidationEpoch == setupEpoch
        }
    }

    /** Keeps an exact pending token while its linked account waits for setup or a fresh inventory. */
    private suspend fun finishUnadmittedWork(
        scopeKey: String,
        token: String,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            if (requests.read(scopeKey)?.pendingToken != token) return@withLock FriendsOnMarmotWorkResult.Finished
            finishUnadmittedWork(scopeKey)
        }

    /** Called under scheduling after verifying the exact pending token. */
    private suspend fun finishUnadmittedWork(scopeKey: String): FriendsOnMarmotWorkResult {
        val linked =
            appState.authoritativeAccounts.value?.any {
                it.isLinkedSigningAccount() && AccountKey(it.label, it.accountIdHex).scope == scopeKey
            }
        if (linked != false || runtime == null || runtime !== appState.marmotOrNull()) {
            return FriendsOnMarmotWorkResult.Retry
        }
        requests.write(scopeKey, null)
        return FriendsOnMarmotWorkResult.Finished
    }

    /** Bounds connected runtime and setup read failures for this token. */
    private suspend fun retryRecovery(
        scopeKey: String,
        token: String,
        stillFailed: () -> Boolean,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            val saved = requests.read(scopeKey)
            if (saved?.pendingToken != token) return@withLock FriendsOnMarmotWorkResult.Finished
            if (!stillFailed() || !appState.network.hasActiveNetwork()) return@withLock FriendsOnMarmotWorkResult.Retry
            if (saved.recoveryFailures >= MAX_RECOVERY_RETRIES) {
                val failed = saved.copy(phase = FriendsOnMarmotRequestPhase.Failed, recoveryFailures = 0)
                requests.write(scopeKey, failed, restoreOnFailure = saved)
                return@withLock FriendsOnMarmotWorkResult.Finished
            }
            val retrying = saved.copy(recoveryFailures = saved.recoveryFailures + 1)
            requests.write(scopeKey, retrying, restoreOnFailure = saved)
            FriendsOnMarmotWorkResult.Retry
        }

    /** Marks a live request running before its first native call so later attempts reuse its original start time. */
    private suspend fun execute(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        token: String,
    ): FriendsOnMarmotWorkResult {
        val request =
            scheduling.withLock {
                val saved = requests.read(key.scope)
                if (saved?.pendingToken != token) return FriendsOnMarmotWorkResult.Finished
                if (!current(key, discovery)) return finishUnadmittedWork(key.scope)
                if (!appState.network.hasActiveNetwork()) {
                    discovery.restore(saved)
                    return FriendsOnMarmotWorkResult.Retry
                }
                // Preserve first-run admission if the commit fails after exposing Running in memory.
                val running = saved.copy(phase = FriendsOnMarmotRequestPhase.Running, recoveryFailures = 0)
                requests.write(key.scope, running, restoreOnFailure = saved)
                saved
            }
        val resuming = request.phase == FriendsOnMarmotRequestPhase.Running
        val outcome = discovery.runScheduled(request.startedAt, resuming)
        return finishWork(key, discovery, token, outcome)
    }

    /** Publishes or retries the outcome only while the same request and account still own the check. */
    private suspend fun finishWork(
        key: AccountKey,
        discovery: FriendsOnMarmotDiscovery,
        token: String,
        outcome: FriendsOnMarmotVisitOutcome,
    ): FriendsOnMarmotWorkResult =
        scheduling.withLock {
            val saved = requests.read(key.scope)
            if (saved?.pendingToken != token) return@withLock FriendsOnMarmotWorkResult.Finished
            if (!current(key, discovery)) return@withLock finishUnadmittedWork(key.scope)
            val terminal =
                when {
                    outcome.phase == FriendsOnMarmotPhase.Done -> FriendsOnMarmotRequestPhase.Done
                    outcome.phase == FriendsOnMarmotPhase.Failed && appState.network.hasActiveNetwork() ->
                        FriendsOnMarmotRequestPhase.Failed
                    else -> {
                        discovery.restore(saved)
                        return@withLock FriendsOnMarmotWorkResult.Retry
                    }
                }
            val completed = saved.copy(phase = terminal, unansweredFingerprint = outcome.unansweredFingerprint)
            runCatchingException { requests.write(key.scope, completed, restoreOnFailure = saved) }
                .onFailure { discovery.restore(saved) }
                .getOrThrow()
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

    /**
     * Drops the discoveries of a runtime that failed to start. Its accounts stay linked, so their saved receipts and
     * scheduled Workers wait for the next runtime.
     */
    fun detachRuntime() {
        runtime = null
        accounts.values.forEach { it.discovery.retire() }
        accounts.clear()
    }

    /** Retires old runtime discoveries and receipts whose accounts have left the authoritative linked inventory. */
    suspend fun reconcile(recoverPending: Boolean = true) {
        val currentRuntime = appState.marmotOrNull()
        val replacing = runtime != null && runtime !== currentRuntime
        runtime = currentRuntime
        if (replacing) {
            val known = appState.accounts.map { AccountKey(it.label, it.accountIdHex) }
            val stale = (accounts.keys + known).toSet()
            retire(stale)
            return
        }
        if (currentRuntime != null) {
            // Account callbacks can run before a read publishes authority or a mutation advances its generation.
            yield()
            val summaries = appState.authoritativeAccounts.value ?: return
            val generation = appState.accountListLifetime.capture()
            val linked =
                summaries
                    .filter { it.isLinkedSigningAccount() }
                    .mapTo(mutableSetOf()) { AccountKey(it.label, it.accountIdHex) }
            val stale = accounts.keys.filter { it !in linked || teardownBlocks(it) }.toSet()
            accounts.toList().forEach { (key, owned) ->
                if (key !in stale && setupEligibility(key) == false) owned.discovery.deferForSetup()
            }
            val retainedScopes = linked.mapTo(mutableSetOf(), AccountKey::scope)
            val inventoryIsCurrent = {
                appState.marmotOrNull() === currentRuntime &&
                    appState.authoritativeAccounts.value === summaries &&
                    appState.accountListLifetime.isCurrent(generation)
            }
            retire(stale, retainedScopes, inventoryIsCurrent)
            if (recoverPending && linked.isNotEmpty()) recoverPendingRequests(linked, inventoryIsCurrent)
        }
    }

    /** Recreates missing work after a process stops between saving the receipt and scheduling its Worker. */
    private suspend fun recoverPendingRequests(
        linked: Set<AccountKey>,
        inventoryIsCurrent: () -> Boolean,
    ) = scheduling.withLock {
        for (key in linked) {
            if (!inventoryIsCurrent()) break
            runCatchingException {
                if (teardownBlocks(key)) return@runCatchingException
                val receipt = requests.read(key.scope) ?: return@runCatchingException
                val token = receipt.pendingToken ?: return@runCatchingException
                val manager = workManager()
                val name = FriendsOnMarmotWorker.workName(key.scope, token)
                val scheduled = manager.getWorkInfosForUniqueWorkFlow(name).first().any { !it.state.isFinished }
                if (scheduled || !inventoryIsCurrent() || teardownBlocks(key)) return@runCatchingException
                requests.write(key.scope, receipt)
                if (inventoryIsCurrent() && !teardownBlocks(key)) {
                    FriendsOnMarmotWorker.enqueue(manager, key.scope, token)
                }
            }.onFailure { appStateDebug { "follow availability pending work recovery failed" } }
        }
    }

    /** Fences retired discoveries before waiting for scoped storage, scheduler and native cleanup. */
    private suspend fun retire(
        keys: Set<AccountKey>,
        retainedScopes: Set<String>? = null,
        retirementIsCurrent: () -> Boolean = { true },
    ) {
        if (!retirementIsCurrent() || (keys.isEmpty() && retainedScopes == null)) return
        val newlyRetiring = keys.filter(retiring::add)
        val retired =
            newlyRetiring.associateWith { accounts.remove(it)?.discovery?.also(FriendsOnMarmotDiscovery::retire) }
        try {
            scheduling.withLock {
                val targeted = keys.mapTo(mutableSetOf(), AccountKey::scope)
                val scopes = if (retainedScopes == null) targeted else staleScopes(targeted, retainedScopes)
                for (scope in scopes) {
                    if (!retirementIsCurrent()) break
                    retireScope(scope, retirementIsCurrent)
                }
                retired.values.forEach { it?.awaitCleanup() }
            }
        } finally {
            retiring.removeAll(newlyRetiring.toSet())
        }
    }

    /** A failed inventory read still permits retirement of confirmed removed identities. */
    private suspend fun staleScopes(
        targeted: Set<String>,
        retainedScopes: Set<String>,
    ): Set<String> {
        val stored =
            runCatchingException { requests.scopeKeys() }
                .onFailure { appStateDebug { "follow availability receipt inventory read failed" } }
                .getOrDefault(emptySet())
        return (targeted + stored + pendingRetirements) - retainedScopes
    }

    /** A failed preference commit may already have removed the receipt from memory. Retry that scope explicitly. */
    private suspend fun retireScope(
        scope: String,
        retirementIsCurrent: () -> Boolean,
    ) {
        pendingRetirements.add(scope)
        val removed =
            runCatchingException { requests.write(scope, null) }
                .onFailure { appStateDebug { "follow availability receipt removal failed" } }
                .isSuccess
        if (!retirementIsCurrent()) return
        // The retired account cannot admit replacement work while the scheduling lock is held.
        val cancelled =
            runCatchingException { workManager().cancelAllWorkByTag(FriendsOnMarmotWorker.workTag(scope)).await() }
                .onFailure { appStateDebug { "follow availability work cancellation failed" } }
                .isSuccess
        if (removed && cancelled) pendingRetirements.remove(scope)
    }

    private fun workManager() = WorkManager.getInstance(appState.appContext)

    private class AccountDiscovery(
        val reader: FollowAvailabilityReader,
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

private const val MAX_RECOVERY_RETRIES = 4
