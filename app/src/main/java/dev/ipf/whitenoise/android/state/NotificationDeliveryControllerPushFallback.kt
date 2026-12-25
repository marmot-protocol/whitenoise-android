package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** True when an automatic fallback from Push of a signed-in account turned on the background connection (#6352). */
internal val NotificationDeliveryController.connectionReplacesPush: Boolean
    get() =
        backgroundConnectionEnabled &&
            BackgroundConnectionPreferences.replacedPushAccounts(appContext).any { it in host.nativePushAccountRefs() }

/**
 * Remembers which of [accountRefs] are on Push right before an automatic change to the background connection, so
 * delivery can return to Push once it works again. A change made while Push works is no fallback and remembers none.
 * Does nothing when the connection is already on. [isCurrent] rejects a result that a newer choice overtook.
 */
internal suspend fun NotificationDeliveryController.rememberPushBeforeFallback(
    runtime: AppMarmotRuntime,
    accountRefs: List<String>,
    isCurrent: () -> Boolean,
) {
    if (backgroundConnectionEnabled) return
    val onPush =
        withContext(Dispatchers.IO) {
            val unavailable = !nativePushCapability().isAvailable
            accountRefs.filterTo(mutableSetOf()) { account ->
                unavailable &&
                    runCatchingCancellable { runtime.marmot.notificationSettings(account).nativePushEnabled }
                        .getOrDefault(false)
            }
        }
    if (isCurrent()) BackgroundConnectionPreferences.setReplacedPushAccounts(appContext, onPush)
}

/** Ends an earlier fallback and its warning, because the user chose the connection or Push took over again. */
internal fun NotificationDeliveryController.forgetReplacedPush() {
    BackgroundConnectionPreferences.setReplacedPushAccounts(appContext, emptySet())
    connectionStalled = false
}
