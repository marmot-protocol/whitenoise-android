package dev.ipf.whitenoise.android.updates

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.CompletableDeferred
import java.io.File

/** Shares a single fetch across the worker and lifecycle repositories without creating an unowned scope. */
internal object AppUpdateAdmission {
    private val lock = Any()
    private var inFlight: CompletableDeferred<Unit>? = null

    /**
     * Only the first eligible caller owns the fetch. Cancelling a joiner leaves it running; cancelling
     * the owner cancels its waiters and releases admission for the next call. Timing is read under the
     * same lock as flight creation, so queued automatic callers cannot race a just-persisted outcome.
     */
    @Suppress("TooGenericExceptionCaught") // Every owner outcome must release and complete its waiters.
    suspend fun run(
        shouldStart: () -> Boolean,
        check: suspend () -> Unit,
    ): Boolean {
        var owner = false
        val flight =
            synchronized(lock) {
                inFlight?.takeUnless { it.isCompleted } ?: run {
                    if (!shouldStart()) return false
                    CompletableDeferred<Unit>().also {
                        inFlight = it
                        owner = true
                    }
                }
            }
        if (owner) {
            try {
                check()
                flight.complete(Unit)
            } catch (error: Throwable) {
                flight.completeExceptionally(error)
                throw error
            } finally {
                synchronized(lock) {
                    if (inFlight === flight) inFlight = null
                }
            }
        } else {
            flight.await()
        }
        return true
    }
}

private const val UPDATE_PREFS_NAME = "app_updates"
private const val KEY_NETWORK_ROUTE_CHOSEN = "network_route_chosen"

/** Records that the user explicitly saved a network routing choice, making automatic update checks eligible. */
internal fun recordNetworkRouteChosen(context: Context) {
    context
        .applicationContext
        .getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_NETWORK_ROUTE_CHOSEN, true)
        .apply()
}

/** Returns true once the install has at least one local account or an explicitly saved network route. */
internal fun isInstallEligibleForAutomaticUpdates(context: Context): Boolean {
    val accountsDir = File(File(context.filesDir, MarmotClient.ROOT_DIRECTORY), "accounts")
    val hasAccount = accountsDir.listFiles()?.isNotEmpty() == true
    if (hasAccount) return true
    return context
        .applicationContext
        .getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_NETWORK_ROUTE_CHOSEN, false)
}

/** Matches the worker's fresh-install, restart-pending, connected, Battery Saver, Data Saver, and Low-data rules. */
internal fun automaticUpdateNetworkAllowed(context: Context): Boolean {
    if (AppNetworkPolicy.restartPending || !isInstallEligibleForAutomaticUpdates(context)) return false
    if (dev.ipf.whitenoise.android.state.BandwidthSaverPolicy
            .isLowDataModeEnabled(context)
    ) {
        return false
    }
    val powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val restricted =
        manager != null &&
            manager.isActiveNetworkMetered &&
            manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
    return !powerSave && manager?.activeNetwork != null && !restricted
}

/** A wall-clock correction must not strand a persisted check in the future indefinitely. */
internal fun updateIntervalElapsed(
    nowMillis: Long,
    lastMillis: Long,
    intervalMillis: Long,
): Boolean = lastMillis <= 0L || nowMillis < lastMillis || nowMillis - lastMillis >= intervalMillis
