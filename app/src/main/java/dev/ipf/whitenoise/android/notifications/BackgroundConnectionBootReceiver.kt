package dev.ipf.whitenoise.android.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BackgroundConnectionBootReceiver : BroadcastReceiver() {
    /** Restarts Keep connected after a reboot or an app update, when [canKeepConnected] allows it (#6381). */
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action
        val appContext = context.applicationContext
        // Off the main thread: isEnabled() loads SharedPreferences synchronously
        // on first access, and onReceive runs on the main thread during the boot
        // broadcast window. goAsync() keeps the process alive until finish().
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            try {
                val enabled = appContext.canKeepConnected(BackgroundConnectionPreferences.isEnabled(appContext))
                if (!BackgroundConnectionPolicy.shouldStartFromSystemWake(action, enabled)) return@launch
                val started = NotificationStreamForegroundService.start(appContext, ForegroundStartTrigger.SystemWake)
                if (BuildConfig.DEBUG) Log.i("DMForegroundSvc", "system wake action=$action started=$started")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                // SupervisorJob has no exception handler; an uncaught throwable here
                // would reach the default handler and crash during the boot window.
                if (BuildConfig.DEBUG) Log.w("DMForegroundSvc", "system wake failed action=$action", t)
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }
}
