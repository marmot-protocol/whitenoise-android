package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingOptionsFfi
import dev.ipf.marmotkit.OnboardingSingleDeviceNoticeFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.PendingAmberReconnectSelection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.appStateDebug
import dev.ipf.whitenoise.android.state.discoveryRelaysFor
import dev.ipf.whitenoise.android.state.foundOtherInstallation
import dev.ipf.whitenoise.android.state.markRemoteSignerPairingEndedIfPresent
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.whiteNoiseInboxRelays
import dev.ipf.whitenoise.android.state.whiteNoiseNip65Relays
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
    internal val appStateForSetup: WhiteNoiseAppState get() = app
    internal val eligibilityState = AccountSetupEligibilityState()
    internal val readRetry = AccountSetupReadRetry(this, scope)
    private val commands = Commands()

    /** Account-scoped setup eligibility returned from one runtime generation. */
    internal data class AccountsState(
        val pending: Set<String>,
        val recoveryRequired: Set<String>,
        val readFailed: Set<String> = emptySet(),
        val ready: Set<String> = emptySet(),
        val runtimeGeneration: Int? = null,
        val runtime: MarmotInterface? = null,
        val invalidationEpoch: Long? = null,
    )

    /** Rebuilds eligibility exclusively from MDK's persisted setup state. */
    suspend fun accountsState(accounts: List<AccountSummaryFfi>): AccountsState {
        val owner = app.setupRuntimeOwner()
        val startEpoch = eligibilityState.invalidationEpoch
        return app.marmotIo {
            val recovery = mutableSetOf<String>()
            val pending = mutableSetOf<String>()
            val failed = mutableSetOf<String>()
            val ready = mutableSetOf<String>()
            accounts.forEach { account ->
                val accountRef = account.label
                val keys = accountSummaryKeys(account)
                val recoveryRead = runCatchingCancellable { onboardingRecoveryRequired(accountRef) }
                if (recoveryRead.isFailure) {
                    pending += keys
                    failed += keys
                    appStateDebug {
                        "onboarding recovery-state read failed for ${accountRef.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                    }
                    return@forEach
                }
                if (recoveryRead.getOrThrow()) {
                    recovery += keys
                    return@forEach
                }
                val snapshotRead = runCatchingCancellable { onboardingSnapshot(accountRef) }
                if (snapshotRead.isFailure) {
                    pending += keys
                    failed += keys
                    appStateDebug {
                        "onboarding checkpoint read failed for ${accountRef.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                    }
                    return@forEach
                }
                if (snapshotRead.getOrNull()?.requiresSetup() == true) {
                    pending += keys
                } else {
                    ready += keys
                }
            }
            AccountsState(
                pending = pending,
                recoveryRequired = recovery,
                readFailed = failed,
                ready = ready,
                runtimeGeneration = owner.epoch,
                runtime = owner.runtime,
                invalidationEpoch = startEpoch,
            )
        }
    }

    /** Publishes eligibility together with the account list after its stale-read guard accepts both. */
    fun acceptAccounts(state: AccountsState) {
        val matchesRuntime =
            state.runtimeGeneration != null &&
                state.runtime != null &&
                state.runtimeGeneration == app.runtimeGeneration &&
                state.runtime === app.marmotOrNull()
        updateEligibility(
            nextPending = { state.pending },
            nextRecoveryRequired = { state.recoveryRequired },
            nextReadFailed = { state.readFailed },
            confirmedReady = if (matchesRuntime) state.ready else emptySet(),
            confirmedRuntimeGeneration = if (matchesRuntime) state.runtimeGeneration else null,
            confirmedRuntime = if (matchesRuntime) state.runtime else null,
            expectedEpoch = state.invalidationEpoch,
        )
        readRetry.restart()
    }

    /** Whether MDK requires explicit destructive recovery before this account can resume setup. */
    fun needsRecovery(account: String): Boolean = eligibilityState.needsRecovery(account, accountKeys(account))

    /** Pending accounts stay visible in the picker but are excluded from normal background work. */
    fun eligible(account: AccountSummaryFfi): Boolean = eligibilityState.eligible(account)

    /**
     * Imports only local identity material and then mounts the saved preflight route. [selectedRelaysOnly] keeps
     * the account's setup off public indexers, and MDK saves it with the account for every later retry. A restricted
     * sign-in — or a fresh attempt opened for an account MDK already keeps restricted — replaces the saved discovery
     * list on that mount's first run.
     */
    suspend fun begin(
        nsec: String,
        mayBegin: () -> Boolean = { true },
        selectedRelaysOnly: Boolean = false,
    ): OnboardingSnapshotFfi {
        val owner = app.setupRuntimeOwner()
        val (snapshot, replaceSavedDiscovery) =
            app.withAccountLifetime {
                app.requireSetupOwner(owner)
                if (!mayBegin()) throw CancellationException("Setup action was replaced")
                prepareBeforeCheckpointPersistence()
                // Once MDK may persist the checkpoint, cancellation must not skip publishing it as pending.
                withContext(NonCancellable) {
                    val options = setupOptions(selectedRelaysOnly)
                    val (created, savedRestricted) =
                        withContext(Dispatchers.IO) {
                            val started = owner.runtime.beginOnboarding(nsec, options)
                            val restricted =
                                selectedRelaysOnly || owner.runtime.savedSelectedRelaysOnly(started.accountIdHex)
                            started to restricted
                        }
                    markPendingForAccount(created.accountIdHex)
                    val shouldReplace = selectedRelaysOnly || (savedRestricted && created.isFreshSetupAttempt())
                    created to shouldReplace
                }
            }
        commands.open(snapshot, owner, mayBegin, replaceSavedDiscovery = replaceSavedDiscovery)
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
        allowConfirmedReadyFastPath: Boolean = false,
        mayRoute: () -> Boolean = { true },
    ): Boolean {
        if (!mayRoute() || needsRecovery(account)) return true
        val owner = app.setupRuntimeOwner()
        return if (allowConfirmedReadyFastPath && isConfirmedReadyForSwitch(account, owner)) {
            false
        } else {
            runLiveSetupRouteCheck(account, owner, openPendingSetup, mayRoute)
        }
    }

    /** Replaces an unreadable checkpoint only after the onboarding UI's explicit acknowledgement. */
    suspend fun recover(
        account: String,
        mayRecover: () -> Boolean = { true },
    ): Boolean {
        eligibilityState.invalidateReadyKeys(accountKeys(account))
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
    suspend fun open(snapshot: OnboardingSnapshotFfi) {
        val owner = app.setupRuntimeOwner()
        val replaceSavedDiscovery = owner.runtime.shouldReplaceDiscoveryOnResume(snapshot)
        commands.open(snapshot, owner, replaceSavedDiscovery = replaceSavedDiscovery)
    }

    /**
     * External signer setup keeps its producer receipt and original selection across controller draining.
     * [replaceSavedDiscovery] marks a restricted sign-in or a fresh restricted mount whose first run narrows the saved
     * discovery list.
     */
    internal suspend fun open(
        snapshot: OnboardingSnapshotFfi,
        runtime: MarmotInterface,
        epoch: Int,
        replaceSavedDiscovery: Boolean = false,
        mayMount: () -> Boolean,
    ) = commands.open(snapshot, SetupRuntimeOwner(runtime, epoch), mayMount, replaceSavedDiscovery)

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
        private val offerTracker = SingleDeviceOfferTracker()

        /**
         * Drains any prior setup controller and mounts one bound to [snapshot], [owner], and [mayMount].
         * [replaceSavedDiscovery] is set for a restricted sign-in or a fresh attempt of an already restricted account.
         */
        suspend fun open(
            snapshot: OnboardingSnapshotFfi,
            owner: SetupRuntimeOwner,
            mayMount: () -> Boolean = { true },
            replaceSavedDiscovery: Boolean = false,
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
                markPendingForAccount(account)
                val isMountCurrent = {
                    generation == token &&
                        app.runtimeGeneration == runtimeGeneration &&
                        app.marmot() === runtime &&
                        mayMount()
                }
                val client = mountClient(owner, account, isMountCurrent, replaceSavedDiscovery)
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
                        onBeforeAutoAcknowledgeSingleDevice = { notice ->
                            offerTracker.beforeAutoAck(
                                token,
                                DeviceLinkOffers.shared(app.appContext),
                                account,
                                notice,
                            )
                        },
                    ).apply { signerApproval = SetupSignerApprovalPort(app, runtime, account, isMountCurrent) }
                if (app.phase == AppPhase.Bootstrapping) onPhaseChange(AppPhase.Onboarding)
            }
            controller?.reconnect()
        }

        /**
         * The native setup boundary for one mount of [account]; [replaceSavedDiscovery] narrows the saved discovery
         * list on the first run.
         */
        private fun mountClient(
            owner: SetupRuntimeOwner,
            account: String,
            isMountCurrent: () -> Boolean,
            replaceSavedDiscovery: Boolean,
        ): MarmotAccountSetupClient {
            val pendingAmberReconnect = PendingAmberReconnectSelection()
            return MarmotAccountSetupClient(
                owner.runtime,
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
                reconnectSigner = { reconnectSigner(owner.runtime, account, isMountCurrent, pendingAmberReconnect) },
                replaceSavedDiscovery = replaceSavedDiscovery,
            )
        }

        suspend fun drain(): Long {
            val token = ++generation
            offerTracker.reset()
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
                offerTracker.onFinish(token, DeviceLinkOffers.shared(app.appContext), client, account)
                scope.launch { if (generation == token) close() }
            }
            return activated
        }
    }
}

/** Coordinates durable Stage 5 link-offer persistence with post-activation finish. */
internal class SingleDeviceOfferTracker {
    private var persistedOfferToken: Long? = null

    fun reset() {
        persistedOfferToken = null
    }

    suspend fun beforeAutoAck(
        token: Long,
        offers: DeviceLinkOffers,
        account: String,
        notice: OnboardingSingleDeviceNoticeFfi,
    ): Boolean {
        if (!linkedDevicesAvailable()) return true
        val otherInstallation = foundOtherInstallation(notice)
        val saved = withContext(Dispatchers.IO) { offers.recordSignInSync(account, otherInstallation) }
        if (saved && otherInstallation) persistedOfferToken = token
        return saved
    }

    suspend fun onFinish(
        token: Long,
        offers: DeviceLinkOffers,
        client: AccountSetupClient,
        account: String,
    ) {
        if (persistedOfferToken == token || !linkedDevicesAvailable()) return
        if (offers.stage(account) != null) return
        val notice = runCatchingCancellable { client.snapshot() }.getOrNull()?.singleDeviceNotice ?: return
        if (!foundOtherInstallation(notice)) return
        withContext(Dispatchers.IO) { offers.recordSignInSync(account, true) }
    }
}

/** A cancelled or unfinished checkpoint can never certify chat readiness. */
internal fun OnboardingSnapshotFfi.requiresSetup(): Boolean = !ready || cancellationPending

/** Records a warm return for the active setup after the host backgrounds. */
internal fun WhiteNoiseAppState.recordAccountSetupBackground() {
    accountSetup.controller?.foregroundRetry?.onBackgrounded()
}

/**
 * Discover existing Nostr lists from our messaging relays, the account's own and, unless [selectedRelaysOnly] or
 * [restrictDiscovery] keeps the account off them, the public indexers before offering additive defaults. Approved
 * repairs also publish to these discovery relays, so an unrestricted setup must keep the indexers in the list. MDK
 * never lifts a saved restriction for a later `false`.
 */
internal fun setupOptions(
    selectedRelaysOnly: Boolean = false,
    restrictDiscovery: Boolean = selectedRelaysOnly,
) = OnboardingOptionsFfi(
    defaultRelays = whiteNoiseNip65Relays,
    discoveryRelays = discoveryRelaysFor(selectedRelaysOnly || restrictDiscovery),
    inboxRelays = whiteNoiseInboxRelays,
    selectedRelaysOnly = selectedRelaysOnly,
)

private data class SetupRuntimeOwner(
    val runtime: MarmotInterface,
    val epoch: Int,
)

/** Applies an atomic setup-eligibility update. */
@Suppress("LongParameterList") // Carries the atomic eligibility transition and epoch guard in one call.
internal fun AccountSetupCoordinator.updateEligibility(
    nextPending: (Set<String>) -> Set<String> = { it },
    nextRecoveryRequired: (Set<String>) -> Set<String> = { it },
    nextReadFailed: (Set<String>) -> Set<String> = { it },
    confirmedReady: Set<String>? = null,
    confirmedRuntimeGeneration: Int? = null,
    confirmedRuntime: MarmotInterface? = null,
    invalidateConfirmedReady: Set<String> = emptySet(),
    bumpInvalidationEpoch: Boolean = false,
    expectedEpoch: Long? = null,
) {
    eligibilityState.applyEligibilityUpdate(
        nextPending = nextPending,
        nextRecoveryRequired = nextRecoveryRequired,
        nextReadFailed = nextReadFailed,
        confirmedReady = confirmedReady,
        confirmedRuntimeGeneration = confirmedRuntimeGeneration,
        confirmedRuntime = confirmedRuntime,
        invalidateConfirmedReady = invalidateConfirmedReady,
        bumpInvalidationEpoch = bumpInvalidationEpoch,
        expectedEpoch = expectedEpoch,
    )
}

/** Returns true when [account] is signed in and already confirmed ready for [owner] without pending setup. */
private fun AccountSetupCoordinator.isConfirmedReadyForSwitch(
    account: String,
    owner: SetupRuntimeOwner,
): Boolean {
    val keys = accountKeys(account)
    return controller?.account !in keys &&
        appStateForSetup.accounts.firstOrNull { it.label == account }?.signedOut == false &&
        eligibilityState.isConfirmedReady(account, owner.epoch, owner.runtime, keys)
}

/** Runs the authoritative MDK onboarding recovery and checkpoint reads when the ready fast path does not apply. */
private suspend fun AccountSetupCoordinator.runLiveSetupRouteCheck(
    account: String,
    owner: SetupRuntimeOwner,
    openPendingSetup: Boolean,
    mayRoute: () -> Boolean,
): Boolean {
    /** Cancels once the runtime is replaced, and reports whether a newer selection retired this route. */
    fun superseded(): Boolean {
        appStateForSetup.requireSetupOwner(owner)
        return !mayRoute()
    }
    val startEpoch = eligibilityState.invalidationEpoch
    val recoveryRead =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { owner.runtime.onboardingRecoveryRequired(account) }
        }
    return when {
        superseded() -> true

        recoveryRead.isFailure -> {
            markReadFailedForAccount(account)
            appStateDebug {
                "onboarding recovery-state read failed for ${account.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
            }
            true
        }

        recoveryRead.getOrThrow() -> {
            markRecoveryRequiredForAccount(account)
            true
        }

        else -> {
            val keys = accountKeys(account)
            updateEligibility(nextRecoveryRequired = { it - keys })
            val snapshotRead =
                withContext(Dispatchers.IO) {
                    runCatchingCancellable { owner.runtime.onboardingSnapshot(account) }
                }
            val snapshot = snapshotRead.getOrNull()
            when {
                superseded() -> true

                snapshotRead.isFailure -> {
                    markReadFailedForAccount(account)
                    appStateDebug {
                        "onboarding checkpoint read failed for ${account.take(ACCOUNT_LOG_PREFIX_LENGTH)}"
                    }
                    true
                }

                snapshot?.requiresSetup() == true -> {
                    if (openPendingSetup) {
                        val replaceSavedDiscovery = owner.runtime.shouldReplaceDiscoveryOnResume(snapshot)
                        if (!superseded()) {
                            open(snapshot, owner.runtime, owner.epoch, replaceSavedDiscovery, mayMount = mayRoute)
                        }
                    } else {
                        markPendingForAccount(account)
                    }
                    true
                }

                else -> {
                    markReadyForAccount(account, owner.epoch, owner.runtime, expectedEpoch = startEpoch)
                    false
                }
            }
        }
    }
}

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
