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
 * delivery can return to Push once it works again. [pushAvailable] is the answer that led to the change: with Push
 * working it is no fallback and none are remembered. An account whose setting cannot be read counts as on Push.
 * Does nothing when the connection is already on. [isCurrent] rejects a result that a newer choice overtook. It is
 * checked in the same locked step as the write, so a choice that clears the accounts always lands after this write
 * or makes the check fail.
 */
internal suspend fun NotificationDeliveryController.rememberPushBeforeFallback(
    runtime: AppMarmotRuntime,
    accountRefs: List<String>,
    pushAvailable: Boolean,
    isCurrent: () -> Boolean,
) {
    if (backgroundConnectionEnabled) return
    val onPush =
        withContext(Dispatchers.IO) {
            accountRefs.filterTo(mutableSetOf()) { account ->
                !pushAvailable &&
                    runCatchingCancellable { runtime.marmot.notificationSettings(account).nativePushEnabled }
                        .getOrDefault(true)
            }
        }
    BackgroundConnectionPreferences.updateReplacedPushAccounts(appContext) { replaced ->
        if (isCurrent()) onPush else replaced
    }
}

/** Ends an earlier fallback and its warning, because the user chose the connection or Push took over again. */
internal fun NotificationDeliveryController.forgetReplacedPush() {
    BackgroundConnectionPreferences.setReplacedPushAccounts(appContext, emptySet())
    connectionStalled = false
}
