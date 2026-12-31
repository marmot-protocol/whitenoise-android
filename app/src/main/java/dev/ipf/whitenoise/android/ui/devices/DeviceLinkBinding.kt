@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.state.DeviceLinkChoices
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.DeviceLinkNative
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.DeviceSecuritySignals
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.deviceLinkInvalidation
import dev.ipf.whitenoise.android.state.nextMatchingEvent
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.subscribeEventsOwned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val EVENT_STREAM_RETRY_MS = 2_000L

/**
 * Runs [follow] against MDK's event stream for as long as [lifecycle] is started, and again after each time the
 * stream ends, so a closed stream or a failed subscription never leaves a screen without updates. [follow] receives
 * the stream's next-event read, which skips events failing [matches] on the IO thread so only wanted events resume the
 * caller, or null when the stream could not be opened and it should read once instead. A read
 * that throws ends that round like a closed stream, so it is retried too. The subscription is always released, off
 * the main thread, even when the caller is cancelled.
 */
internal suspend fun WhiteNoiseAppState.followEventsWhileStarted(
    lifecycle: Lifecycle,
    retryMs: Long = EVENT_STREAM_RETRY_MS,
    matches: (MarmotEventFfi) -> Boolean,
    follow: suspend (nextEvent: (suspend () -> MarmotEventFfi?)?) -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            val subscription = runCatchingCancellable { subscribeEventsOwned() }.getOrNull()
            try {
                runCatchingCancellable {
                    follow(subscription?.let { stream -> { nextMatchingEvent(matches = matches) { stream.next() } } })
                }
            } finally {
                subscription?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { it.destroy() } } }
            }
            delay(retryMs)
        }
    }
}

/** MDK's linked-device reads and link commands through the app's runtime, on its native IO dispatcher. */
internal class RuntimeDeviceLink(
    private val appState: WhiteNoiseAppState,
) : DeviceLinkNative {
    /** Runs one native call on the current runtime's IO dispatcher. */
    private suspend fun <T> io(call: suspend MarmotInterface.() -> T): T = appState.marmotIo(call)

    /** Reads the link snapshot. */
    override suspend fun deviceLinkSnapshot(accountRef: String) = io { deviceLinkSnapshot(accountRef) }

    /** Reads the roster. */
    override suspend fun linkedDevices(accountRef: String) = io { linkedDevices(accountRef) }

    /** Starts this device's link. */
    override suspend fun startDeviceLink(accountRef: String) =
        appState.withAccountLifetime {
            check(appState.activeAccountRef == accountRef)
            val account = checkNotNull(appState.activeAccount)
            io {
                DeviceLinkOffers.shared(appState.appContext).repair(account.accountIdHex).start(
                    rotate = {
                        rotateKeyPackage(accountRef)
                        DeviceSecuritySignals.notifyChanged()
                    },
                    pair = { startDeviceLink(accountRef) },
                )
            }.also { link ->
                appState.unconfirmedLinkOwner =
                    when (link.newDevice) {
                        NewDeviceLinkStateFfi.WaitingForAnswer, is NewDeviceLinkStateFfi.Comparing ->
                            accountRef to appState.runtimeGeneration
                        else -> null
                    }
            }
        }

    /** Confirms the emoji match. */
    override suspend fun confirmDeviceLinkMatch(accountRef: String) =
        appState.withAccountLifetime {
            check(appState.activeAccountRef == accountRef)
            // A lost native response can still mean consent committed. Only explicit Cancel may withdraw it now.
            appState.unconfirmedLinkOwner = null
            io { confirmDeviceLinkMatch(accountRef) }
        }

    /** Reports that the emoji differ, which ends this device's link. */
    override suspend fun reportDeviceLinkMismatch(accountRef: String) =
        appState.withAccountLifetime {
            check(appState.activeAccountRef == accountRef)
            // Until MDK has the report the link is still open, so a profile switch must still cancel it.
            io { reportDeviceLinkMismatch(accountRef) }.also { appState.unconfirmedLinkOwner = null }
        }

    /** Cancels this device's link. */
    override suspend fun cancelDeviceLink(accountRef: String) =
        appState.withAccountLifetime {
            check(appState.activeAccountRef == accountRef)
            appState.unconfirmedLinkOwner = null
            io { cancelDeviceLink(accountRef) }
        }

    /** Links the requesting device with the user's choices. */
    override suspend fun linkDevice(
        accountRef: String,
        promptId: String,
        choices: DeviceLinkChoices,
    ) = io { linkDevice(accountRef, promptId, choices.label, choices.addToAllChats, choices.bringHistory) }

    /** Answers the request Not now. */
    override suspend fun declineDeviceLink(
        accountRef: String,
        promptId: String,
    ) = io { declineDeviceLink(accountRef, promptId) }

    /** Reports that the requesting device shows other emoji. */
    override suspend fun reportDeviceLinkPromptMismatch(
        accountRef: String,
        promptId: String,
    ) = io { reportDeviceLinkPromptMismatch(accountRef, promptId) }

    /** Ends one old-sibling recognition hint. */
    override suspend fun dismissDeviceGroupMoveSibling(
        accountRef: String,
        moveId: String,
        slotIdHex: String,
    ) = io { dismissDeviceGroupMoveSibling(accountRef, moveId, slotIdHex) }
}

/**
 * Binds the active account's linked-device state to this composition. A new controller is made for every account
 * or runtime change and the old one is retired, so no result crosses accounts. While the screen is started it
 * reads once and then re-reads on MDK's change events; returning to the foreground or reopening a closed stream
 * reads again.
 */
@Composable
internal fun rememberDeviceLinkController(appState: WhiteNoiseAppState): DeviceLinkController? {
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller =
        remember(accountRef, runtimeGeneration) {
            accountRef?.let { account ->
                DeviceLinkController(
                    accountRef = account,
                    native = RuntimeDeviceLink(appState),
                    owns = {
                        appState.activeAccountRef == account &&
                            appState.runtimeGeneration == runtimeGeneration
                    },
                )
            }
        }
    DisposableEffect(controller) { onDispose { controller?.retire() } }
    LaunchedEffect(controller, lifecycle) {
        val owner = controller ?: return@LaunchedEffect
        val account = owner.accountRef
        appState.followEventsWhileStarted(
            lifecycle,
            matches = { event -> deviceLinkInvalidation(event, account) != null },
        ) { nextEvent ->
            if (nextEvent == null) {
                owner.refreshRoster()
                owner.refreshLink()
            } else {
                owner.observe(nextEvent)
            }
        }
    }
    return controller
}
