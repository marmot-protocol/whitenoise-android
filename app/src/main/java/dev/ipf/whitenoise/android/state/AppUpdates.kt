package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.updates.AppSelfUpdateFlow
import dev.ipf.whitenoise.android.updates.AppSelfUpdateFlows
import dev.ipf.whitenoise.android.updates.AppSelfUpdateState
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import dev.ipf.whitenoise.android.updates.AppUpdateNotifier
import dev.ipf.whitenoise.android.updates.AppUpdateRepository
import dev.ipf.whitenoise.android.updates.shouldPostAppUpdateNotification
import dev.ipf.whitenoise.android.updates.shouldStartInAppSelfUpdate
import kotlinx.coroutines.CoroutineScope

/** App-state inputs [AppUpdates] reads at call time. */
internal interface AppUpdatesHost {
    val appInForeground: Boolean
    val notificationScope: CoroutineScope
}

/**
 * Owns the app update check, its banner and notification, and the in-app self-update flow
 * that [WhiteNoiseAppState] used to hold inline.
 */
@Suppress("TooManyFunctions") // One cohesive update owner; each function is a small admission or state-forwarding step.
internal class AppUpdates(
    context: Context,
    selfUpdateEnabled: Boolean,
    private val host: AppUpdatesHost,
    private val selfUpdateFlow: AppSelfUpdateFlow = AppSelfUpdateFlows.create(context),
) {
    private val repository = AppUpdateRepository(context, selfUpdateEnabled = selfUpdateEnabled)
    private val notifier = AppUpdateNotifier(context)

    var appUpdateInfo by mutableStateOf(repository.loadInfo())
        private set

    var appSelfUpdateState by mutableStateOf<AppSelfUpdateState>(AppSelfUpdateState.Idle)
        private set

    /** True while the person has hidden the window of a download or verification that keeps running. */
    var selfUpdateWindowHidden by mutableStateOf(false)
        private set

    /** Publishes a flow phase and shows the window again once the phase no longer runs on its own. */
    private fun publishSelfUpdateState(state: AppSelfUpdateState) {
        appSelfUpdateState = state
        if (!state.runsWithoutWindow) selfUpdateWindowHidden = false
    }

    /** Hides the window of a running download or verification without cancelling it. */
    fun hideSelfUpdateWindow() {
        if (appSelfUpdateState.runsWithoutWindow) selfUpdateWindowHidden = true
    }

    /** Shows the window of the current phase again, the way back to a hidden download's progress and Cancel. */
    fun showSelfUpdateWindow() {
        selfUpdateWindowHidden = false
    }

    /** Explicit checks bypass automatic cooldown; lifecycle calls share worker admission in the repository. */
    suspend fun refresh(
        force: Boolean,
        notifyIfNewer: Boolean,
    ): AppUpdateInfo {
        val info =
            runCatchingCancellable {
                if (force) {
                    repository.refresh()
                } else {
                    repository.refreshAutomatically() ?: repository.loadInfo()
                }
            }.onFailure {
                appStateDebug(it) { "app update check failed: ${it.readableMessage()}" }
            }.getOrElse {
                repository.loadInfo()
            }
        appUpdateInfo = info
        maybeShowNotification(info, notifyIfNewer)
        return info
    }

    private fun maybeShowNotification(
        info: AppUpdateInfo,
        notifyIfNewer: Boolean,
    ) {
        if (shouldPostAppUpdateNotification(info, notifyIfNewer, host.appInForeground)) {
            notifier.show(info)
        }
    }

    /** Startup, foreground and background triggers all use automatic admission. */
    @Suppress("MaxLineLength")
    suspend fun refreshIfStale(notifyIfNewer: Boolean): AppUpdateInfo = refresh(force = false, notifyIfNewer = notifyIfNewer)

    fun dismissBanner() {
        appUpdateInfo = repository.dismissLatest()
    }

    fun showBannerFromNotification() {
        appUpdateInfo = repository.loadInfo()
    }

    /**
     * Shows the window of a running download or verification again and returns true, or returns false when
     * nothing runs. Entry points call it before any release check, so a failed or empty check cannot strand it.
     */
    fun reopenRunningSelfUpdate(): Boolean {
        if (!appSelfUpdateState.runsWithoutWindow) return false
        showSelfUpdateWindow()
        return true
    }

    /** Starts the flow for [version], or shows the window again when a confirmed download is still running. */
    fun startSelfUpdate(version: String?) {
        val targetVersion = version ?: return
        if (reopenRunningSelfUpdate()) return
        if (
            !shouldStartInAppSelfUpdate(
                selfUpdateEnabled = BuildConfig.SELF_UPDATE_ENABLED,
                installedVersion = appUpdateInfo.installedVersion,
                targetVersion = targetVersion,
            )
        ) {
            return
        }
        selfUpdateFlow.start(
            scope = host.notificationScope,
            version = targetVersion,
            onStateChanged = ::publishSelfUpdateState,
        )
    }

    /** Starts the download the person confirmed, in the process-wide scope so it outlives the window. */
    fun confirmSelfUpdateDownload() {
        selfUpdateFlow.confirmDownload(
            scope = host.notificationScope,
            onStateChanged = ::publishSelfUpdateState,
        )
    }

    /** Cancels the running flow and deletes its files, the only action that stops a download. */
    fun cancelSelfUpdate() {
        selfUpdateFlow.cancel(deleteVerifiedApk = true, onStateChanged = ::publishSelfUpdateState)
    }

    /** Closes the confirmation or failure window and returns to idle, keeping a kept download part (#5978). */
    fun dismissSelfUpdate() {
        selfUpdateFlow.dismiss(::publishSelfUpdateState)
    }

    /** Starts a retryable failed flow again for the latest known version. */
    fun retrySelfUpdate() {
        val version = appUpdateInfo.latestVersion ?: return
        if (
            !shouldStartInAppSelfUpdate(
                selfUpdateEnabled = BuildConfig.SELF_UPDATE_ENABLED,
                installedVersion = appUpdateInfo.installedVersion,
                targetVersion = version,
            )
        ) {
            return
        }
        selfUpdateFlow.retry(
            scope = host.notificationScope,
            version = version,
            onStateChanged = ::publishSelfUpdateState,
        )
    }

    /** Rechecks the install permission for an already verified file. */
    fun refreshInstallPermission() {
        selfUpdateFlow.refreshInstallPermission(::publishSelfUpdateState)
    }

    fun openInstallPermissionSettings(context: Context) {
        selfUpdateFlow.openInstallPermissionSettings(context)
    }

    /** Hands the verified file to the system installer. */
    @Suppress("MaxLineLength")
    fun launchVerifiedSelfUpdate(context: Context): Boolean = selfUpdateFlow.launchInstall(host.notificationScope, context, ::publishSelfUpdateState)

    /** Deletes stale downloaded APKs; touches the cache dir, so call off Main. */
    fun sweepStaleApks() = selfUpdateFlow.sweepStaleApks()
}

/** Phases that keep running after the person hides their window: the confirmed download and its checks. */
internal val AppSelfUpdateState.runsWithoutWindow: Boolean
    get() = this is AppSelfUpdateState.Downloading || this is AppSelfUpdateState.Verifying
