package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.notificationsAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One finished off-main read of whether Android shows White Noise's notifications. [newlyAllowed] is true when the
 * last read found them refused. [switchChanged] is true when the app's own switch in system settings flipped while
 * the permission stayed granted, which below Android 13 is the only refusal (#6381).
 */
internal data class LocalNotificationRead(
    val allowed: Boolean,
    val newlyAllowed: Boolean,
    val switchChanged: Boolean,
)

/**
 * What the last off-main read found about showing notifications. A read that a newer one overtook is dropped, so the
 * value only moves forward. Reconciliation reads [switchedOff] without suspending, which keeps its entry free of
 * suspension points before its delivery-mode transaction begins (#6381).
 */
internal class LocalNotificationAvailability(
    permissionGranted: Boolean,
) {
    private val reads = StalenessGuard()

    // Null until a read finishes while the permission is granted.
    private var allowed: Boolean? = if (permissionGranted) null else false

    /** True while the last read found the permission granted but the app's notifications switched off. */
    @Volatile
    var switchedOff = false
        private set

    /** Starts a read and makes every earlier one stale. */
    fun begin(): Long = reads.advance()

    /** Records the result of the read [begin] returned as [read], or returns null when a newer read began. */
    fun record(
        read: Long,
        granted: Boolean,
        allowed: Boolean,
    ): LocalNotificationRead? {
        var recorded: LocalNotificationRead? = null
        reads.runIfCurrent(read) {
            val nowSwitchedOff = granted && !allowed
            recorded = LocalNotificationRead(allowed, this.allowed == false, nowSwitchedOff != switchedOff)
            this.allowed = allowed
            switchedOff = nowSwitchedOff
        }
        return recorded
    }
}

/**
 * Posts notices held back while notifications were refused once they show again. While the app is open, only the kept
 * connection follows availability changes: a switch-off stops Keep connected, and either a switch-on or (once default
 * setup has settled) a newly allowed permission read resumes a selected Keep connected service when no delivery-mode
 * transaction is in flight. Neither opens a delivery-mode transaction, so a Push choice in progress keeps its intent.
 * A service started in the background never acts here, so a push wake cannot stop itself (#6381).
 */
internal fun WhiteNoiseAppState.applyNotificationsRead(read: LocalNotificationRead) {
    if (read.allowed) retryHeldBackSignInAlerts(read.newlyAllowed)
    if (!appInForeground) return
    val shouldResumeLocal =
        read.allowed &&
            backgroundConnectionEnabled &&
            notificationDelivery.activeDeliveryModeTransactions.get() == 0 &&
            (read.switchChanged || (read.newlyAllowed && defaultNotificationsEnableAttempted))
    when {
        read.switchChanged && !read.allowed ->
            notificationScope.launch { notificationDelivery.pauseNotificationDeliveryReconciliation() }
        shouldResumeLocal -> notificationDelivery.resumeBackgroundConnectionService()
    }
}

/**
 * Resumes the kept connection on return to the app once a fresh read confirms Android still shows notifications, since
 * the cached read can predate a switch-off in Android's settings. A switch-on that the cached read missed resumes it
 * when that read lands instead (#6381).
 */
internal fun WhiteNoiseAppState.resumeBackgroundConnectionWhenShown() {
    notificationScope.launch {
        if (!notificationDelivery.notificationsShownNow()) return@launch
        if (appInForeground && backgroundConnectionEnabled) notificationDelivery.resumeBackgroundConnectionService()
    }
}

/**
 * Reconciles on return to the app after a fresh read of whether Android shows notifications, so a switch turned off in
 * Android's settings never gets a start from an older read. The read finishes before reconciliation begins, which
 * keeps reconciliation free of suspension points before its delivery-mode transaction (#6381).
 */
internal suspend fun NotificationDeliveryController.reconcileAfterNotificationRead(): Boolean {
    readLocalNotifications()
    return reconcileNotificationDeliveryMode()
}

/** Whether Android shows the app's notifications right now, read off the main thread instead of cached (#6381). */
internal suspend fun NotificationDeliveryController.notificationsShownNow(): Boolean =
    localNotificationPermissionGranted && withContext(Dispatchers.IO) { notificationsAllowed(appContext) }

/**
 * Whether [mode] may start. Local also needs the app's switch on, which below Android 13 is the only refusal. An
 * explicit choice reads the switch now, since the cached read may still be pending, while reconciliation keeps the
 * cached value its entry already checked, so it never refuses on its own (#6381).
 */
internal suspend fun NotificationDeliveryController.modeCanRun(
    mode: NotificationDeliveryMode,
    explicit: Boolean,
): Boolean =
    when {
        !localNotificationPermissionGranted -> false
        mode != NotificationDeliveryMode.Local -> true
        explicit -> notificationsShownNow()
        else -> localNotificationsShown
    }

/**
 * Applies automatic default delivery setup silently without overriding an account's disabled notification setting,
 * while still reading Android's notification switch afresh under the delivery-mode lock before [admitAttempt] records
 * the one-shot (#6381).
 */
internal suspend fun NotificationDeliveryController.applyDefaultDeliveryMode(
    mode: NotificationDeliveryMode,
    pushAvailable: Boolean,
    admitAttempt: () -> Boolean,
): Boolean =
    applyMode(
        mode = mode,
        enableRendering = false,
        pushAvailable = pushAvailable,
        checkSwitchNow = true,
        onAdmitted = admitAttempt,
    )

/** Applies the admitted transport for [owner] and settles initial setup once an explicit mode is confirmed (#6381). */
internal suspend fun NotificationDeliveryController.applySelectedDeliveryTransport(
    owner: NotificationDeliveryModeOwner,
    mode: NotificationDeliveryMode,
    enableRendering: Boolean,
    pushAvailable: Boolean,
): Boolean =
    when (mode) {
        NotificationDeliveryMode.Fcm ->
            selectFcmDelivery(owner, explicit = true).also { committed ->
                if (committed && enableRendering) host.onExplicitDeliveryModeCommitted()
            }
        NotificationDeliveryMode.Local -> {
            if (enableRendering) {
                forgetReplacedPush()
            } else {
                rememberPushBeforeFallback(owner.runtime, owner.accountRefs, pushAvailable) {
                    ownsNotificationDeliveryMode(owner)
                }
            }
            val onConfirmed = if (enableRendering) host::onExplicitDeliveryModeCommitted else null
            selectPersistentDelivery(owner, onConfirmed = onConfirmed)
        }
    }
