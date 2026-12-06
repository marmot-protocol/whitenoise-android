package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Publishes the battery policy from one of two refresh paths. The settings screen reads it on its own thread so its
 * next frame shows the live value; app resume reads it on [readDispatcher], keeping two binder calls off Main. A
 * refresh of either kind that starts later wins, so a slow background read cannot overwrite a newer value.
 *
 * Every call and every publication runs on [scope]'s thread, which owns the revision counter.
 */
internal class NotificationBatteryPolicyRefresh(
    private val scope: CoroutineScope,
    private val readDispatcher: CoroutineDispatcher,
    private val read: () -> NotificationBatteryPolicy,
    private val publish: (NotificationBatteryPolicy) -> Unit,
) {
    private var revision = 0L

    /** Reads and publishes before returning. */
    fun refreshNow() {
        revision += 1
        publish(read())
    }

    /** Reads off the caller's thread and publishes only if no refresh started since. */
    fun refreshInBackground() {
        val started = ++revision
        scope.launch {
            val policy = withContext(readDispatcher) { read() }
            if (started == revision) publish(policy)
        }
    }
}
