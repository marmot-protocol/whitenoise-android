package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher

/** Creates the app-owned maintenance pause/resume coordinator bound to [WhiteNoiseAppState]'s IO lane. */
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

/** Pushes the current eligible signed-in account refs to [WhiteNoiseAppState.maintenanceLifecycle]. */
internal fun WhiteNoiseAppState.syncMaintenanceAccounts(summaries: List<AccountSummaryFfi> = accounts) {
    maintenanceLifecycle.onAccountsChanged(maintenanceAccountRefs(summaries))
}

/** Notifies [WhiteNoiseAppState.maintenanceLifecycle] once [runtime] has completed native `start()`. */
internal fun WhiteNoiseAppState.notifyMaintenanceRuntimeStarted(runtime: MarmotInterface) {
    maintenanceLifecycle.onRuntimeStarted(runtime, runtimeGeneration, maintenanceAccountRefs())
}

/** Reconciles [WhiteNoiseAppState.maintenanceLifecycle] after a runtime-generation bump or replacement. */
internal fun WhiteNoiseAppState.notifyMaintenanceRuntimeGenerationChanged(generation: Int) {
    val runtime = marmotOrNull()
    maintenanceLifecycle.onRuntimeGenerationChanged(
        generation = generation,
        runtime = runtime,
        started = runtime != null,
    )
}

/** Runs [block] while holding a maintenance wake lease so background catch-up or sends are never paused. */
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
