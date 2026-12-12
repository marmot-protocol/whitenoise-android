package dev.ipf.whitenoise.android.updates

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat
import dev.ipf.whitenoise.android.readableInboundIntent

/**
 * Non-exported receiver for explicit [PackageInstaller.Session.commit] status callbacks.
 *
 * Launches or retains the system package installer confirmation dialog when Android reports
 * [PackageInstaller.STATUS_PENDING_USER_ACTION], surfaces post-confirmation failures, and
 * cleans up failed sessions safely.
 */
class AppSelfUpdateInstallReceiver : BroadcastReceiver() {
    /** Dispatches validated PackageInstaller commit callbacks by status code. */
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        val safeIntent = readableInboundIntent(intent) ?: return
        if (safeIntent.action != ACTION_INSTALL_STATUS) return
        val status = safeIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = safeIntent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, INVALID_SESSION_ID)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> handlePendingUserAction(context, safeIntent, sessionId)
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "Self-update install completed")
                AppSelfUpdateInstallCallbacks.clearSession(context, sessionId)
                AppSelfUpdateInstallNotifications.cancelInstallFailure(context)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.i(TAG, "Self-update install aborted by user")
                AppSelfUpdateInstallCallbacks.clearSession(context, sessionId)
                abandonSessionQuietly(context, sessionId)
            }
            else -> {
                Log.w(TAG, "Self-update install failed with status=$status")
                AppSelfUpdateInstallCallbacks.clearSession(context, sessionId)
                abandonSessionQuietly(context, sessionId)
                AppSelfUpdateInstallCallbacks.reportInstallFailure(context)
            }
        }
    }

    /** Validates and launches the confirmation dialog in foreground, or retains it when backgrounded. */
    private fun handlePendingUserAction(
        context: Context,
        statusIntent: Intent,
        sessionId: Int,
    ) {
        val confirmIntent =
            readableInboundIntent(
                IntentCompat.getParcelableExtra(statusIntent, Intent.EXTRA_INTENT, Intent::class.java),
            )
        if (confirmIntent == null || targetsOwnPackage(context, confirmIntent)) {
            Log.w(TAG, "Refusing missing or self-targeted installer confirmation intent")
            abandonSessionQuietly(context, sessionId)
            return
        }
        val launchIntent =
            Intent(confirmIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                flags = flags and URI_GRANT_FLAGS_MASK.inv()
            }
        val verifiedComponent = verifiedSystemInstallerComponent(context, launchIntent)
        if (verifiedComponent == null) {
            Log.w(TAG, "Refusing unverified or non-system installer confirmation target")
            AppSelfUpdateInstallCallbacks.clearSession(context, sessionId)
            abandonSessionQuietly(context, sessionId)
            AppSelfUpdateInstallCallbacks.reportInstallFailure(context)
            return
        }
        launchIntent.component = verifiedComponent
        launchOrRetainConfirmation(context, sessionId, launchIntent)
    }

    /** Resolves [intent] to an explicit system installer activity component, or null if untrusted. */
    private fun verifiedSystemInstallerComponent(
        context: Context,
        intent: Intent,
    ): ComponentName? =
        context.packageManager
            .resolveActivity(intent, 0)
            ?.activityInfo
            ?.takeIf { isTrustedSystemInstallerTarget(context, it.applicationInfo) }
            ?.let { info ->
                val packageName = info.packageName?.takeIf { it.isNotBlank() }
                val activityName = info.name?.takeIf { it.isNotBlank() }
                if (packageName != null && activityName != null) ComponentName(packageName, activityName) else null
            }

    private fun launchOrRetainConfirmation(
        context: Context,
        sessionId: Int,
        launchIntent: Intent,
    ) {
        if (!AppUpdateForegroundState.isForeground) {
            AppSelfUpdateInstallCallbacks.retainPendingConfirmation(context, sessionId, launchIntent)
            return
        }
        AppSelfUpdateInstallCallbacks.clearSession(context, sessionId)
        try {
            context.startActivity(launchIntent)
        } catch (_: SecurityException) {
            AppSelfUpdateInstallCallbacks.retainPendingConfirmation(context, sessionId, launchIntent)
        } catch (_: Exception) {
            Log.w(TAG, "Unable to launch package installer confirmation dialog")
            abandonSessionQuietly(context, sessionId)
            AppSelfUpdateInstallCallbacks.reportInstallFailure(context)
        }
    }

    private fun targetsOwnPackage(
        context: Context,
        intent: Intent,
    ): Boolean =
        intent.component?.packageName == context.packageName ||
            intent.`package` == context.packageName

    /** Returns true only when [appInfo] belongs to a system package other than this app. */
    private fun isTrustedSystemInstallerTarget(
        context: Context,
        appInfo: ApplicationInfo?,
    ): Boolean {
        if (appInfo == null || appInfo.packageName == context.packageName) return false
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return (appInfo.flags and systemFlags) != 0
    }

    /** Abandons [sessionId] if valid, ignoring failures when already closed or expired. */
    private fun abandonSessionQuietly(
        context: Context,
        sessionId: Int,
    ) {
        if (sessionId == INVALID_SESSION_ID) return
        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    internal companion object {
        internal const val ACTION_INSTALL_STATUS =
            "dev.ipf.whitenoise.android.updates.ACTION_SELF_UPDATE_INSTALL_STATUS"
        private const val INVALID_SESSION_ID = -1
        private const val TAG = "SelfUpdateInstaller"
        private const val URI_GRANT_FLAGS_MASK =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    }
}
