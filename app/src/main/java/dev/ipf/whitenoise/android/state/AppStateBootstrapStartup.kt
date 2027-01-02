@file:Suppress("TooManyFunctions") // Cohesive startup bootstrap and post-start completion helpers.

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.notifications.renameNotificationChannels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Overlaps notification channel/permission setup with native client construction and privacy
 * configuration, joining before Marmot.start() so no passive MDK broadcast precedes tray readiness.
 */
internal suspend fun WhiteNoiseAppState.startBootstrapWithNotificationSetup(run: suspend () -> AppMarmotRuntime) {
    coroutineScope {
        val notificationPlatformSetup =
            async {
                startupPerformance.stage(PerformancePhase.NOTIFICATION_PLATFORM_SETUP) {
                    withContext(Dispatchers.Default) {
                        localNotificationPresenter.ensureChannels()
                        // The language can change while no process is running to hear about it.
                        renameNotificationChannels(appContext)
                    }
                    refreshLocalNotificationPermission()
                }
            }
        pendingNotificationPlatformSetup = notificationPlatformSetup
        try {
            run()
        } finally {
            pendingNotificationPlatformSetup = null
        }
    }
}

/**
 * Starts the notification runtime and drains pending push-wake message catch-up before
 * non-urgent push-token sync and settings refreshes, while still completing both before returning.
 */
internal suspend fun WhiteNoiseAppState.ensureNotificationRuntimeStartedImpl(): Boolean =
    withMaintenanceWakeLease {
        if (!bootstrapCompleted) {
            bootstrap()
            val receiverReady = bootstrapCompleted && notificationReceiverActive.value
            if (!receiverReady) throw receiverUnavailable()
            return@withMaintenanceWakeLease drainPushWakeCatchUpBeforeSync()
        }
        refreshLocalNotificationPermission()
        if (!awaitNotificationReceiverForStartupWithin(notificationReceiverTimeoutMillis())) throw receiverUnavailable()
        if (accounts.isEmpty()) refreshAccounts()
        val catchUpSucceeded = pushWakeRecovery.drainPendingPushWakeCatchUpIfNeeded()
        refreshLocalNotificationSettings()
        pushWakeRecovery.drainPendingNativePushRegistrationSyncIfNeeded()
        catchUpSucceeded
    }

/**
 * Ensures the native runtime and account inventory are ready for a notification quick action
 * (Mark read, Reply, or Quick-react). On a warm process where bootstrap already completed and
 * accounts are loaded, returns immediately without blocking on push-wake drains or
 * `refreshLocalNotificationSettings()` FFI.
 */
internal suspend fun WhiteNoiseAppState.ensureNotificationActionRuntimeReady() {
    if (bootstrapCompleted && accounts.isNotEmpty() && marmotOrNull() != null) return
    ensureNotificationRuntimeStarted()
}

/** Starts push catch-up with the drain waiter armed while holding a maintenance wake lease. */
internal suspend fun WhiteNoiseAppState.ensureNotificationPushDrainImpl(timeoutMs: Long): Boolean =
    withMaintenanceWakeLease {
        awaitNotificationPushDrain(
            sequenceBeforeStart = notificationDrainSequence.get(),
            notificationDrainSignals = notificationDrainSignals,
            timeoutMs = timeoutMs,
            startRuntime = ::ensureNotificationRuntimeStarted,
            keepConnected = { backgroundConnectionEnabled },
        ).also { if (it) downloads.receiptDownloads.awaitPushShare() }
    }

/** Drains pending push-wake catch-up before native push registration sync and returns the catch-up result. */
private suspend fun WhiteNoiseAppState.drainPushWakeCatchUpBeforeSync(): Boolean {
    val catchUpSucceeded = pushWakeRecovery.drainPendingPushWakeCatchUpIfNeeded()
    pushWakeRecovery.drainPendingNativePushRegistrationSyncIfNeeded()
    return catchUpSucceeded
}

/**
 * Runs local migrations, voice-draft eviction resume, draft editor reconciliation, and external
 * signer re-registration concurrently, then joins all four before activating the account so
 * AppPhase.Ready never exposes unreconciled drafts. External-signer restoration follows native startup and
 * settles before the account opens.
 */
internal suspend fun WhiteNoiseAppState.runStartupPreActivationPhases(refreshedAccounts: List<AccountSummaryFfi>) {
    coroutineScope {
        val localState = async { restoreStartupLocalState(refreshedAccounts) }
        val voiceDraftCleanup = async(Dispatchers.IO) { voiceDraftEvictions }
        val draftReconciliation =
            async {
                startupPerformance.stage(PerformancePhase.DRAFT_RECONCILIATION) {
                    messageDraftRepository.reconcileEditorState(editorSourceStore).onFailure {
                        val message = it.readableMessage()
                        appStateDebug(it) { "photo editor reconciliation deferred: $message" }
                    }
                }
            }
        val externalSignerRegistration =
            if (accounts.isNotEmpty()) {
                // Retained Amber profiles still need their callbacks when the user later chooses Continue.
                async {
                    startupPerformance.stage(PerformancePhase.EXTERNAL_SIGNER_REGISTRATION) {
                        reregisterExternalSigners()
                    }
                }
            } else {
                null
            }
        localState.await()
        // VoiceDraftEvictionCleanup confines its fence and worker state to the main thread.
        voiceDraftCleanup.await().resume()
        draftReconciliation.await()
        externalSignerRegistration?.await()
        syncMaintenanceAccounts(accounts)
    }
}

/** Startup account and preload policy selected for one cold bootstrap pass. */
internal data class StartupActivationTarget(
    val account: AccountSummaryFfi,
    val preloadPolicy: AccountSwitchPreloadPolicy,
)

/**
 * Selects the cold-start account to activate and its preload policy. When a plain message
 * notification launched the app and App Lock is not active, activates the notification's target
 * account directly with target-first preloading instead of hydrating the previous account's full
 * chat list first (#5229).
 */
internal fun WhiteNoiseAppState.resolveStartupActivationTargets(prior: String? = null): List<StartupActivationTarget> {
    val coldTarget =
        notificationOpenPriority.eligibleColdStartMessageTarget(
            target = notificationOpenPriority.consumeColdStartTarget(),
            appLockRequired = appLock.required,
            appLockScreenVisible = appLock.screenVisible,
            appLockEvaluationPending = appLock.evaluationPending,
        )
    val preferred =
        (coldTarget?.accountRef ?: prior)?.let { label ->
            accounts.firstOrNull { it.label == label && !it.signedOut && accountSetup.eligible(it) }
        }
    if (preferred == null) abandonStartupNotificationRowPrefetch()
    val restored = startupAccount()
    val initial = preferred ?: restored ?: return emptyList()
    val signingAlternates =
        (listOfNotNull(restored) + accounts)
            .filter { it.isSignedInSigningAccount() && accountSetup.eligible(it) }
    val ordered = listOf(initial) + signingAlternates
    return ordered.distinctBy(AccountSummaryFfi::label).map { account ->
        val preloadPolicy =
            if (account.label == preferred?.label) {
                AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST
            } else {
                AccountSwitchPreloadPolicy.STARTUP_RESTORATION
            }
        StartupActivationTarget(account, preloadPolicy)
    }
}

/** Tries another ready profile if account-scoped setup or wipe cleanup blocks startup. */
internal suspend fun WhiteNoiseAppState.activateStartupAccount(
    targets: List<StartupActivationTarget>,
    awaitPostActivationWork: suspend () -> Unit,
) {
    var blockedSelection: Long? = null
    var wipeCleanupBlocked = false
    var releasedBeforePublication: Long? = null
    val candidates = targets.iterator()
    while (candidates.hasNext() && blockedSelection?.let(accountSwitchHandoff::isCurrent) != false) {
        val activationTarget = candidates.next()
        val target = activationTarget.account.label
        val requireSigning = blockedSelection != null
        val restoringProfile = activationTarget.preloadPolicy == AccountSwitchPreloadPolicy.STARTUP_RESTORATION
        val stillSignedIn = { startupTargetIsAvailable(target, requireSigning) }
        if (stillSignedIn()) {
            val publication = StartupAccountPublication(this, activationTarget.account)
            var blockedAttempt: Long? = null
            // Mount the shell on local activation before profile, push, notification and unread warmup.
            val activated =
                setActiveAccount(
                    label = target,
                    deferUnreadRefresh = true,
                    shouldActivate = stillSignedIn,
                    preloadPolicy = activationTarget.preloadPolicy,
                    awaitPostActivationWork = awaitPostActivationWork,
                    expectedSelection = blockedSelection,
                    onWipeCleanupBlocked = {
                        blockedAttempt = it
                        wipeCleanupBlocked = true
                    },
                    onSetupUnavailable = { blockedAttempt = it },
                    openPendingSetup = restoringProfile && !requireSigning,
                    publication = publication,
                )
            releasedBeforePublication = publication.rejectedSelection
            when {
                blockedAttempt != null -> blockedSelection = blockedAttempt
                activated -> return
                releasedBeforePublication == null && accountSetup.controller != null -> {
                    firstRunChats.complete(target)
                    return
                }
                else -> break
            }
        }
    }
    val rejectedSelection = releasedBeforePublication
    if (rejectedSelection != null) {
        resumeStartupWithCurrentAccounts(targets, rejectedSelection, awaitPostActivationWork)
    } else {
        finishStartupActivation(blockedSelection, wipeCleanupBlocked, awaitPostActivationWork)
    }
}

/** Finishes setup fallback or waits for the newer explicit selection to land. */
private suspend fun WhiteNoiseAppState.finishStartupActivation(
    blockedSelection: Long?,
    wipeCleanupBlocked: Boolean,
    awaitPostActivationWork: suspend () -> Unit,
) {
    if (blockedSelection?.let(accountSwitchHandoff::isCurrent) == true) {
        if (wipeCleanupBlocked) throw AccountWipeCleanupPending()
        completeStartupWithoutAccount()
    } else {
        // Let the newer selection finish its local projection before interpreting its landing.
        accountSwitchHandoff.awaitPendingLanding()
        check(startupLandingPublished()) { "startup account activation did not complete" }
        awaitPostActivationWork()
    }
}

/** Revalidates the target of an account switch admitted while stored chats are open during native startup. */
internal fun WhiteNoiseAppState.storedStartupSwitchPublication(
    label: String,
    onRefused: ((Long) -> Unit)? = null,
): AccountSessionPublication? {
    if (!nativeStart.openedStoredChats) return null
    val target = accounts.firstOrNull { it.label == label } ?: return null
    return StartupAccountPublication(this, target, ownsStartupInventory = false, onRefused = onRefused)
}

/** Applies stored-start validation to requests that bypass [WhiteNoiseAppState.setActiveAccount]. */
internal fun WhiteNoiseAppState.withStoredStartupSwitchPublication(request: AccountSessionActivationRequest) =
    request.copy(publication = storedStartupSwitchPublication(request.label, request.onStoredStartupRefused))

/** Refreshes inventory after native start and keeps a prepared projection only for the same eligible account. */
private class StartupAccountPublication(
    private val appState: WhiteNoiseAppState,
    private val account: AccountSummaryFfi,
    private val ownsStartupInventory: Boolean = true,
    private val onRefused: ((Long) -> Unit)? = null,
) : AccountSessionPublication {
    private var refreshed = false
    var rejectedSelection: Long? = null
        private set

    /** An inventory refresh is unnecessary when startup has settled it or native start is still pending. */
    override fun ready(): Boolean = refreshed || !appState.nativeStart.needsPostStartInventory()

    /** Refreshes the inventory if required, even when the projection predates native readiness. */
    override suspend fun prepare(generation: Long): Boolean {
        if (!ready()) {
            if (ownsStartupInventory) {
                appState.finishNativeStart()
                appState.replaceStoredStartupAccounts()
            } else if (!refreshSwitchInventory()) {
                onRefused?.invoke(generation)
                return false
            }
            refreshed = true
        }
        return canPublish(generation)
    }

    /** Rechecks the same identity and current setup eligibility even when no refresh is needed. */
    override fun canPublish(generation: Long): Boolean {
        val stillEligible =
            appState.accounts.any {
                it.label == account.label &&
                    it.accountIdHex == account.accountIdHex &&
                    !it.signedOut &&
                    !it.unlinked &&
                    appState.accountSetup.eligible(it)
            }
        if (!stillEligible) {
            rejectedSelection = generation
            onRefused?.invoke(generation)
        }
        return stillEligible
    }

    /**
     * Reads the account inventory after native success.
     * Startup owns failure and retirement of the displayed account.
     */
    private suspend fun refreshSwitchInventory(): Boolean {
        val runtime = appState.marmotOrNull() ?: return false
        if (appState.nativeStart.result().isFailure || appState.marmotOrNull() !== runtime) return false
        return runCatchingException {
            appState.refreshUntilAccountSnapshotAccepted()
            appState.marmotOrNull() === runtime
        }.onFailure { failure ->
            appStateDebug(failure) { "post-start switch account refresh failed" }
        }.getOrDefault(false)
    }
}

/** The target ended during its initial projection. Select from the account inventory already refreshed. */
private suspend fun WhiteNoiseAppState.resumeStartupWithCurrentAccounts(
    targets: List<StartupActivationTarget>,
    rejectedSelection: Long,
    awaitPostActivationWork: suspend () -> Unit,
) {
    accountSwitchHandoff.awaitPendingLanding()
    if (!accountSwitchHandoff.isCurrent(rejectedSelection) && startupLandingPublished()) {
        awaitPostActivationWork()
    } else {
        val notificationAccount =
            targets.firstOrNull { it.preloadPolicy == AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST }
        openStartupAccount(awaitPostActivationWork, notificationAccount?.account?.label)
    }
}

/** Revalidates a candidate against the current account list before claiming startup selection. */
private fun WhiteNoiseAppState.startupTargetIsAvailable(
    label: String,
    requireSigning: Boolean,
): Boolean =
    accounts.any {
        it.label == label &&
            !it.signedOut &&
            (!requireSigning || (it.isSignedInSigningAccount() && accountSetup.eligible(it)))
    }

/**
 * Whether startup ends on a screen of the current accounts. An account setup is one in every phase. Chats already open
 * before native start ended are none when that start signed their account out.
 */
private fun WhiteNoiseAppState.startupLandingPublished(): Boolean =
    accountSetup.controller != null ||
        when (phase) {
            AppPhase.Ready -> accounts.any { it.label == activeAccountRef && !it.signedOut }
            else -> phase == AppPhase.Onboarding
        }

/**
 * Logs why startup failed and closes an account setup opened meanwhile. It is drawn above every phase, so it would
 * hide the error and Retry even when the runtime remains open after inventory failure.
 */
internal suspend fun WhiteNoiseAppState.leaveSetupOfFailedStartup(error: Throwable) {
    if (error is CancellationException) return
    appStateDebug(error) { "bootstrap failed: ${error.readableMessage()}" }
    drainFailedStartupSetup()
    pendingProfileSignUp?.retirePresentation()
    // A ready account can start loading while the previous setup subscription drains.
    accountSwitchHandoff.beginRequest()
}

/** Retire pending choices and bar new mounts before the first suspension, even if the runtime remains open. */
internal suspend fun WhiteNoiseAppState.drainFailedStartupSetup() {
    accountSetup.blockedUntilRetry = true
    accountSwitchHandoff.beginRequest()
    withContext(NonCancellable) { accountSetup.close() }
}

/** Finishes native start and leaves an account it ended before waiting for the notification receiver. */
internal suspend fun WhiteNoiseAppState.completeStartupAfterNativeStart() {
    finishNativeStart()
    val left = leaveAccountEndedByNativeStart(::completeStartupAfterNativeStart)
    if (!left) completeReceiverGatedStartup()
}

/**
 * Starts or joins bootstrap and returns once the app left [AppPhase.Bootstrapping], without waiting for native start.
 * Stored chats are readable from then on. Returning or cancelling only ends this wait, never the bootstrap itself.
 */
internal suspend fun WhiteNoiseAppState.awaitLocalReady() =
    coroutineScope {
        val bootstrap = launch { bootstrap() }
        // Polled: a process without a visible screen may not deliver snapshot change notifications.
        while (phase == AppPhase.Bootstrapping && !bootstrap.isCompleted) delay(LOCAL_READY_POLL_MILLIS)
        bootstrap.cancel()
    }

private const val LOCAL_READY_POLL_MILLIS = 16L
