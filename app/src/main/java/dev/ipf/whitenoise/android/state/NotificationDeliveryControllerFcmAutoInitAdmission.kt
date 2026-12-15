package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NativePushCapability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Turns Firebase auto-init on only while [admitted] still holds, checked together with the SDK write under
 * [NotificationDeliveryController.fcmAutoInitAdmission], which a delivery-mode change also takes as it opens. So a
 * newer Local choice either opens first and this writes nothing, or opens after the on write and its own cutover
 * turns auto-init off. Returns null when [admitted] no longer held and nothing was written, otherwise whether the
 * write settled: it succeeded, or its durable retry was stored.
 */
internal suspend fun NotificationDeliveryController.enableFcmAutoInitIfAdmitted(admitted: () -> Boolean): Boolean? {
    val applied =
        withContext(Dispatchers.IO) {
            synchronized(fcmAutoInitAdmission) {
                if (admitted()) runCatching { nativePushFallbackPlatform.setFcmAutoInitEnabled(true) } else null
            }
        }
    applied?.let { fcmAutoInitWriteFailed.set(it.isFailure) }
    val failure = applied?.exceptionOrNull()
    return when {
        applied == null -> null
        failure == null -> true.also { fcmAutoInitRetryUnstored.set(false) }
        else -> {
            appStateDebug(failure) { "FCM auto-init update failed enabled=true" }
            recordPendingRegistrationSync().also { stored -> fcmAutoInitRetryUnstored.set(!stored) }
        }
    }
}

/**
 * Decides auto-init for a registration sync of accounts with native push demand. While an enable can still roll
 * back or a delivery-mode change is open, that owner settles auto-init, so the sync defers and returns true.
 * Otherwise it turns auto-init on through [enableFcmAutoInitIfAdmitted], which checks the same counts again with
 * the SDK call, so a newer change opening first makes it write nothing and the sync defers like any other.
 */
@Suppress("MaxLineLength")
internal suspend fun NotificationDeliveryController.deferOrEnableFcmAutoInitForSync(operationIsCurrent: () -> Boolean): Boolean {
    val quiet = { uncommittedNativePushEnables.get() == 0 && activeDeliveryModeTransactions.get() == 0 }
    return !quiet() || enableFcmAutoInitIfAdmitted { quiet() && operationIsCurrent() } == null
}

/** Migrates the active account while reporting unknown or background-owned state as incomplete. */
internal suspend fun NotificationDeliveryController.reconcileUnavailableNativePushFallback(
    capability: NativePushCapability,
    accountRefs: List<String>,
): Boolean {
    val reconciled =
        nativePushFallback.reconcile(
            capability = capability,
            owner = captureNativePushFallbackOwner() ?: return false,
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
                    publishComplete = {
                        withContext(pushWakeStorageDispatcher) {
                            pushTokenStore.clearPendingNativePushRegistrationSync()
                        }
                    },
                    removeFingerprint = { perAccountSyncedFingerprints.remove(it.accountRef) },
                    setNativePushDisabled = { it.runtime.marmot.setNativePushEnabled(it.accountRef, false) },
                    clearRegistration = this::clearPushRegistrationForOwnerLocked,
                    onFailure = { message -> appStateDebug { message } },
                ),
        )
    return reconciled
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
