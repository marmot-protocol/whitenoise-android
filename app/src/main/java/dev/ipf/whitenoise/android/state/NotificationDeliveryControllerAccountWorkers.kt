package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException

/**
 * Runs one call to [account]'s worker for a delivery-mode change. A worker that already timed out in an open change
 * fails the call at once with the same error instead of waiting out the timeout again, and a new timeout marks it.
 */
internal suspend fun <T> NotificationDeliveryController.accountWorkerCall(
    account: String,
    call: suspend () -> T,
): T {
    if (account in unresponsiveAccountWorkers) throw MarmotKitException.AccountWorkerResponseTimedOut()
    return try {
        call()
    } catch (timedOut: MarmotKitException.AccountWorkerResponseTimedOut) {
        if (activeDeliveryModeTransactions.get() > 0) unresponsiveAccountWorkers += account
        throw timedOut
    }
}
