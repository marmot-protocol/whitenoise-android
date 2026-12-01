package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException

/**
 * Runs one call to [account]'s worker for a delivery-mode change. A worker that already timed out in an open change
 * fails the call at once with the same error instead of waiting out the timeout again, and a new timeout marks it.
 * The open-change check and the mark share a lock with the last change's clear, so a timeout that lands as the last
 * change ends can never leave a mark behind.
 */
internal suspend fun <T> NotificationDeliveryController.accountWorkerCall(
    account: String,
    call: suspend () -> T,
): T {
    val skip =
        synchronized(unresponsiveAccountWorkers) {
            activeDeliveryModeTransactions.get() > 0 && account in unresponsiveAccountWorkers
        }
    if (skip) throw MarmotKitException.AccountWorkerResponseTimedOut()
    return try {
        call()
    } catch (timedOut: MarmotKitException.AccountWorkerResponseTimedOut) {
        synchronized(unresponsiveAccountWorkers) {
            if (activeDeliveryModeTransactions.get() > 0) unresponsiveAccountWorkers += account
        }
        throw timedOut
    }
}
