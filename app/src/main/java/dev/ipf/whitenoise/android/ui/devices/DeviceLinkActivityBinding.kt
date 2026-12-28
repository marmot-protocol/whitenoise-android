package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.DeviceLinkActivityController
import dev.ipf.whitenoise.android.state.DeviceLinkActivityNative
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isActivityChange

/** Reads MDK's passive activity view on the runtime's IO dispatcher, without starting pairing. */
internal class DeviceLinkActivityBinding(
    private val appState: WhiteNoiseAppState,
) : DeviceLinkActivityNative {
    /** The sole native operation used by the activity section. */
    override suspend fun deviceLinkActivity(accountRef: String) = appState.marmotIo { deviceLinkActivity(accountRef) }
}

/**
 * Mirrors activity while this screen is started. Subscribe before the first read, refresh on foreground return
 * or stream reopen, and filter unrelated events on IO. Account/runtime changes retire the old mirror and cancel
 * its collector; the replacement starts without any previous account's activity.
 */
@Composable
internal fun rememberDeviceLinkActivity(
    appState: WhiteNoiseAppState,
    accountRef: String,
): DeviceLinkActivityController {
    val runtimeGeneration = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller =
        remember(appState, accountRef, runtimeGeneration) {
            DeviceLinkActivityController(accountRef, DeviceLinkActivityBinding(appState))
        }
    DisposableEffect(controller) { onDispose { controller.retire() } }
    LaunchedEffect(controller, lifecycle) {
        appState.followEventsWhileStarted(
            lifecycle,
            matches = { isActivityChange(it, controller.accountRef) },
        ) { next ->
            controller.refresh()
            while (next != null) controller.onEvent(next() ?: break)
        }
    }
    return controller
}
