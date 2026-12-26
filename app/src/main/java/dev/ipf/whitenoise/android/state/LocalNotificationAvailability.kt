package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.launch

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
 * Posts notices held back while notifications were refused once they show again. When the app's switch flipped while
 * the app is open, delivery reconciles, which stops Keep connected or brings it back with the saved choice. A service
 * started in the background never reconciles here, so a push wake cannot stop itself (#6381).
 */
internal fun WhiteNoiseAppState.applyNotificationsRead(read: LocalNotificationRead) {
    if (read.allowed) retryHeldBackSignInAlerts(read.newlyAllowed)
    if (read.switchChanged && appInForeground) {
        notificationScope.launch { notificationDelivery.reconcileNotificationDeliveryMode() }
    }
}
