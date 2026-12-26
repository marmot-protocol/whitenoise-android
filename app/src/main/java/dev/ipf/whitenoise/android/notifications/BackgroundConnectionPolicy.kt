package dev.ipf.whitenoise.android.notifications

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object BackgroundConnectionPolicy {
    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    private val systemWakeActions = setOf(ACTION_BOOT_COMPLETED, ACTION_MY_PACKAGE_REPLACED)

    fun shouldStartFromSystemWake(
        action: String?,
        backgroundConnectionEnabled: Boolean,
    ): Boolean = backgroundConnectionEnabled && action in systemWakeActions
}

/**
 * Whether Keep connected may run: the person [chosen] it, and Android shows White Noise's notifications. Each start
 * that Android makes on its own asks this, because without notifications the connection would run with its ongoing
 * notification and every alert hidden (#6381). The choice itself stays, so allowing notifications brings it back.
 * Reads Android's notification state off the main thread, and only when the connection is chosen.
 */
internal suspend fun Context.canKeepConnected(chosen: Boolean): Boolean {
    if (!chosen) return false
    return withContext(Dispatchers.IO) { notificationsAllowed(this@canKeepConnected) }
}
