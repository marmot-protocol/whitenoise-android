package dev.ipf.whitenoise.android.updates

import android.content.Context
import kotlinx.coroutines.CoroutineScope

/** Flavor-neutral self-update controller API used by [dev.ipf.whitenoise.android.state.WhiteNoiseAppState]. */
interface AppSelfUpdateFlow {
    val state: AppSelfUpdateState

    fun start(
        scope: CoroutineScope,
        version: String,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    )

    fun confirmDownload(
        scope: CoroutineScope,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    )

    fun retry(
        scope: CoroutineScope,
        version: String,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    )

    fun cancel(
        deleteVerifiedApk: Boolean,
        onStateChanged: ((AppSelfUpdateState) -> Unit)? = null,
    )

    /**
     * Returns to idle without the person's explicit cancel, as Back, a tap outside or Remind me later do.
     * Unlike [cancel], it keeps a kept download part, so the next confirmed start continues from it.
     */
    fun dismiss(onStateChanged: (AppSelfUpdateState) -> Unit)

    fun refreshInstallPermission(onStateChanged: (AppSelfUpdateState) -> Unit)

    fun launchInstall(
        scope: CoroutineScope,
        context: Context,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ): Boolean

    fun openInstallPermissionSettings(context: Context)

    fun sweepStaleApks()
}
