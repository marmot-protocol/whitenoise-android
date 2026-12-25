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
    requestShortcutRefills { delayMs }
}

/**
 * Requeues an invalidated shortcut if the changed account is still an inactive shortcut on Main. Every account keeps
 * its own gap between reads; those that are still prepared are not read.
 */
internal fun WhiteNoiseAppState.scheduleShortcutWarmupForChangedAccount(accountRef: String) {
    mutationsScope.launch {
        if (accountRef in warmShortcutRefs()) {
            requestShortcutRefills { shortcutSwitchWarmCache.refills.delayAfterChange(it, SHORTCUT_WARM_IDLE_DELAY_MS) }
        }
    }
}

/** Requests a refill for each current shortcut account after the delay [delayMsFor] gives it. */
private fun WhiteNoiseAppState.requestShortcutRefills(delayMsFor: (String) -> Long) {
    if (!canRunBackgroundWarmup()) return
    for (accountRef in warmShortcutRefs()) {
        shortcutSwitchWarmCache.refills.request(mutationsScope, accountRef, delayMsFor(accountRef)) {
            refillShortcut(it)
        }
    }
}

/** Prepares [accountRef] once notification opens and catch-up are done, if it is still an inactive shortcut. */
private suspend fun WhiteNoiseAppState.refillShortcut(accountRef: String) {
    notificationOpenPriority.awaitShortcutWarmupPriority()
    currentCoroutineContext().ensureActive()
    if (accountRef in warmShortcutRefs()) warmShortcutAccountSnapshot(accountRef)
}

/** The current bounded set of shortcut accounts that speculative reads are limited to. */
private fun WhiteNoiseAppState.warmShortcutRefs(): List<String> {
    val candidates = quickSwitchAvatarAccounts().take(MAX_TOP_BAR_OTHER_ACCOUNTS)
    return candidates.map { it.label }
}
