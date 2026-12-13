package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * Starts the notification runtime and prioritizes pending push-wake message catch-up ahead of
 * non-urgent push-token sync and settings refreshes, while still completing both before returning.
 */
internal suspend fun WhiteNoiseAppState.ensureNotificationRuntimeStartedImpl(): Boolean {
    if (!bootstrapCompleted) {
        bootstrap()
        val receiverReady = bootstrapCompleted && notificationReceiverActive.value
        if (!receiverReady) throw receiverUnavailable()
        return drainPushWakeCatchUpAlongsideSync()
    }
    refreshLocalNotificationPermission()
    if (!awaitNotificationReceiverForStartupWithin(notificationReceiverTimeoutMillis())) throw receiverUnavailable()
    if (accounts.isEmpty()) refreshAccounts()
    return coroutineScope {
        val catchUp =
            async(start = CoroutineStart.UNDISPATCHED) { pushWakeRecovery.drainPendingPushWakeCatchUpIfNeeded() }
        val settingsAndSync =
            async {
                refreshLocalNotificationSettings()
                pushWakeRecovery.drainPendingNativePushRegistrationSyncIfNeeded()
            }
        settingsAndSync.await()
        catchUp.await()
    }
}

/** Drains pending push-wake catch-up alongside native push registration sync and returns the catch-up result. */
private suspend fun WhiteNoiseAppState.drainPushWakeCatchUpAlongsideSync(): Boolean =
    coroutineScope {
        val catchUp =
            async(start = CoroutineStart.UNDISPATCHED) { pushWakeRecovery.drainPendingPushWakeCatchUpIfNeeded() }
        val sync = async { pushWakeRecovery.drainPendingNativePushRegistrationSyncIfNeeded() }
        sync.await()
        catchUp.await()
    }

/**
 * Runs local migrations, voice-draft eviction resume, draft editor reconciliation, and external
 * signer re-registration concurrently, then joins all four before activating the account so
 * AppPhase.Ready never exposes unreconciled drafts or an unregistered signer.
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
internal fun WhiteNoiseAppState.resolveStartupActivationTarget(): StartupActivationTarget? {
    val coldTarget =
        notificationOpenPriority.eligibleColdStartMessageTarget(
            target = notificationOpenPriority.consumeColdStartTarget(),
            appLockRequired = appLock.required,
            appLockScreenVisible = appLock.screenVisible,
            appLockEvaluationPending = appLock.evaluationPending,
        )
    val preferred =
        coldTarget?.let { target ->
            accounts.firstOrNull { it.label == target.accountRef && !it.signedOut }
        }
    val account = preferred ?: startupAccount() ?: return null
    val preloadPolicy =
        if (preferred != null) {
            AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST
        } else {
            AccountSwitchPreloadPolicy.STARTUP_RESTORATION
        }
    return StartupActivationTarget(account = account, preloadPolicy = preloadPolicy)
}
