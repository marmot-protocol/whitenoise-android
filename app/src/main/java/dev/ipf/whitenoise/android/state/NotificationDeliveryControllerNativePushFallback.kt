package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NativePushCapability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Migrates the active account while reporting unknown or background-owned state as incomplete. */
internal suspend fun NotificationDeliveryController.reconcileUnavailableNativePushFallback(
    capability: NativePushCapability,
    accountRefs: List<String>,
): Boolean {
    val fallbackOwner = captureNativePushFallbackOwner() ?: return false
    rememberPushBeforeFallback(fallbackOwner.runtime, accountRefs, capability.isAvailable) {
        // An open mode change decides for itself whether the connection stands in for Push.
        activeDeliveryModeTransactions.get() == 0 && ownsNativePushFallback(fallbackOwner)
    }
    val reconciled =
        nativePushFallback.reconcile(
            capability = capability,
            owner = fallbackOwner,
            accountRefs = accountRefs,
            bindings =
                NativePushFallbackBindings(
                    ownerIsCurrent = { owner ->
                        localNotificationPermissionGranted &&
                            localNotificationPresenter.canPostNotifications() &&
                            ownsNativePushFallback(owner)
                    },
                    readSettings = { request, account -> request.runtime.marmot.notificationSettings(account) },
                    publishActiveSettings = { localNotificationSettings = it },
                    publishPersistentConnectionEnabled = { backgroundConnectionEnabled = true },
                    removeFingerprint = { perAccountSyncedFingerprints.remove(it.accountRef) },
                    setNativePushDisabled = { it.runtime.marmot.setNativePushEnabled(it.accountRef, false) },
                    clearRegistration = this::clearPushRegistrationForOwnerLocked,
                    onFailure = { message -> appStateDebug { message } },
                ),
        )
    return reconciled
}

/**
 * Turns Firebase auto-init off once the fallback moved every account off native push, and ends the pending sync
 * only after that settled. A marker cleared and recorded again in one run would look like a new token and be
 * retried at once.
 */
internal suspend fun NotificationDeliveryController.settleUnavailableNativePushSync(
    accountRefs: List<String>,
    reconciled: Boolean,
) {
    val demand = disableFcmAutoInitWithoutNativeDemand(accountRefs)
    val unsettled = demand == NativePushDemand.None && fcmAutoInitWriteFailed.get()
    when {
        demand == NativePushDemand.Unknown || demand == null -> recordPendingRegistrationSync()
        reconciled && !unsettled ->
            withContext(pushWakeStorageDispatcher) { pushTokenStore.clearPendingNativePushRegistrationSync() }
    }
}

/** Captures the exact active account/runtime lifetime used by service readiness callbacks. */
internal fun NotificationDeliveryController.captureNativePushFallbackOwner(): NativePushFallbackOwner? =
    nativePushFallback.owner(
        activeAccountRef,
        marmotRuntime,
        runtimeGeneration,
        accountSwitchHandoff.capture(),
    )

/** Rejects suspended fallback work after an account switch or runtime replacement. */
@Suppress("MaxLineLength")
internal fun NotificationDeliveryController.ownsNativePushFallback(owner: NativePushFallbackOwner): Boolean =
    captureNativePushFallbackOwner()?.matches(owner) == true

/** Clears only [owner]'s registration on its captured runtime and retains failed cleanup for retry. */
@Suppress("MaxLineLength")
private suspend fun NotificationDeliveryController.clearPushRegistrationForOwnerLocked(owner: NativePushFallbackOwner) {
    if (!ownsNativePushFallback(owner)) return
    currentCoroutineContext().ensureActive()
    runCatchingCancellable {
        withContext(Dispatchers.IO) { owner.runtime.marmot.clearPushRegistration(owner.accountRef) }
    }.onSuccess { outcome ->
        logPushRegistrationShareOutcome("capability fallback clear", owner.accountRef, outcome)
        if (ownsNativePushFallback(owner)) {
            withContext(pushWakeStorageDispatcher) { pushTokenStore.clearPending(owner.accountRef) }
        }
    }.onFailure { failure ->
        appStateDebug { "capability fallback clear failed (queued for retry): ${failure.readableMessage()}" }
    }
}
