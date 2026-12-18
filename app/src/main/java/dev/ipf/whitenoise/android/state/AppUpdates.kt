package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.BuildConfig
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
) {
    private val repository = AppUpdateRepository(context, selfUpdateEnabled = selfUpdateEnabled)
    private val notifier = AppUpdateNotifier(context)
    private val selfUpdateFlow = AppSelfUpdateFlows.create(context)

    var appUpdateInfo by mutableStateOf(repository.loadInfo())
        private set

    var appSelfUpdateState by mutableStateOf<AppSelfUpdateState>(AppSelfUpdateState.Idle)
        private set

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

    fun startSelfUpdate(version: String?) {
        val targetVersion = version ?: return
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
            onStateChanged = { appSelfUpdateState = it },
        )
    }

    fun confirmSelfUpdateDownload() {
        selfUpdateFlow.confirmDownload(
            scope = host.notificationScope,
            onStateChanged = { appSelfUpdateState = it },
        )
    }

    fun cancelSelfUpdate() {
        selfUpdateFlow.cancel(deleteVerifiedApk = true) { appSelfUpdateState = it }
    }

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
            onStateChanged = { appSelfUpdateState = it },
        )
    }

    fun refreshInstallPermission() {
        selfUpdateFlow.refreshInstallPermission { appSelfUpdateState = it }
    }

    fun openInstallPermissionSettings(context: Context) {
        selfUpdateFlow.openInstallPermissionSettings(context)
    }

    @Suppress("MaxLineLength")
    fun launchVerifiedSelfUpdate(context: Context): Boolean = selfUpdateFlow.launchInstall(host.notificationScope, context) { appSelfUpdateState = it }

    /** Deletes stale downloaded APKs; touches the cache dir, so call off Main. */
    fun sweepStaleApks() = selfUpdateFlow.sweepStaleApks()
}
