@file:Suppress("TooManyFunctions") // Cohesive native startup lifecycle and stored-chats early-open helpers.

package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticStage
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import dev.ipf.whitenoise.android.ui.conversation.media.clearGiphyPictures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lifetime of the chats that startup could show before native start returned. */
internal enum class EarlyStartupChats {
    None,
    Cached,
    CachesCleared,
}

/**
 * The one `Marmot.start()` of the current runtime. It opens every account's worker, so it takes longer with each
 * account, while MDK serves stored chats without it and lets commands sent meanwhile wait for their worker.
 */
internal class NativeStart {
    /** Observed by screens whose reads need a started runtime. */
    private var pending by mutableStateOf<CompletableDeferred<Result<Unit>>?>(null)

    private var finishing: Deferred<Unit>? = null

    /** Lets another caller observe the failure after the first caller closed its runtime. */
    @Volatile
    private var retiredFailure: Throwable? = null

    /** Whether chats were opened on the account list from before start, which has not been read again since. */
    @Volatile
    var openedStoredChats = false

    /** Keeps the early chat handoff alive until the ended account leaves, even after its caches have been cleared. */
    @Volatile
    var earlyChats = EarlyStartupChats.None

    /** Includes the loading handoff after the ended account's cached chats have been released. */
    val hasEarlyChats: Boolean
        get() = earlyChats != EarlyStartupChats.None

    /** A published profile has caches of its own, even while startup still owes post-activation work. */
    fun chatsPublished() {
        if (earlyChats == EarlyStartupChats.CachesCleared) earlyChats = EarlyStartupChats.Cached
    }

    /** Keeps startup and a picker projection from repeatedly superseding each other's inventory reads. */
    val inventoryRefresh = Mutex()

    @Volatile
    var beganAtElapsedMs = 0L
        private set

    /** Marks when this attempt began, unless it reuses a runtime whose start is still unfinished. */
    @Synchronized
    fun beginAt(elapsedMs: Long) {
        if (isFinished()) {
            finishing = null
            retiredFailure = null
            beganAtElapsedMs = elapsedMs
        }
    }

    /** Records a launched start and returns the result its coroutine must complete. */
    fun launched(): CompletableDeferred<Result<Unit>> = CompletableDeferred<Result<Unit>>().also { pending = it }

    /** Whether no start is running or waiting to have its result read. */
    fun isFinished(): Boolean = pending == null

    /** Whether the native call returned while its result may still need processing. */
    fun hasReturned(): Boolean = pending?.isCompleted != false

    /** A pre-start projection may only publish until native has returned. */
    fun needsPostStartInventory(): Boolean = openedStoredChats && hasReturned()

    /** Waits until start returned, whatever its result. */
    suspend fun join() {
        pending?.await()
    }

    /** Returns the current attempt's result, including a failure whose runtime was already closed. */
    suspend fun result(): Result<Unit> =
        pending?.await()
            ?: retiredFailure?.let { Result.failure(it) }
            ?: Result.success(Unit)

    /**
     * Controller close detaches the editor before it drains its native relay proposal. Every failure waiter must
     * join that drain before competing for the account lock, which the editor itself needs to discard the preview.
     */
    suspend fun resultAfterSetupDrain(closeSetup: suspend () -> Unit): Result<Unit> {
        val attempt = pending ?: return result()
        val outcome = attempt.await()
        // Open Chats can be a waiter inside the controller being closed. Its wait must remain cancellable.
        if (outcome.isFailure && pending === attempt) closeSetup()
        return outcome
    }

    /**
     * All callers join the same process-owned completion, including any drain and shutdown. A setup command
     * awaiting it may itself be cancelled by that drain, so it cannot own the task or hold the account lock.
     */
    suspend fun finishOnce(
        owner: CoroutineScope,
        complete: suspend () -> Unit,
    ) {
        val completion =
            synchronized(this) {
                finishing ?: pending?.let {
                    owner.async(start = CoroutineStart.LAZY) { complete() }.also { finishing = it }
                }
            }
        if (completion != null) completion.await() else result().getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)
    }

    /** Lets a screen claim its first list before start returns, without preloading rows for a background launch. */
    suspend fun hasScreenBeforeCompletion(prefetch: StartupChatListPrefetchSlot): Boolean {
        val start = pending ?: return false
        while (!start.isCompleted) {
            val screen = prefetch.awaitingScreen() ?: return !start.isCompleted
            select<Unit> {
                start.onAwait { }
                screen.onAwait { }
            }
        }
        return false
    }

    /** Retires the native call and keeps its failure until the next runtime attempt begins. */
    fun finish(failure: Throwable? = null) {
        retiredFailure = failure
        pending = null
    }
}

/**
 * Whether the account is open and native start is over. Background reads that no visible stored row depends on wait
 * for this, so they do not compete with start for the account stores.
 */
internal val WhiteNoiseAppState.runtimeStarted: Boolean
    get() = phase == AppPhase.Ready && nativeStart.isFinished()

/** Startup hid the ended account while an already accepted switch or a successor can still land. */
internal val WhiteNoiseAppState.endedStartupChatsHidden: Boolean
    get() =
        (phase == AppPhase.Bootstrapping || phase is AppPhase.Failed) &&
            nativeStart.hasEarlyChats &&
            !nativeStart.openedStoredChats &&
            endedStartupAccount() != null

private fun WhiteNoiseAppState.endedStartupAccount(): String? =
    activeAccountRef?.takeIf { shown ->
        accounts.none { it.label == shown && !it.signedOut }
    }

/**
 * Starts MDK and attaches notifications in one IO coroutine to minimize the no-replay window, without waiting for
 * start to return. The slot only enqueues the job, keeping synchronous native calls outside its lock.
 */
internal fun WhiteNoiseAppState.launchNativeStart(marmot: MarmotInterface) {
    var result: CompletableDeferred<Result<Unit>>? = null
    notificationJob.currentOrStart {
        val started = nativeStart.launched().also { result = it }
        notificationScope.launch(notificationDispatcher) { startMarmotAndListen(marmot, started) }.also { job ->
            // Also reached by a job cancelled before its first step, whose body never runs. Without a result,
            // startup and a wipe would wait for that start forever.
            job.invokeOnCompletion { cause ->
                started.complete(Result.failure(cause ?: CancellationException("Marmot start ended without a result")))
            }
        }
    }
    check(result != null) { "notification listener unavailable before Marmot startup" }
}

/** Runs native start and then the notification loop. A cancelled start gets its result from [launchNativeStart]. */
@Suppress("TooGenericExceptionCaught") // The startup boundary reports every non-cancellation runtime failure.
private suspend fun WhiteNoiseAppState.startMarmotAndListen(
    marmot: MarmotInterface,
    started: CompletableDeferred<Result<Unit>>,
) {
    try {
        // Opened before start, so no message delivered once the runtime starts can precede the
        // receipt subscription; the receipt loop the listener starts takes it over.
        openStartupReceiptSubscription(marmot)
        startupPerformance.stage(PerformancePhase.MARMOT_START) { marmot.start() }
        started.complete(Result.success(Unit))
        runNotificationListenerLoop(marmot)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Throwable) {
        started.complete(Result.failure(failure))
    } finally {
        closeStartupReceiptSubscription(marmot)
    }
}

/** Closes the receipt subscription opened for [marmot] unless a receipt loop took it over and now owns it. */
private fun WhiteNoiseAppState.closeStartupReceiptSubscription(marmot: MarmotInterface) {
    synchronized(startupReceiptLock) {
        val left = startupReceiptSubscription?.takeIf { it.first === marmot } ?: return
        startupReceiptSubscription = null
        runCatching { left.second.destroy() }
    }
}

/** Post-start readiness and shutdown need the lifetime separately. Detached setup cleanup needs it between them. */
internal suspend fun WhiteNoiseAppState.finishNativeStartWith(
    coordinator: BootstrapRuntimeCoordinator<AppMarmotRuntime>,
    close: suspend (AppMarmotRuntime, Throwable?) -> Unit,
) = nativeStart.finishOnce(mutationsScope) {
    val result = nativeStart.resultAfterSetupDrain { drainFailedStartupSetup() }
    var failure = result.exceptionOrNull()
    recordingFailedRuntimeInit {
        coordinator.finish(
            complete = { runtime ->
                withAccountLifetime {
                    runCatchingCancellable { completeNativeStart(runtime) }
                        .onFailure { if (failure == null) failure = it }
                        .getOrThrow()
                }
            },
            closeAfterFailure = { runtime ->
                if (result.isSuccess) drainFailedStartupSetup()
                withAccountLifetime { close(runtime, failure) }
            },
        )
    }
    nativeStart.finish()
    recordHostPerformanceSince(HostPerformanceOperationFfi.RUNTIME_INIT, nativeStart.beganAtElapsedMs)
    result.getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)
}

/** Reports a failed start, or runs the steps that need a started runtime. */
internal suspend fun WhiteNoiseAppState.completeNativeStart(runtime: AppMarmotRuntime) {
    nativeStart.result().getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)
    StartupDiagnostics.stage(StartupDiagnosticStage.POST_START_READINESS) {
        afterAuditRuntimeStart(runtime.marmot)
        runtime.marmot.emitAuditRuntimeReadinessAfterStart(auditUploadConsent.readyForStartupMarker)
        runtimeMirrors.attention.start(this, runtime.marmot)
        notifyMaintenanceRuntimeStarted(runtime.marmot)
    }
}

/** The listener job also runs native start, and a cancelled start would fail the whole startup. */
internal suspend fun WhiteNoiseAppState.stopNotificationListenerAfterNativeStart() {
    nativeStart.join()
    notificationJob.cancelAndJoin()
}

/**
 * Records a runtime that could not be opened or started. Closing that runtime is what forgets its start: a caller
 * cancelled while it only waited here leaves a running start for the next attempt.
 */
@Suppress("TooGenericExceptionCaught") // Every failure is recorded and rethrown.
internal suspend fun <T> WhiteNoiseAppState.recordingFailedRuntimeInit(block: suspend () -> T): T {
    var failed: HostPerformanceOutcomeFfi? = HostPerformanceOutcomeFfi.CANCELLED
    try {
        return block().also { failed = null }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Throwable) {
        failed = bootstrapFailureOutcome(failure)
        throw failure
    } finally {
        failed?.let {
            recordHostPerformanceSince(HostPerformanceOperationFfi.RUNTIME_INIT, nativeStart.beganAtElapsedMs, it)
        }
    }
}

/**
 * Loads the accounts startup chooses from. While native start still runs, the stored list is enough when the
 * remembered account may show its chats now; every other case waits for start and reads the list after it.
 */
internal suspend fun WhiteNoiseAppState.loadStartupAccounts(
    refresh: suspend () -> List<AccountSummaryFfi>,
    finishNativeStart: suspend () -> Unit,
): List<AccountSummaryFfi> {
    nativeStart.openedStoredChats = false
    if (!nativeStart.isFinished()) {
        // Not reported as a failed startup: the read after start decides, and fails startup if it fails too.
        val stored =
            runCatchingCancellable { refresh() }
                .onFailure { appStateDebug(it) { "stored account read during native start failed" } }
                .getOrNull()
        if (stored != null &&
            storedChatsMayOpen(stored) &&
            nativeStart.hasScreenBeforeCompletion(accountSwitchHandoff.startupPrefetch)
        ) {
            nativeStart.openedStoredChats = true
            nativeStart.earlyChats = EarlyStartupChats.Cached
            return stored
        }
        finishNativeStart()
    }
    return startupPerformance.stage(PerformancePhase.ACCOUNT_REFRESH, refresh)
}

/**
 * Whether the remembered account is signed in and set up, and each linked account signs with a key on the
 * device. External signers and unfinished recorded wipes require native start to finish before chats open.
 */
private suspend fun WhiteNoiseAppState.storedChatsMayOpen(stored: List<AccountSummaryFfi>): Boolean {
    val remembered = stored.firstOrNull { it.label == activeAccountRef } ?: return false
    return remembered.isSignedInSigningAccount() &&
        accountSetup.eligible(remembered) &&
        !hasPendingWipedDrafts(remembered.label) &&
        stored.all { it.unlinked || (it.localSigning && !it.externalSigning) }
}

/**
 * Opens the account startup selects, or the saved-profile entry when there is none. A native start that fails
 * meanwhile ends this at once, so its error does not wait for a stored read that may never return.
 */
internal suspend fun WhiteNoiseAppState.openStartupAccount(
    awaitPostActivationWork: suspend () -> Unit,
    previousNotificationAccount: String? = null,
) {
    val shown = activeAccountRef
    coroutineScope {
        val failedStart =
            launch {
                val failure = nativeStart.result().exceptionOrNull()
                // A cancelled start is reported below: thrown from this child, it would not end the scope.
                if (failure != null && failure !is CancellationException) awaitPostActivationWork()
            }
        val targets = resolveStartupActivationTargets(previousNotificationAccount)
        if (targets.isEmpty()) {
            completeStartupWithoutAccount()
        } else {
            startupPerformance.stage(PerformancePhase.ACCOUNT_ACTIVATION) {
                activateStartupAccount(targets, awaitPostActivationWork)
            }
        }
        if (shown != null) clearChatsLeftByStartup(shown)
        // A path that ends in account setup does not wait for start itself.
        awaitPostActivationWork.takeIf { nativeStart.openedStoredChats }?.invoke()
        failedStart.join()
    }
}

/**
 * Completes the handoff from [shown] when startup opens the saved-profile entry or another account's setup.
 * Those paths leave no account selected, so retire any remaining early chat caches before exposing them.
 */
internal fun WhiteNoiseAppState.clearChatsLeftByStartup(shown: String) {
    val active = activeAccountRef
    val left = active == null || (active == shown && accounts.none { it.label == shown && !it.signedOut })
    if (!left) return
    // While it stayed selected, "Later" in the other account's setup would open the ended account again.
    clearActiveAccountForPendingSetup(shown)
    if (!nativeStart.hasEarlyChats) return
    // Another account's setup opens over the current phase, and Ready would keep the closed chats' screen state.
    if (active != null) leaveStartupChats()
    clearEarlyStartupChatCaches(shown)
    nativeStart.earlyChats = EarlyStartupChats.None
}

/** Releases the ended account's memory while its selection still anchors the startup handoff. */
private fun WhiteNoiseAppState.clearEarlyStartupChatCaches(shown: String) {
    if (nativeStart.earlyChats != EarlyStartupChats.Cached) return
    nativeStart.earlyChats = EarlyStartupChats.CachesCleared
    attachmentHandoffs.retireAccountsExcept(null)
    clearGiphyPictures()
    clearInMemoryMediaCaches(endedAccount = shown)
    AvatarImageLoader.clear()
    clearCrossAccountCaches()
    notificationDelivery.localNotificationSettings = null
}

/**
 * Holds a wipe of [accountRef] until a pending native start returned, whatever its result. Returns false when the
 * runtime or that account changed meanwhile, so the wipe no longer has the target it was asked for.
 */
internal suspend fun WhiteNoiseAppState.awaitNativeStartBeforeWipe(accountRef: String): Boolean {
    if (nativeStart.isFinished()) return true
    val runtime = marmotOrNull()
    val accountId = { accounts.firstOrNull { it.label == accountRef }?.accountIdHex }
    val captured = accountId()
    nativeStart.join()
    return runtime === marmotOrNull() && captured == accountId()
}

/**
 * Reads the accounts again once native start returned, and leaves the shown account if start signed it out or removed
 * it. Returns whether it did. Opening what comes next has then run [afterOpen] where that is needed.
 * This comes before the notification receiver wait, so the chats do not stay open meanwhile.
 */
internal suspend fun WhiteNoiseAppState.leaveAccountEndedByNativeStart(afterOpen: suspend () -> Unit): Boolean {
    if (!nativeStart.openedStoredChats) return false
    replaceStoredStartupAccounts()
    if (endedStartupAccount() != null) {
        if (phase == AppPhase.Ready) {
            leaveStartupChats(AppPhase.Bootstrapping)
            // The original startup waiter may have expired while stored chats were usable.
            launchMutation { bootstrap() }
        }
        // Let an existing choice land before startup picks a successor. Setup can open without selecting it.
        accountSwitchHandoff.awaitPendingLanding()
    }
    val ended = endedStartupAccount() ?: return false
    if (accountSetup.controller == null) {
        clearEarlyStartupChatCaches(ended)
        openStartupAccount(afterOpen)
    } else {
        clearChatsLeftByStartup(ended)
        afterOpen()
    }
    return true
}

/** Records the first settled account list read after native start. */
internal suspend fun WhiteNoiseAppState.replaceStoredStartupAccounts() {
    refreshUntilAccountSnapshotAccepted()
    nativeStart.openedStoredChats = false
    renewStartupUnreadRefresh()
}

/** A newer refresh discards a pending read. Only an accepted one is authoritative for account transitions. */
internal suspend fun WhiteNoiseAppState.refreshUntilAccountSnapshotAccepted() =
    nativeStart.inventoryRefresh.withLock {
        do {
            val before = accountListLifetime.capture()
            refreshAccountSnapshot()
        } while (accountListLifetime.capture() != before + 1)
    }
