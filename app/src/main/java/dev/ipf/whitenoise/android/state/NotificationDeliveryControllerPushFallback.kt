package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** True when an automatic fallback, not the user, turned on the background connection (#6352). */
internal val NotificationDeliveryController.connectionReplacesPush: Boolean
    get() = backgroundConnectionEnabled && BackgroundConnectionPreferences.replacesPush(appContext)

/**
 * Remembers that the user is on Push right before an automatic change to the background connection, so
 * delivery can return to Push once it works again. Does nothing when no account of [accountRefs] uses Push
 * or the connection is already on. [isCurrent] rejects a result that a newer choice overtook during the read.
 */
internal suspend fun NotificationDeliveryController.rememberPushBeforeFallback(
    runtime: AppMarmotRuntime,
    accountRefs: List<String>,
    isCurrent: () -> Boolean,
) {
    if (backgroundConnectionEnabled) return
    val usesPush =
        withContext(Dispatchers.IO) {
            accountRefs.any { account ->
                runCatchingCancellable { runtime.marmot.notificationSettings(account).nativePushEnabled }
                    .getOrDefault(false)
            }
        }
    if (usesPush && isCurrent()) BackgroundConnectionPreferences.setReplacesPush(appContext, true)
}
