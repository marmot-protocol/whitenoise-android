package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val SHORTCUT_WARM_IDLE_DELAY_MS = 1_500L

/** Reopens foreground work after App Lock finishes evaluating or unlocks. */
internal fun WhiteNoiseAppState.resumeForegroundWorkAfterAppLock() {
    if (!appInForeground) return
    initializedConversationDictation()?.onAppForegrounded()
    scheduleShortcutAccountSwitchWarmup()
    warmStoredPicturesOfCurrentChats(activeAccountRef)
}

/** Preserves notification tap priority and offers the shortcut refill after catch-up admission. */
internal fun WhiteNoiseAppState.scheduleForegroundMaintenance() {
    notificationOpenPriority.runOrDeferForegroundMaintenance(mutationsScope, { appInForeground }) {
        refreshLocalNotificationPermission()
        localNotificationPresenter.reconcileNotificationGroup()
        notificationDelivery.refreshNotificationBatteryPolicyInBackground()
        refillForegroundDisplayAvatars()
        notificationOpenPriority.launchForegroundCatchUp(notificationScope) { catchUpAfterForegroundActivation() }
        scheduleShortcutAccountSwitchWarmup()
        scheduleForegroundDisplayThumbnailReconciliation()
        notificationScope.launch { notificationDelivery.reconcileNotificationDeliveryMode() }
        notificationScope.launch { refreshAppUpdateIfStale(notifyIfNewer = false) }
        refreshAppSelfUpdateInstallPermission()
    }
}

/**
 * Schedules a low-priority idle warmup for up to [MAX_TOP_BAR_OTHER_ACCOUNTS] quick-switch accounts so their
 * first interactive tap hits the warm transient cache without stalling startup or active switch frames.
 */
internal fun WhiteNoiseAppState.scheduleShortcutAccountSwitchWarmup(delayMs: Long = SHORTCUT_WARM_IDLE_DELAY_MS) {
    if (!canRunBackgroundWarmup() || quickSwitchAvatarAccounts().isEmpty()) return
    val capturedRuntime = runtimeGeneration
    shortcutSwitchWarmCache.requestWarmup(mutationsScope, delayMs) {
        for (candidate in quickSwitchAvatarAccounts().take(MAX_TOP_BAR_OTHER_ACCOUNTS)) {
            notificationOpenPriority.awaitShortcutWarmupPriority()
            currentCoroutineContext().ensureActive()
            if (!canRunBackgroundWarmup() || runtimeGeneration != capturedRuntime) return@requestWarmup
            if (isWarmShortcutCandidate(candidate.label)) warmShortcutAccountSnapshot(candidate.label)
        }
    }
}

/** Requeues an invalidated shortcut if the changed account is still an inactive shortcut on Main. */
internal fun WhiteNoiseAppState.scheduleShortcutWarmupForChangedAccount(accountRef: String) {
    mutationsScope.launch {
        if (isWarmShortcutCandidate(accountRef)) {
            scheduleShortcutAccountSwitchWarmup()
        }
    }
}

/** Limits speculative reads to the current bounded set of shortcut accounts. */
private fun WhiteNoiseAppState.isWarmShortcutCandidate(accountRef: String): Boolean =
    quickSwitchAvatarAccounts().take(MAX_TOP_BAR_OTHER_ACCOUNTS).any { it.label == accountRef }
