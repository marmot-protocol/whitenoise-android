package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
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
