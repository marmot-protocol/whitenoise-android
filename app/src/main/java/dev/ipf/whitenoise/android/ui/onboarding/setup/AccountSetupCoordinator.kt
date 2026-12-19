package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingOptionsFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.HistoryBackupScheduleSignals
import dev.ipf.whitenoise.android.state.PendingAmberReconnectSelection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.appStateDebug
import dev.ipf.whitenoise.android.state.foundOtherInstallation
import dev.ipf.whitenoise.android.state.markRemoteSignerPairingEndedIfPresent
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.whiteNoiseInboxRelays
import dev.ipf.whitenoise.android.state.whiteNoiseNip65Relays
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACCOUNT_LOG_PREFIX_LENGTH = 8

/** Owns the visible setup route independently of the active Chats account. */
internal class AccountSetupCoordinator(
    private val app: WhiteNoiseAppState,
    private val scope: CoroutineScope,
    private val onPhaseChange: (AppPhase) -> Unit,
    private val awaitActivationReadiness: suspend () -> Unit,
    private val reconnectSigner: suspend (
        MarmotInterface,
        String,
        () -> Boolean,
        PendingAmberReconnectSelection,
    ) -> Unit,
) {
    var controller by mutableStateOf<AccountSetupController?>(null)
        private set
    private var generation = 0L
    internal val appStateForBackupSetup: WhiteNoiseAppState get() = app
    internal val eligibilityState = AccountSetupEligibilityState()
    private val commands = Commands()

    /** Account-scoped setup eligibility returned from one runtime generation. */
    internal data class AccountsState(
        val pending: Set<String>,
        val recoveryRequired: Set<String>,
        val readFailed: Set<String> = emptySet(),
    )

    /** Rebuilds eligibility exclusively from MDK's persisted setup state. */
    suspend fun accountsState(accounts: List<AccountSummaryFfi>): AccountsState =
        app.marmotIo {
            val recovery = mutableSetOf<String>()
            val pending = mutableSetOf<String>()
            val failed = mutableSetOf<String>()
            accounts.forEach { account ->
                val accountRef = account.label
                val recoveryRead = runCatchingCancellable { onboardingRecoveryRequired(accountRef) }
                if (recoveryRead.isFailure) {
                    pending += accountRef
                    failed += accountRef
                    appStateDebug {
                        "onboarding recovery-state read failed for ${accountRef.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                    }
                    return@forEach
                }
                if (recoveryRead.getOrThrow()) {
                    recovery += accountRef
                    return@forEach
                }
                val snapshotRead = runCatchingCancellable { onboardingSnapshot(accountRef) }
                if (snapshotRead.isFailure) {
                    pending += accountRef
                    failed += accountRef
                    appStateDebug {
                        "onboarding checkpoint read failed for ${accountRef.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                    }
                    return@forEach
                }
                if (snapshotRead.getOrNull()?.requiresSetup() == true) pending += accountRef
            }
            AccountsState(pending = pending, recoveryRequired = recovery, readFailed = failed)
        }

    /** Publishes eligibility together with the account list after its stale-read guard accepts both. */
    fun acceptAccounts(state: AccountsState) =
        eligibilityState.updateEligibility(
            nextPending = { state.pending },
            nextRecoveryRequired = { state.recoveryRequired },
            nextReadFailed = { state.readFailed },
        )

    /** Whether MDK requires explicit destructive recovery before this account can resume setup. */
    fun needsRecovery(account: String): Boolean = eligibilityState.needsRecovery(account)

    /** Pending accounts stay visible in the picker but are excluded from normal background work. */
    fun eligible(account: AccountSummaryFfi): Boolean = eligibilityState.eligible(account)

    /**
     * Three-valued setup eligibility for backup scheduling: rereads MDK onboarding state when a previous read failed
     * transiently so observer backoff and worker retries recover without an external account refresh.
     */
    val backupScheduleEligibility: suspend (AccountSummaryFfi) -> Boolean? = { account ->
        resolveBackupScheduleEligibility(account)
    }

    /** Imports only local identity material and then mounts the saved preflight route. */
    suspend fun begin(
        nsec: String,
        mayBegin: () -> Boolean = { true },
    ): OnboardingSnapshotFfi {
        val owner = app.setupRuntimeOwner()
        val snapshot =
            app.withAccountLifetime {
                app.requireSetupOwner(owner)
                if (!mayBegin()) throw CancellationException("Setup action was replaced")
                withContext(Dispatchers.IO) { owner.runtime.beginOnboarding(nsec, setupOptions()) }
            }
        commands.open(snapshot, owner, mayBegin)
        return snapshot
    }

    /**
     * Gates all account-selection paths before legacy reactivation or chat preload. A selection that a newer one
     * retired stands down as diverted, without touching setup state or failing its caller, while a replaced
     * runtime still cancels the route.
     */
    suspend fun routeIfPending(
        account: String,
        openPendingSetup: Boolean = true,
        mayRoute: () -> Boolean = { true },
    ): Boolean {
        if (!mayRoute() || needsRecovery(account)) return true
        val owner = app.setupRuntimeOwner()

        /** Cancels once the runtime is replaced, and reports whether a newer selection retired this route. */
        fun superseded(): Boolean {
            app.requireSetupOwner(owner)
            return !mayRoute()
        }
        val recoveryRead =
            withContext(Dispatchers.IO) {
                runCatchingCancellable { owner.runtime.onboardingRecoveryRequired(account) }
            }
        return when {
            superseded() -> true

            recoveryRead.isFailure -> {
                eligibilityState.markReadFailed(account)
                appStateDebug {
                    "onboarding recovery-state read failed for ${account.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                }
                true
            }

            recoveryRead.getOrThrow() -> {
                eligibilityState.markRecoveryRequired(account)
                true
            }

            else -> {
                eligibilityState.clearRecoveryRequired(account)
                val snapshotRead =
                    withContext(Dispatchers.IO) {
                        runCatchingCancellable { owner.runtime.onboardingSnapshot(account) }
                    }
                val snapshot = snapshotRead.getOrNull()
                when {
                    superseded() -> true

                    snapshotRead.isFailure -> {
                        eligibilityState.markReadFailed(account)
                        appStateDebug {
                            "onboarding checkpoint read failed for ${account.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                        }
                        true
                    }

                    snapshot?.requiresSetup() == true -> {
                        if (openPendingSetup) {
                            commands.open(snapshot, owner, mayRoute)
                        } else {
                            eligibilityState.markPending(account)
                        }
                        true
                    }

                    else -> {
                        eligibilityState.markReady(account)
                        false
                    }
                }
            }
        }
    }

    /** Replaces an unreadable checkpoint only after the onboarding UI's explicit acknowledgement. */
    suspend fun recover(
        account: String,
        mayRecover: () -> Boolean = { true },
    ): Boolean {
        val owner = app.setupRuntimeOwner()
        val required = withContext(Dispatchers.IO) { owner.runtime.onboardingRecoveryRequired(account) }
        app.requireSetupOwner(owner)
        if (!required || !mayRecover()) return false
        val token = commands.drain()
        app.withAccountLifetime {
            app.requireSetupOwner(owner)
            requireSetupAction(generation == token && mayRecover(), "Setup recovery was replaced")
            withContext(Dispatchers.IO) {
                owner.runtime.recoverOnboarding(account, acknowledgeLatestOnlyEvidence = true)
            }
        }
        app.markRemoteSignerPairingEndedIfPresent(owner.runtime, account)
        return true
    }

    /** Mounts a controller tied to the current runtime and never changes the active account. */
    suspend fun open(snapshot: OnboardingSnapshotFfi) = commands.open(snapshot, app.setupRuntimeOwner())

    /** External signer setup keeps its producer receipt and original selection across controller draining. */
    internal suspend fun open(
        snapshot: OnboardingSnapshotFfi,
        runtime: MarmotInterface,
        epoch: Int,
        mayMount: () -> Boolean,
    ) = commands.open(snapshot, SetupRuntimeOwner(runtime, epoch), mayMount)

    /** Leaves publications intact and returns to the previous usable account or sign-in screen. */
    suspend fun later() {
        close()
        app.refreshAccounts()
        val returnToOnboarding = app.activeAccountRef == null || app.firstRunChats.nickname != null
        onPhaseChange(if (returnToOnboarding) AppPhase.Onboarding else AppPhase.Ready)
    }

    /** Invalidates callbacks before draining the old native reader and command. */
    suspend fun close() {
        commands.drain()
    }

    private inner class Commands {
        /** Drains any prior setup controller and mounts one bound to [snapshot], [owner], and [mayMount]. */
        suspend fun open(
            snapshot: OnboardingSnapshotFfi,
            owner: SetupRuntimeOwner,
            mayMount: () -> Boolean = { true },
        ) {
            app.requireSetupOwner(owner)
            requireSetupAction(mayMount(), "Setup action was replaced")
            val token = drain()
            app.withAccountLifetime {
                app.requireSetupOwner(owner)
                val actionCurrent = mayMount()
                requireSetupAction(actionCurrent, "Setup action was replaced")
                requireSetupAction(generation == token, "Setup route was replaced")
                val runtimeGeneration = owner.epoch
                val runtime = owner.runtime
                val account = snapshot.accountIdHex
                eligibilityState.markPending(account)
                val isMountCurrent = {
                    generation == token &&
                        app.runtimeGeneration == runtimeGeneration &&
                        app.marmot() === runtime &&
                        mayMount()
                }
                val pendingAmberReconnect = PendingAmberReconnectSelection()
                val client =
                    MarmotAccountSetupClient(
                        runtime,
                        account,
                        withLifetime = { command ->
                            app.withAccountLifetime {
                                if (!isMountCurrent()) throw CancellationException("Setup mount was replaced")
                                command()
                            }
                        },
                        withOwnedPreviewCleanup = { command ->
                            app.withAccountLifetime {
                                // Controller close drains this owned preview before native lifetime can end.
                                app.requireSetupOwner(owner)
                                command()
                            }
                        },
                        reconnectSigner = { reconnectSigner(runtime, account, isMountCurrent, pendingAmberReconnect) },
                    )
                controller =
                    AccountSetupController(
                        account,
                        client,
                        scope,
                        isCurrent = isMountCurrent,
                        onReady = { finish(token, owner, client, account, isMountCurrent) },
                        onCancelled = {
                            app.launchMutation {
                                if (generation == token) {
                                    app.markRemoteSignerPairingEndedIfPresent(owner.runtime, account)
                                    later()
                                }
                            }
                        },
                        // Only new recoveries count; the current generation is the network this screen opened on.
                        connectivityRestored = app.validatedConnectivityRecoveryGeneration.drop(1),
                        automaticRetryAllowed = { app.appLock.foregroundWorkAllowed },
                    ).apply { signerApproval = SetupSignerApprovalPort(app, runtime, account, isMountCurrent) }
                if (app.phase == AppPhase.Bootstrapping) onPhaseChange(AppPhase.Onboarding)
            }
            controller?.reconnect()
        }

        suspend fun drain(): Long {
            val token = ++generation
            val previous = controller
            controller = null
            previous?.close()
            return token
        }

        /**
         * Activates only a freshly certified account and leaves the route available if activation fails.
         * Returns whether the account was activated, so a declined attempt stays retryable (#3697).
         */
        @Suppress("ReturnCount") // Each ownership check declines before any activation side effect.
        suspend fun finish(
            token: Long,
            owner: SetupRuntimeOwner,
            client: AccountSetupClient,
            account: String,
            isMountCurrent: () -> Boolean,
        ): Boolean {
            val selection = app.accountSession.handoff.capture()
            if (!setupReadyForActivation(client, isMountCurrent)) return false
            app.refreshAccounts()
            if (!isMountCurrent()) return false
            // Resumed setup may have diverted bootstrap before its receiver/privacy barrier.
            awaitActivationReadiness()
            if (!isMountCurrent()) return false
            val activated =
                app.setActiveAccount(
                    account,
                    shouldActivate = {
                        generation == token &&
                            app.runtimeGeneration == owner.epoch &&
                            app.marmot() === owner.runtime
                    },
                    expectedSelection = selection,
                    onActivated = { onPhaseChange(AppPhase.Ready) },
                )
            if (activated) {
                recordDeviceLinkOffer(app, client, account)
                scope.launch { if (generation == token) close() }
            }
            return activated
        }
    }
}

/**
 * Remembers whether MDK's sign-in device check found [account] on another installation, so the chat list can offer
 * to link this device. Nothing is recorded in a build without linked devices, and a failed read offers nothing.
 */
private suspend fun recordDeviceLinkOffer(
    app: WhiteNoiseAppState,
    client: AccountSetupClient,
    account: String,
) {
    if (!linkedDevicesAvailable()) return
    val notice = runCatchingCancellable { client.snapshot() }.getOrNull()?.singleDeviceNotice
    DeviceLinkOffers.shared(app.appContext).recordSignIn(account, foundOtherInstallation(notice))
}

/** A cancelled or unfinished checkpoint can never certify chat readiness. */
internal fun OnboardingSnapshotFfi.requiresSetup(): Boolean = !ready || cancellationPending

/** Records a warm return for the active setup after the host backgrounds. */
internal fun WhiteNoiseAppState.recordAccountSetupBackground() {
    accountSetup.controller?.foregroundRetry?.onBackgrounded()
}

/** Discover existing Nostr lists beyond our messaging relays before offering additive defaults. */
internal fun setupOptions() =
    OnboardingOptionsFfi(
        defaultRelays = whiteNoiseNip65Relays,
        discoveryRelays = MarmotClient.discoveryRelays,
        inboxRelays = whiteNoiseInboxRelays,
    )

private data class SetupRuntimeOwner(
    val runtime: MarmotInterface,
    val epoch: Int,
)

private fun WhiteNoiseAppState.setupRuntimeOwner() = SetupRuntimeOwner(marmot(), runtimeGeneration)

private fun WhiteNoiseAppState.requireSetupOwner(owner: SetupRuntimeOwner) {
    if (runtimeGeneration != owner.epoch || marmot() !== owner.runtime) {
        throw CancellationException("Setup runtime was replaced")
    }
}

private suspend fun setupReadyForActivation(
    client: AccountSetupClient,
    isMountCurrent: () -> Boolean,
): Boolean =
    if (!isMountCurrent()) {
        false
    } else {
        client.snapshot()?.let { snapshot ->
            isMountCurrent() && snapshot.ready && !snapshot.cancellationPending
        } ?: false
    }

private fun requireSetupAction(
    current: Boolean,
    message: String,
) {
    if (!current) throw CancellationException(message)
}

/** Holds Compose-backed setup eligibility sets and invalidates backup scheduling on every state transition. */
internal class AccountSetupEligibilityState {
    private var pending by mutableStateOf(emptySet<String>())
    private var recoveryRequired by mutableStateOf(emptySet<String>())
    private var readFailed by mutableStateOf(emptySet<String>())

    fun needsRecovery(account: String): Boolean = synchronized(this) { account in recoveryRequired }

    fun eligible(account: AccountSummaryFfi): Boolean =
        synchronized(this) {
            account.label !in pending && account.label !in recoveryRequired
        }

    fun isReadFailed(account: String): Boolean = synchronized(this) { account in readFailed }

    fun backupScheduleEligibility(account: AccountSummaryFfi): Boolean? =
        synchronized(this) {
            when {
                account.label in readFailed -> null
                account.label in pending || account.label in recoveryRequired -> false
                else -> true
            }
        }

    fun markReadFailed(account: String) {
        updateEligibility(nextPending = { it + account }, nextReadFailed = { it + account })
    }

    fun markRecoveryRequired(account: String) =
        updateEligibility(
            nextPending = { it - account },
            nextRecoveryRequired = { it + account },
            nextReadFailed = { it - account },
        )

    fun clearRecoveryRequired(account: String) {
        updateEligibility(nextRecoveryRequired = { it - account })
    }

    fun markPending(account: String) {
        updateEligibility(nextPending = { it + account }, nextReadFailed = { it - account })
    }

    fun markReady(account: String) {
        updateEligibility(nextPending = { it - account }, nextReadFailed = { it - account })
    }

    fun updateEligibility(
        nextPending: (Set<String>) -> Set<String> = { it },
        nextRecoveryRequired: (Set<String>) -> Set<String> = { it },
        nextReadFailed: (Set<String>) -> Set<String> = { it },
    ) {
        val changed =
            synchronized(this) {
                val updatedPending = nextPending(pending)
                val updatedRecovery = nextRecoveryRequired(recoveryRequired)
                val updatedFailed = nextReadFailed(readFailed)
                val diff =
                    pending != updatedPending ||
                        recoveryRequired != updatedRecovery ||
                        readFailed != updatedFailed
                pending = updatedPending
                recoveryRequired = updatedRecovery
                readFailed = updatedFailed
                diff
            }
        if (changed) HistoryBackupScheduleSignals.invalidate()
    }
}
