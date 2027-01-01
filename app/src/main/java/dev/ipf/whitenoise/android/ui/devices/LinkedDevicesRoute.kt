@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DeviceLinkActivityController
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.LinkedDeviceRow
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cancel
import dev.ipf.whitenoise.android.state.confirmMatch
import dev.ipf.whitenoise.android.state.deviceLinkActivityView
import dev.ipf.whitenoise.android.state.dismissMoveSibling
import dev.ipf.whitenoise.android.state.reportMismatch
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.state.signInsMarkedMine
import dev.ipf.whitenoise.android.state.withChatProgress
import dev.ipf.whitenoise.android.ui.common.LocalDialogInputSnackbar
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.common.SecureSecretSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val FIRST_READ_GRACE_MS = 600L

/** Which page of Devices is showing in place of the roster. Saved by slot so rotation keeps the page. */
internal data class LinkedDevicesPage(
    val linking: Boolean = false,
    val deviceSlot: String? = null,
    val rejectingSlot: String? = null,
    val repairing: Boolean = false,
    val showClosed: Boolean = false,
    val showSignInReview: Boolean = false,
)

private val LinkedDevicesPageSaver =
    listSaver<LinkedDevicesPage, Any?>(
        save = {
            listOf(it.linking, it.deviceSlot, it.rejectingSlot, it.repairing, it.showClosed, it.showSignInReview)
        },
        restore = {
            LinkedDevicesPage(
                linking = it[0] as Boolean,
                deviceSlot = it[1] as String?,
                rejectingSlot = it[2] as String?,
                repairing = it[3] as Boolean,
                showClosed = it[4] as Boolean,
                showSignInReview = it[5] as Boolean,
            )
        },
    )

/**
 * Settings → Devices for the active account: the roster, a device's page, this device's own link, and the
 * dialogs for repair and sign-in review. With no active account there is nothing to read, so the roster shows its
 * loading state.
 */
@Composable
internal fun LinkedDevicesScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenChat: ((ChatListItem) -> Unit)? = null,
    consumeSignInReviewRequest: Boolean = true,
) {
    val controller = rememberDeviceLinkController(appState)
    val management = rememberDeviceManagement(appState)
    if (controller == null || management == null) {
        LinkedDevicesContent(LinkedDeviceRosterState(), onBack)
    } else {
        LinkedDevicesPages(appState, controller, management, onBack, onOpenChat, consumeSignInReviewRequest)
    }
}

/**
 * The pages of Devices for one account on one runtime. The open page is keyed to that pairing, so nothing
 * opened for one profile reopens over another. Leaving the link step with Back only closes it; only Cancel cancels.
 */
@Composable
internal fun LinkedDevicesPages(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    management: DeviceManagement,
    onBack: () -> Unit,
    onOpenChat: ((ChatListItem) -> Unit)?,
    consumeSignInReviewRequest: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val key = controller.accountRef to appState.runtimeGeneration
    val auth = rememberLinkedDevicesAuth(appState, controller, key)
    val activity = rememberDeviceLinkActivity(appState, controller.accountRef)
    var page by rememberSaveable(key, stateSaver = LinkedDevicesPageSaver) { mutableStateOf(LinkedDevicesPage()) }
    LaunchedEffect(key, consumeSignInReviewRequest, appState.signInAlerts.signInReviewRequest) {
        if (!consumeSignInReviewRequest) return@LaunchedEffect
        val open = appState.signInAlerts.consumeSignInReview(controller.accountRef, appState.runtimeGeneration)
        if (open) page = LinkedDevicesPage(showSignInReview = true)
    }
    // Read before the notice below clears the failure, so the step itself also says a link action failed.
    val stepFailureMessage = rememberLinkFailureMessage(controller)
    DeviceLinkFailureEffect(appState, controller)
    DeviceLinkOfferSettled(appState, controller)
    DeviceManagementFailureEffect(appState, management, controller.roster.roster)
    ReopenedRepairEffect(controller, management)
    val progress = controller.link?.chatProgress.orEmpty()
    val visibleRoster =
        remember(controller.roster, progress) {
            controller.roster.copy(roster = controller.roster.roster?.withChatProgress(progress))
        }
    val openDevice = page.deviceSlot?.let { visibleRoster.roster?.device(it) }
    val health = linkedDevicesHealthWithMissed(appState, controller, management, activity)
    val external = appState.signsExternally(controller.accountRef)
    val actions =
        linkedDevicesActions(scope, controller, management, auth) { next ->
            page = if (next.rejectingSlot != null) page.copy(rejectingSlot = next.rejectingSlot) else next
        }
    val closeClosed = { page = page.copy(showClosed = false) }
    when {
        page.linking ->
            LinkThisDeviceRoute(controller, { page = page.copy(linking = false) }, stepFailureMessage, external) {
                authorizeDeviceLinkStart(scope, controller, auth)
            }
        openDevice != null ->
            LinkedDeviceDetailRoute(openDevice, management, scope, auth) { page = page.copy(deviceSlot = null) }
        page.showClosed -> LinkedDevicesClosedChatsRoute(appState, management.devices, closeClosed, onOpenChat)
        page.showSignInReview ->
            SignInReviewPage(health.review, actions.review) { page = page.copy(showSignInReview = false) }
        !linkedDevicesFirstRead(controller, management) ->
            LinkedDevicesContent(LinkedDeviceRosterState(), onBack, showLoading = false, dialogScopeKey = key)
        else ->
            LinkedDevicesContent(
                visibleRoster,
                onBack,
                linkedDevicesLinking(controller, management),
                actions,
                health,
                onShowChatSyncInfo =
                    chatSyncInfoEntry(management.devices.closedChats?.size) { page = page.copy(showClosed = true) },
                onOpenSignInReview = { page = page.copy(showSignInReview = true) },
                dialogScopeKey = key,
            )
    }
    val onRepaired = { onRepairComplete(appState, scope, controller) }
    LinkedDevicesDialogs(management, auth, page.rejectingSlot, page.repairing, onRepaired) {
        page = page.copy(rejectingSlot = null, repairing = false)
    }
}

private fun onRepairComplete(
    appState: WhiteNoiseAppState,
    scope: CoroutineScope,
    controller: DeviceLinkController,
) {
    appState.presentTransient(R.string.device_repair_done)
    scope.launch { controller.refreshLink() }
    scope.launch { controller.refreshRoster() }
}

/** Reads Compose-backed missed history during composition so live timeouts immediately deduplicate activity. */
private fun linkedDevicesHealthWithMissed(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    management: DeviceManagement,
    activity: DeviceLinkActivityController,
): LinkedDevicesHealth {
    val missed =
        appState.deviceLinkRequests.attempts
            ?.missed(controller.accountRef)
            .orEmpty()
    val mine = appState.signInsMarkedMine(controller.accountRef)
    val linkHere = controller.roster.showsLinkThisDevice(controller.link?.newDevice)
    val busy = controller.running != null || management.devices.running != null || management.signIns.running != null
    return LinkedDevicesHealth(
        counts = management.devices.counts,
        keyPackageRefreshOverdue = management.devices.keyPackageRefreshOverdue,
        stalled = controller.link?.deviceGroupStalled == true,
        repairNeedsConfirmation = management.devices.repairNeedsConfirmation,
        busy = busy,
        review =
            SignInReviewState(
                list = management.signIns.list,
                warning = management.signIns.warning,
                startedFresh = management.signIns.startedFresh,
                busy = busy,
                mine = mine,
                linkHere = linkHere,
            ),
        missedLinks = missed,
        linkActivity = deviceLinkActivityView(activity.attempts, missed),
    )
}

/**
 * False while the screen's first reads are still expected within a moment. It holds the roster, the linking actions
 * and the sign-in review back until all three have been read once, so the screen opens in one frame instead of
 * section by section. The reads are local and quick; past [FIRST_READ_GRACE_MS] the screen shows what it has, with
 * its loading note, and fills in as usual.
 */
@Composable
private fun linkedDevicesFirstRead(
    controller: DeviceLinkController,
    management: DeviceManagement,
): Boolean {
    var graceOver by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(controller) {
        delay(FIRST_READ_GRACE_MS)
        graceOver = true
    }
    val rosterRead = controller.roster.roster != null || controller.roster.readFailed
    val linkRead = controller.link != null || controller.linkReadFailed
    val read = rosterRead && linkRead && management.signIns.list.loaded
    return read || graceOver
}

/**
 * Confirms saying a sign-in was not the user, and the repair. Each dialog closes before sending its answer to prevent
 * double submissions, and the first withdraws if the sign-in is settled meanwhile. Repair requires fresh local auth.
 */
@Composable
internal fun LinkedDevicesDialogs(
    management: DeviceManagement,
    auth: DeviceLinkActionAuth,
    rejectingSlot: String?,
    repairing: Boolean,
    onRepaired: () -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (rejectingSlot != null && management.awaitsAnswer(rejectingSlot)) {
        RejectSignInDialog(
            onReject = {
                onClose()
                scope.launch { management.signIns.answer(rejectingSlot, SignInResponseFfi.REJECT) }
            },
            onDismiss = onClose,
        )
    }
    if (repairing) {
        RepairDeviceLinkDialog(
            onRepair = {
                onClose()
                auth.authorize(R.string.devices_repair_auth_title) {
                    scope.launch { if (management.devices.resetForRepair()) onRepaired() }
                }
            },
            onDismiss = onClose,
        )
    }
}

/** What the roster shows about linking for the active account. */
private fun linkedDevicesLinking(
    controller: DeviceLinkController,
    management: DeviceManagement,
): LinkedDevicesLinking =
    LinkedDevicesLinking(
        newDevice = controller.link?.newDevice,
        moves = controller.link?.moves.orEmpty(),
        approvedLinkJoining =
            controller.link
                ?.prompts
                .orEmpty()
                .any { it.state is DeviceLinkPromptStateFfi.Linking },
        busy = controller.running != null || management.devices.running != null,
    )

/** The roster's actions, each sent to the controller that owns it or to the page it opens. */
internal fun linkedDevicesActions(
    scope: CoroutineScope,
    controller: DeviceLinkController,
    management: DeviceManagement,
    auth: DeviceLinkActionAuth,
    open: (LinkedDevicesPage) -> Unit,
) = LinkedDevicesActions(
    onRetry = { scope.launch { controller.refreshRoster() } },
    onLinkThisDevice = {
        if (controller.link?.newDevice.inProgress()) {
            open(LinkedDevicesPage(linking = true))
        } else {
            authorizeDeviceLinkStart(scope, controller, auth) { open(LinkedDevicesPage(linking = true)) }
        }
    },
    onDismissMoveSibling = { moveId, slot -> scope.launch { controller.dismissMoveSibling(moveId, slot) } },
    onOpenDevice = { slot -> open(LinkedDevicesPage(deviceSlot = slot)) },
    onRepair = { open(LinkedDevicesPage(repairing = true)) },
    review = signInReviewActions(management, scope, open),
)

/** What the sign-in rows ask for. Only a No opens anything, since it needs confirming. */
internal fun signInReviewActions(
    management: DeviceManagement,
    scope: CoroutineScope,
    open: (LinkedDevicesPage) -> Unit,
) = SignInReviewActions(
    onCheck = { scope.launch { management.signIns.check() } },
    onMine = { signIn -> scope.launch { management.signIns.markMine(signIn) } },
    onReject = { signIn -> open(LinkedDevicesPage(rejectingSlot = signIn.slotIdHex)) },
    onDismiss = { signIn ->
        scope.launch { management.signIns.answer(signIn.slotIdHex, SignInResponseFfi.DISMISS) }
    },
    onStartFresh = { scope.launch { management.signIns.startFresh() } },
    onDismissWarning = { scope.launch { management.signIns.dismissWarning() } },
)

/** One device's page, sending each edit to MDK. The page closes by itself once the roster stops listing the device. */
@Composable
internal fun LinkedDeviceDetailRoute(
    device: LinkedDeviceRow,
    management: DeviceManagement,
    scope: CoroutineScope,
    auth: DeviceLinkActionAuth,
    onClose: () -> Unit,
) {
    val currentDevice by rememberUpdatedState(device)
    DisposableEffect(device.slotIdHex, auth) { onDispose(auth::cancel) }
    LaunchedEffect(device.removalPending, auth) { if (device.removalPending) auth.cancel() }
    BackHandler(onBack = onClose)
    LinkedDeviceDetailContent(
        device = device,
        busy = management.devices.running != null,
        onBack = onClose,
        actions =
            LinkedDeviceDetailActions(
                onRename = { label -> scope.launch { management.devices.rename(device.slotIdHex, label) } },
                onSettings = { patch -> scope.launch { management.devices.updateSettings(device.slotIdHex, patch) } },
                onRemove = {
                    val targetSlot = currentDevice.slotIdHex
                    auth.authorize(R.string.device_detail_remove_auth_title) {
                        val latest = currentDevice
                        if (latest.slotIdHex == targetSlot && !latest.removalPending) {
                            scope.launch { management.devices.remove(targetSlot) }
                        }
                    }
                },
            ),
    )
}

/**
 * This device's own link, shown in place of the roster. Back only closes it: the link carries on in MDK and the
 * roster offers the way back in. Only Cancel cancels, and Try again routes through the caller's gated [onStartNewLink].
 * A link that disappears before it joins is reported as interrupted, not as one that never started, but only after a
 * read succeeds. Until then a failed read says so and Retry reads again, as the page cannot tell a link under way from
 * none (#6219).
 */
@Composable
internal fun LinkThisDeviceRoute(
    controller: DeviceLinkController,
    onClose: () -> Unit,
    failureMessage: Int? = null,
    externalSigner: Boolean = false,
    closeNavigation: Boolean = false,
    onStartNewLink: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val state = controller.link?.newDevice
    // Waiting is shown only while a start is running or before MDK has been read, never for a link that isn't there.
    val unread = controller.link == null && !controller.linkReadFailed
    val starting = unread || controller.running == DeviceLinkCommand.Start
    // Whether the last link this page saw could be lost, kept across a recreated activity.
    var underWay by rememberSaveable(controller.accountRef) { mutableStateOf(false) }
    LaunchedEffect(state) { if (state != null) underWay = state.canBeLost() }
    SecureSecretSurface()
    val content: @Composable () -> Unit = {
        BackHandler(onBack = onClose)
        LinkThisDeviceContent(
            step = linkThisDeviceStep(controller.link, starting, underWay),
            running = controller.running,
            onBack = onClose,
            failureMessage = failureMessage,
            externalSigner = externalSigner,
            closeNavigation = closeNavigation,
            onAction = { action ->
                when (action) {
                    DeviceLinkAction.ConfirmMatch -> scope.launch { controller.confirmMatch() }
                    DeviceLinkAction.DontMatch -> scope.launch { controller.reportMismatch() }
                    DeviceLinkAction.Cancel -> {
                        // A link cancelled here is expected to go away, so it is not reported as interrupted.
                        underWay = false
                        scope.launch { controller.cancel() }
                    }
                    DeviceLinkAction.TryAgain -> onStartNewLink()
                    DeviceLinkAction.Retry -> scope.launch { controller.refreshLink() }
                    else -> onClose()
                }
            },
        )
    }
    if (LocalDialogInputSnackbar.current == null) {
        ProtectDialogInput { content() }
    } else {
        content()
    }
}
