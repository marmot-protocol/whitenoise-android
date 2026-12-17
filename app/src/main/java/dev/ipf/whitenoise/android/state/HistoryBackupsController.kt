package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/** One pending-words flow per MDK account at a time: begin, confirm and forget never interleave across screens. */
private val setupMutex = Mutex()

/**
 * Maximum consecutive stream ends or errors without a live update before [HistoryBackupsController.watchRestore]
 * stops while no restore is actively running.
 */
internal const val WATCH_RESTORE_MAX_RETRIES: Int = 6

/**
 * Drives one account's history backups through MDK. MDK owns eligibility, the words, publication and restore;
 * this controller sends what the user chose and shows what MDK answered. One action runs at a time; a second
 * tap while one runs is dropped. Without [access] (no eligible account or runtime) the status stays Loading.
 *
 * Recovery words live only in [state] while their setup flow is open. [close] forgets them here and in MDK, so the
 * owner calls it when the screen leaves composition.
 */
@Suppress("TooManyFunctions")
@Stable
internal class HistoryBackupsController(
    private val access: HistoryBackupsAccess?,
    private val scope: CoroutineScope,
    /** Outlives the screen so MDK still forgets unconfirmed words after the screen's own scope is cancelled. */
    private val cleanupScope: CoroutineScope = scope,
) : Closeable {
    private val mutableState = MutableStateFlow(HistoryBackupsState())
    val state: StateFlow<HistoryBackupsState> = mutableState.asStateFlow()

    private var actionJob: Job? = null
    private var watchJob: Job? = null
    private val restoreLock = Any()
    private var restoreVersion = 0L
    private val watchRetrySignal = Channel<Unit>(Channel.CONFLATED)
    private val watchResetGeneration = AtomicLong(0L)

    @Volatile
    private var closed = false

    /** Checks that the screen and its native owner are still active. */
    private fun current(): Boolean = !closed && access?.isCurrent() == true

    /** Checks that the owner is active and backups are not known to be unavailable in this build. */
    private fun watchAllowed(): Boolean = current() && mutableState.value.status != HistoryBackupStatus.Unavailable

    /** Current restore-state version; advances whenever restore state reconciles or resets. */
    private fun currentRestoreVersion(): Long = synchronized(restoreLock) { restoreVersion }

    /** Cancels an action once the account or runtime retires. */
    private fun requireCurrent() {
        if (!current()) throw CancellationException("History backups owner retired")
    }

    /**
     * Calls MDK for a current owner and drops a late answer. An [uninterruptible] call settles once admitted, even if
     * the screen leaves, so a setup command never strands MDK halfway.
     */
    private suspend fun <T> owned(
        uninterruptible: Boolean = false,
        call: suspend HistoryBackupsAccess.() -> T,
    ): T {
        requireCurrent()
        val access = checkNotNull(access)
        val result = if (uninterruptible) withContext(NonCancellable) { access.call() } else access.call()
        requireCurrent()
        return result
    }

    /**
     * Reloads backup settings and restore status for the current account, and re-arms or wakes restore watching
     * when backups are not unavailable.
     */
    fun refresh() =
        run(HistoryBackupAction.Refresh) {
            reloadSettings()
            if (mutableState.value.status != HistoryBackupStatus.Unavailable) {
                reloadRestoreStatus()
                armWatchRestore(wakeIfActive = true)
            }
        }

    /** Asks MDK for new words. Words already on screen are replaced; MDK forgets the old ones too. */
    fun beginSetup() =
        run(HistoryBackupAction.BeginSetup) { access ->
            val words =
                setupMutex.withLock {
                    requireCurrent()
                    try {
                        val made = withContext(NonCancellable) { access.beginWords() }
                        requireCurrent()
                        made
                    } finally {
                        // A screen that left never shows them; forget them before a replacement can begin.
                        if (!current() || !currentCoroutineContext().isActive) {
                            withContext(NonCancellable) { runCatchingCancellable { access.forgetWords() } }
                        }
                    }
                }
            mutableState.update {
                it.copy(setup = RecoveryWordsSetup(words.words, words.confirmPositions.map(UInt::toInt)))
            }
        }

    /** Drops the displayed words before opening confirmation. */
    fun continueToConfirm() = mutableState.update { it.copy(setup = it.setup?.confirming(), problem = null) }

    /** Sends the typed words in position order. A refusal keeps the setup so the user can try again. */
    fun confirm(answers: List<String>) =
        run(HistoryBackupAction.Confirm) {
            setupMutex.withLock { owned(uninterruptible = true) { confirmWords(answers.map(String::trim)) } }
            mutableState.update { it.copy(setup = null) }
            reloadSettings()
        }

    /** Leaves setup without changing current backups. Ignored while a confirmation is being sent. */
    fun cancelSetup() {
        if (mutableState.value.setup == null) return
        run(HistoryBackupAction.CancelSetup) {
            setupMutex.withLock { owned { forgetWords() } }
            mutableState.update { it.copy(setup = null) }
        }
    }

    /** Disables future backups and reloads the status. */
    fun turnOff() =
        run(HistoryBackupAction.TurnOff) {
            owned(uninterruptible = true) { turnOff() }
            reloadSettings()
        }

    /** Starts a history-only restore and re-arms or wakes restore watching. The words go straight to MDK. */
    fun beginRestore(words: String) {
        run(HistoryBackupAction.BeginRestore) {
            applyRestore(owned { beginRestore(words) }, mode = RestoreUpdateMode.BeginRestore)
            armWatchRestore(wakeIfActive = true)
        }
    }

    /** Cancels the visible restore by operation ID and refreshes its state. */
    fun cancelRestore() {
        val operation = mutableState.value.restore?.operation ?: return
        run(HistoryBackupAction.CancelRestore) {
            owned { cancelRestore(operation) }
            val expectedVersion = currentRestoreVersion()
            applyRestore(
                owned { restoreStatus() },
                mode = RestoreUpdateMode.PointInTimeRead,
                expectedVersion = expectedVersion,
            )
        }
    }

    /** Follows restore progress with bounded backoff until [close], unavailability, or retirement. */
    fun watchRestore() = armWatchRestore(wakeIfActive = false)

    /** Starts restore watching if inactive; when [wakeIfActive] is true, wakes backoff and renews retries. */
    private fun armWatchRestore(wakeIfActive: Boolean) {
        val access = access
        if (access == null || !watchAllowed()) return
        if (watchJob?.isActive == true) {
            if (wakeIfActive) {
                watchResetGeneration.incrementAndGet()
                watchRetrySignal.trySend(Unit)
            }
        } else {
            watchRetrySignal.tryReceive()
            watchJob = scope.launch { runWatchRestoreLoop(access) }
        }
    }

    /** Forgets unconfirmed words here and in MDK and stops observing. Restores keep running in MDK. */
    override fun close() {
        if (closed) return
        closed = true
        watchJob?.cancel()
        watchRetrySignal.close()
        val current = mutableState.value
        // beginSetup forgets words made for a retired owner itself; forgetting here could hit a newer setup.
        val pending = current.setup != null || current.running == HistoryBackupAction.Confirm
        mutableState.update { it.copy(setup = null) }
        val access = access
        if (pending && access != null) {
            // Enter the mutex queue before a replacement screen can begin setup. MDK keeps words only in memory and
            // forgets them when the runtime closes, so a failure here leaves nothing behind.
            cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runCatchingCancellable { setupMutex.withLock { access.forgetWords() } }
            }
        }
        // An admitted setup command still settles under NonCancellable and holds the lock the cleanup waits for.
        actionJob?.cancel()
    }

    /** Reads backup settings and maps refusal or read failure to a status row. */
    private suspend fun reloadSettings() {
        val status =
            runCatchingCancellable { owned { settings() } }.fold(
                onSuccess = {
                    if (it.enabled) HistoryBackupStatus.On(it.thisDeviceWrites) else HistoryBackupStatus.Off
                },
                onFailure = {
                    if (historyBackupProblem(it) == HistoryBackupProblem.Unavailable) {
                        HistoryBackupStatus.Unavailable
                    } else {
                        HistoryBackupStatus.LoadFailed
                    }
                },
            )
        mutableState.update { it.copy(status = status) }
        if (status == HistoryBackupStatus.Unavailable) watchJob?.cancel()
    }

    /** Reads the latest restore state, ignoring non-cancellation failures so settings reload still settles. */
    private suspend fun reloadRestoreStatus() {
        val expectedVersion = currentRestoreVersion()
        runCatchingCancellable { owned { restoreStatus() } }.onSuccess {
            applyRestore(it, mode = RestoreUpdateMode.PointInTimeRead, expectedVersion = expectedVersion)
        }
    }

    /**
     * Follows restore updates with bounded exponential backoff until [close], unavailability, or retirement.
     * While a restore is actively running, retries continue at the capped backoff so long worker reconnects never
     * strand progress; when idle or finished, retries stop after [WATCH_RESTORE_MAX_RETRIES] non-live attempts.
     */
    private suspend fun runWatchRestoreLoop(access: HistoryBackupsAccess) {
        var consecutiveFailures = 0
        var retryDelayMs = LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
        while (watchAllowed() && currentCoroutineContext().isActive) {
            val resetBeforeAttempt = watchResetGeneration.get()
            val outcome = observeRestoreOnce(access)
            if (outcome == WatchRestoreAttempt.Stop || !watchAllowed() || !currentCoroutineContext().isActive) return
            val resetDuringAttempt = watchResetGeneration.get() != resetBeforeAttempt
            if (outcome == WatchRestoreAttempt.LiveUpdate || resetDuringAttempt) {
                consecutiveFailures = 0
                retryDelayMs = LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
                if (resetDuringAttempt) {
                    watchRetrySignal.tryReceive()
                    continue
                }
            } else {
                consecutiveFailures += 1
                val restoreRunning = mutableState.value.restore?.running == true
                if (!restoreRunning && consecutiveFailures > WATCH_RESTORE_MAX_RETRIES) return
            }
            val woken = withTimeoutOrNull(retryDelayMs) { watchRetrySignal.receive() } != null
            if (woken) {
                consecutiveFailures = 0
                retryDelayMs = LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
            } else {
                retryDelayMs = nextLiveSubscriptionRetryDelayMillis(retryDelayMs)
            }
        }
    }

    /** Runs one [HistoryBackupsAccess.followRestore] round and classifies whether it delivered a live update. */
    private suspend fun observeRestoreOnce(access: HistoryBackupsAccess): WatchRestoreAttempt {
        val expectedVersion = currentRestoreVersion()
        var receivedLiveUpdate = false
        var unavailable = false
        runCatchingCancellable {
            coroutineScope {
                val reconcileScope = this
                access.followRestore { status, isSnapshot ->
                    if (!watchAllowed()) return@followRestore
                    if (isSnapshot) {
                        handleRestoreSnapshot(status, expectedVersion, reconcileScope)
                    } else {
                        receivedLiveUpdate = true
                        watchRetrySignal.tryReceive()
                        applyRestore(status, mode = RestoreUpdateMode.Monotonic)
                    }
                }
            }
        }.onFailure { error ->
            unavailable = historyBackupProblem(error) == HistoryBackupProblem.Unavailable
        }
        return when {
            !watchAllowed() || !currentCoroutineContext().isActive || unavailable -> WatchRestoreAttempt.Stop
            receivedLiveUpdate -> WatchRestoreAttempt.LiveUpdate
            else -> WatchRestoreAttempt.Retry
        }
    }

    /** Reconciles an opening snapshot and schedules a fresh status read when a concurrent update conflicted. */
    private fun handleRestoreSnapshot(
        status: BackupRestoreStatusFfi,
        expectedVersion: Long,
        reconcileScope: CoroutineScope,
    ) {
        val snapshotConflicted =
            applyRestore(status, mode = RestoreUpdateMode.Snapshot, expectedVersion = expectedVersion)
        if (snapshotConflicted) {
            reconcileScope.launch { if (watchAllowed()) reloadRestoreStatus() }
        }
    }

    /** Publishes restore progress according to [mode] and reports whether an opening snapshot conflicted. */
    private fun applyRestore(
        status: BackupRestoreStatusFfi,
        mode: RestoreUpdateMode = RestoreUpdateMode.Monotonic,
        expectedVersion: Long = 0L,
    ): Boolean {
        val progress = HistoryRestoreProgress.from(status)
        val next = progress.takeUnless { it.phase == BackupRestorePhaseFfi.IDLE }
        return synchronized(restoreLock) {
            val current = mutableState.value.restore
            val versionMatches = restoreVersion == expectedVersion
            val decision =
                reconcileRestoreUpdate(
                    current = current,
                    incoming = progress,
                    next = next,
                    mode = mode,
                    versionMatches = versionMatches,
                )
            if (decision.bumpVersion) restoreVersion += 1
            if (decision.apply) mutableState.update { it.copy(restore = next) }
            mode == RestoreUpdateMode.Snapshot && !versionMatches && !decision.apply
        }
    }

    /** Decides whether an incoming restore status replaces [current] and advances the restore version. */
    private fun reconcileRestoreUpdate(
        current: HistoryRestoreProgress?,
        incoming: HistoryRestoreProgress,
        next: HistoryRestoreProgress?,
        mode: RestoreUpdateMode,
        versionMatches: Boolean,
    ): RestoreReconcileDecision =
        when (mode) {
            RestoreUpdateMode.BeginRestore ->
                if (isOlderSameOperation(current, incoming)) {
                    RestoreReconcileDecision(apply = false, bumpVersion = false)
                } else {
                    RestoreReconcileDecision(apply = true, bumpVersion = true)
                }
            RestoreUpdateMode.Snapshot ->
                if (versionMatches) {
                    reconcileAuthoritative(current, incoming, alwaysBumpOnNull = true)
                } else {
                    reconcileMonotonic(current, incoming, next)
                }
            RestoreUpdateMode.PointInTimeRead ->
                if (versionMatches) {
                    reconcileAuthoritative(current, incoming, alwaysBumpOnNull = false)
                } else if (isStrictlyNewerSameOperation(current, incoming)) {
                    RestoreReconcileDecision(apply = true, bumpVersion = true)
                } else {
                    RestoreReconcileDecision(apply = false, bumpVersion = false)
                }
            RestoreUpdateMode.Monotonic -> reconcileMonotonic(current, incoming, next)
        }

    /** Reconciles an authoritative snapshot or point-in-time read captured against the current restore version. */
    private fun reconcileAuthoritative(
        current: HistoryRestoreProgress?,
        incoming: HistoryRestoreProgress,
        alwaysBumpOnNull: Boolean,
    ): RestoreReconcileDecision =
        when {
            current == null ->
                RestoreReconcileDecision(
                    apply = incoming.phase != BackupRestorePhaseFfi.IDLE,
                    bumpVersion = alwaysBumpOnNull || incoming.phase != BackupRestorePhaseFfi.IDLE,
                )
            incoming.phase == BackupRestorePhaseFfi.IDLE ->
                RestoreReconcileDecision(apply = true, bumpVersion = true)
            isDistinctOperation(current, incoming) || incoming.revision >= current.revision ->
                RestoreReconcileDecision(apply = true, bumpVersion = true)
            else ->
                RestoreReconcileDecision(apply = false, bumpVersion = false)
        }

    /** Reconciles a live stream update or non-authoritative snapshot monotonically within an operation. */
    private fun reconcileMonotonic(
        current: HistoryRestoreProgress?,
        incoming: HistoryRestoreProgress,
        next: HistoryRestoreProgress?,
    ): RestoreReconcileDecision =
        when {
            current == null ->
                RestoreReconcileDecision(apply = next != null, bumpVersion = next != null)
            isDistinctOperation(current, incoming) ->
                RestoreReconcileDecision(apply = true, bumpVersion = true)
            incoming.revision >= current.revision ->
                RestoreReconcileDecision(apply = true, bumpVersion = next != current)
            else ->
                RestoreReconcileDecision(apply = false, bumpVersion = false)
        }

    /** True when both statuses name non-null operations and they differ. */
    private fun isDistinctOperation(
        current: HistoryRestoreProgress,
        incoming: HistoryRestoreProgress,
    ): Boolean = current.operation != null && incoming.operation != null && current.operation != incoming.operation

    /** True when [incoming] is an older revision of the same non-null operation already shown. */
    private fun isOlderSameOperation(
        current: HistoryRestoreProgress?,
        incoming: HistoryRestoreProgress,
    ): Boolean =
        current != null &&
            current.operation != null &&
            current.operation == incoming.operation &&
            current.revision > incoming.revision

    /** True when [incoming] is a strictly newer revision of the same non-null operation already shown. */
    private fun isStrictlyNewerSameOperation(
        current: HistoryRestoreProgress?,
        incoming: HistoryRestoreProgress,
    ): Boolean =
        current != null &&
            current.operation != null &&
            current.operation == incoming.operation &&
            incoming.revision > current.revision

    /** Admits one action at a time and clears its running state when it settles. */
    private fun run(
        action: HistoryBackupAction,
        block: suspend (HistoryBackupsAccess) -> Unit,
    ) {
        val access = access
        if (access == null || !current() || actionJob?.isActive == true) return
        mutableState.update { it.copy(running = action, problem = null) }
        actionJob =
            scope.launch {
                try {
                    runCatchingCancellable { block(access) }.onFailure(::applyProblem)
                } finally {
                    mutableState.update { if (it.running == action) it.copy(running = null) else it }
                }
            }
    }

    /** Shows recovery advice for an error from the current owner. */
    private fun applyProblem(error: Throwable) {
        if (!current()) return
        val problem = historyBackupProblem(error)
        val unavailable = problem == HistoryBackupProblem.Unavailable
        mutableState.update {
            it.copy(
                problem = problem,
                status = if (unavailable) HistoryBackupStatus.Unavailable else it.status,
                setup = if (problem == HistoryBackupProblem.SetupExpired) null else it.setup,
            )
        }
        if (unavailable) watchJob?.cancel()
    }

    /** Classification of one [HistoryBackupsAccess.followRestore] round. */
    private enum class WatchRestoreAttempt {
        /** The stream delivered at least one live update (`next()`); reset retry budget and backoff. */
        LiveUpdate,

        /** The stream ended or failed without a live update; retry with bounded exponential backoff. */
        Retry,

        /** The owner retired, backups are unavailable in this build, or the coroutine stopped. */
        Stop,
    }

    /** Reconciliation policy for an incoming restore status update. */
    private enum class RestoreUpdateMode {
        /** Live update on an open stream: monotonic within an operation, accepts distinct new operations. */
        Monotonic,

        /** Opening snapshot of a subscription: reconciles worker resets when no newer update landed in flight. */
        Snapshot,

        /** Direct response from [beginRestore]: replaces prior state without regressing newer live updates. */
        BeginRestore,

        /** Point-in-time [restoreStatus] read: reconciles worker resets if nothing newer landed while in flight. */
        PointInTimeRead,
    }

    /** Decision returned by [reconcileRestoreUpdate]. */
    private data class RestoreReconcileDecision(
        val apply: Boolean,
        val bumpVersion: Boolean,
    )
}
