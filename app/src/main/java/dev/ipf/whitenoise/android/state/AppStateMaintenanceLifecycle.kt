package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatHistoryImportStateFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val POST_LINK_READ_RETRY_MILLIS = 1_000L

/**
 * Creates the app-owned maintenance pause/resume coordinator bound to [WhiteNoiseAppState]'s transfer lane so
 * per-account worker queuing never contends with foreground `marmotIo` reads.
 */
internal fun WhiteNoiseAppState.newMaintenanceLifecycle(
    ioDispatcher: CoroutineDispatcher,
    initialRuntime: AppMarmotRuntime?,
    initialAccounts: List<AccountSummaryFfi>,
): MarmotMaintenanceLifecycle =
    MarmotMaintenanceLifecycle(
        scope = notificationScope,
        ioDispatcher = ioDispatcher,
        initialRuntime = initialRuntime?.marmot,
        initialRuntimeGeneration = runtimeGeneration,
        initialRuntimeStarted = initialRuntime != null,
        initialAccounts =
            initialAccounts
                .asSequence()
                .filter(AccountSummaryFfi::isSignedInSigningAccount)
                .map(AccountSummaryFfi::label)
                .toList(),
    )

/** Returns signed-in, setup-eligible accounts not currently undergoing sign-out or wipe teardown. */
internal fun WhiteNoiseAppState.maintenanceAccountRefs(summaries: List<AccountSummaryFfi> = accounts): List<String> =
    summaries
        .asSequence()
        .filter { account ->
            account.isSignedInSigningAccount() &&
                accountSetup.eligible(account) &&
                !accountSession.teardownSuppression.isSuppressed(account.label)
        }.map(AccountSummaryFfi::label)
        .toList()

/** Updates background owners when the eligible signed-in account inventory changes. */
internal fun WhiteNoiseAppState.syncMaintenanceAccounts(summaries: List<AccountSummaryFfi> = accounts) {
    maintenanceLifecycle.onAccountsChanged(maintenanceAccountRefs(summaries))
    mutationsScope.launch { friendsOnMarmot.reconcile() }
}

/** Notifies [WhiteNoiseAppState.maintenanceLifecycle] once [runtime] has completed native `start()`. */
internal fun WhiteNoiseAppState.notifyMaintenanceRuntimeStarted(runtime: MarmotInterface) {
    maintenanceLifecycle.onRuntimeStarted(runtime, runtimeGeneration, maintenanceAccountRefs())
}

/** Reconciles background owners after a runtime-generation bump or replacement. */
internal fun WhiteNoiseAppState.notifyMaintenanceRuntimeGenerationChanged(generation: Int) {
    val runtime = marmotOrNull()
    mutationsScope.launch { friendsOnMarmot.reconcile() }
    maintenanceLifecycle.onRuntimeGenerationChanged(
        generation = generation,
        runtime = runtime,
        started = runtime != null,
    )
}

/** Cancels reconnect producers before stopping the passive notification receiver. */
internal suspend fun WhiteNoiseAppState.stopNotificationListenerForAccountTeardown() {
    accountSession.stopListenersForAccountTeardown()
}

/** Retires account-owned discovery and voice state after the wipe journal accepts the cleanup. */
internal suspend fun WhiteNoiseAppState.forgetWipedAccountDiscoveryAndVoice(accountRef: String) {
    withContext(Dispatchers.Main.immediate) { friendsOnMarmot.forget(accountRef) }
    receivedVoiceTranscripts.forgetAccount(accountRef)
}

/** Requests maintenance resume for the duration of [block] without waiting for any account worker. */
internal inline fun <T> MarmotMaintenanceLifecycle.withWakeLease(block: () -> T): T {
    val lease = acquireWakeLease()
    return try {
        block()
    } finally {
        releaseWakeLease(lease)
    }
}

/** Executes [block] while holding a maintenance wake lease on [WhiteNoiseAppState.maintenanceLifecycle]. */
internal inline fun <T> WhiteNoiseAppState.withMaintenanceWakeLease(block: () -> T): T {
    val lifecycle = maintenanceLifecycle
    return lifecycle.withWakeLease(block)
}

/** Reads the native import signal for the same runtime throughout an optional retry. */
internal suspend fun WhiteNoiseAppState.readPostLinkHistory(accountRef: String): Boolean? {
    val owner = captureHostPerformanceRuntimeOwner() ?: return null
    val receiving =
        readPostLinkHistory(accountRef, owner.runtime.marmot) ?: run {
            delay(POST_LINK_READ_RETRY_MILLIS)
            if (ownsHostPerformanceRuntimeOwner(owner)) readPostLinkHistory(accountRef, owner.runtime.marmot) else null
        }
    return receiving.takeIf { ownsHostPerformanceRuntimeOwner(owner) }
}

/** Returns null on a failed native read so uncertainty cannot retire an active wake. */
private suspend fun WhiteNoiseAppState.readPostLinkHistory(
    accountRef: String,
    runtime: MarmotInterface,
): Boolean? =
    runCatchingCancellable {
        marmotIo {
            if (this !== runtime) return@marmotIo null
            chatHistoryImports(accountRef).any { it.state is ChatHistoryImportStateFfi.Receiving }
        }
    }.getOrNull()
