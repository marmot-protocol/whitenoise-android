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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.LinkedDeviceRow
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cancel
import dev.ipf.whitenoise.android.state.confirmMatch
import dev.ipf.whitenoise.android.state.dismissMoveSibling
import dev.ipf.whitenoise.android.state.signInAlertsApply
import dev.ipf.whitenoise.android.state.signInsMarkedMine
import dev.ipf.whitenoise.android.state.start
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
    val reviewingSlot: String? = null,
    val repairing: Boolean = false,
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
) {
    val controller = rememberDeviceLinkController(appState)
    val management = rememberDeviceManagement(appState)
    if (controller == null || management == null) {
        LinkedDevicesContent(LinkedDeviceRosterState(), onBack)
    } else {
        LinkedDevicesPages(appState, controller, management, onBack, onOpenChat)
    }
}

/**
 * The pages of Devices for one account on one runtime. The open page is keyed to that pairing, so nothing
 * opened for one profile reopens over another. Leaving the link step with Back only closes it; only Cancel cancels.
 */
@Composable
private fun LinkedDevicesPages(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    management: DeviceManagement,
    onBack: () -> Unit,
    onOpenChat: ((ChatListItem) -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val account = appState.accounts.firstOrNull { it.label == controller.accountRef }
    val key = controller.accountRef to appState.runtimeGeneration
    val auth = rememberLinkedDevicesAuth(appState, controller, key)
    var linking by rememberSaveable(key) { mutableStateOf(false) }
    var deviceSlot by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var reviewingSlot by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var repairing by rememberSaveable(key) { mutableStateOf(false) }
    var showClosed by rememberSaveable(key) { mutableStateOf(false) }
    // Read before the notice below clears the failure, so the step itself also says a link action failed.
    val stepFailureMessage = rememberLinkFailureMessage(controller)
    DeviceLinkFailureEffect(appState, controller)
    DeviceLinkOfferSettled(appState, controller)
    DeviceManagementFailureEffect(appState, management)
    val roster = controller.roster
    val progress = controller.link?.chatProgress.orEmpty()
    val visibleRoster = remember(roster, progress) { roster.copy(roster = roster.roster?.withChatProgress(progress)) }
    val openDevice = deviceSlot?.let { visibleRoster.roster?.device(it) }
    val firstRead = linkedDevicesFirstRead(controller, management)
    when {
        linking ->
            LinkThisDeviceRoute(
                controller = controller,
                onClose = { linking = false },
                failureMessage = stepFailureMessage,
                onStartNewLink = { authorizeDeviceLinkStart(scope, controller, auth) },
            )
        openDevice != null ->
            LinkedDeviceDetailRoute(openDevice, management, scope, auth, onClose = { deviceSlot = null })
        showClosed -> LinkedDevicesClosedChatsRoute(appState, management.devices, { showClosed = false }, onOpenChat)
        !firstRead -> LinkedDevicesContent(LinkedDeviceRosterState(), onBack, showLoading = false)
        else ->
            LinkedDevicesContent(
                state = visibleRoster,
                onBack = onBack,
                linking = linkedDevicesLinking(controller, management, account?.let(::signInAlertsApply) == true),
                actions =
                    linkedDevicesActions(scope, controller, management, auth) { page ->
                        linking = page.linking
                        deviceSlot = page.deviceSlot
                        reviewingSlot = page.reviewingSlot
                        repairing = page.repairing
                    },
                onShowChatSyncInfo = chatSyncInfoEntry(management.devices.closedChats?.size) { showClosed = true },
                health = linkedDevicesHealthWithMissed(appState, controller, management),
            )
    }
    LinkedDevicesDialogs(
        management = management,
        auth = auth,
        mine = appState.signInsMarkedMine(controller.accountRef),
        readOnlyReview = account?.externalSigning == true,
        reviewingSlot = reviewingSlot,
        repairing = repairing,
        onRepaired = { scope.launch { controller.refreshLink() } },
        onClose = {
            reviewingSlot = null
            repairing = false
        },
    )
}

@Composable
private fun rememberLinkedDevicesAuth(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    key: Pair<String, Int>,
): DeviceLinkActionAuth =
    rememberDeviceLinkActionAuth(
        ownerKey = key,
        stillCurrent = {
            appState.activeAccountRef == controller.accountRef && appState.runtimeGeneration == key.second
        },
        onUnavailable = { message -> appState.present(message) },
    )

private fun linkedDevicesHealthWithMissed(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    management: DeviceManagement,
): LinkedDevicesHealth =
    linkedDevicesHealth(controller, management, appState.signInsMarkedMine(controller.accountRef))
        .copy(
            missedLinks =
                appState.deviceLinkRequests.attempts
                    ?.missed(controller.accountRef)
                    .orEmpty(),
        )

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
    val linkRead = !controller.canLink || controller.link != null || controller.linkReadFailed
    val read = rosterRead && linkRead && management.signIns.list.loaded
    return read || graceOver
}

/**
 * The sign-in review and the repair explanation over the roster. Each closes before its answer is sent, so a slow
 * answer never leaves a dialog that could be answered twice. Repair confirmation requires fresh local auth.
 */
@Suppress("LongParameterList") // The two dialogs' state, auth gate and their three outcomes.
@Composable
internal fun LinkedDevicesDialogs(
    management: DeviceManagement,
    auth: DeviceLinkActionAuth,
    mine: Set<String>,
    readOnlyReview: Boolean,
    reviewingSlot: String?,
    repairing: Boolean,
    onRepaired: () -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reviewing =
        management.signIns.list.signIns
            .firstOrNull { it.slotIdHex == reviewingSlot }
    if (reviewing != null) {
        SignInReviewDialog(
            signIn = reviewing,
            onAnswer = { response ->
                onClose()
                scope.launch { management.signIns.answer(reviewing.slotIdHex, response) }
            },
            onClose = onClose,
            mine = reviewing.slotIdHex in mine,
            readOnly = readOnlyReview,
            onMine = {
                onClose()
                scope.launch { management.signIns.markMine(reviewing) }
            },
        )
    }
    if (repairing) {
        RepairDeviceLinkDialog(
            onRepair = {
                onClose()
                auth.authorize(R.string.devices_repair_auth_title, R.string.toast_app_lock_screen_lock_required) {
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
    canReviewSignIns: Boolean,
): LinkedDevicesLinking {
    val externalSigner = !controller.canLink
    return LinkedDevicesLinking(
        availability = if (externalSigner) DeviceLinkAvailability.ExternalSigner else DeviceLinkAvailability.Available,
        newDevice = controller.link?.newDevice,
        moves = controller.link?.moves.orEmpty(),
        approvedLinkJoining =
            controller.link
                ?.prompts
                .orEmpty()
                .any { it.state is DeviceLinkPromptStateFfi.Linking },
        busy = controller.running != null || management.devices.running != null,
        externalSignerCanReview = externalSigner && canReviewSignIns,
    )
}

/** What the roster shows about this device's standing and the sign-ins under review. */
private fun linkedDevicesHealth(
    controller: DeviceLinkController,
    management: DeviceManagement,
    mine: Set<String>,
): LinkedDevicesHealth {
    val busy = management.devices.running != null || management.signIns.running != null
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
            ),
    )
}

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
    review =
        SignInReviewActions(
            onCheck = { scope.launch { management.signIns.check() } },
            onOpen = { signIn -> open(LinkedDevicesPage(reviewingSlot = signIn.slotIdHex)) },
            onStartFresh = { scope.launch { management.signIns.startFresh() } },
            onDismissWarning = { scope.launch { management.signIns.dismissWarning() } },
        ),
)

/** Gates starting a fresh link or move behind biometric-or-PIN verification. */
private fun authorizeDeviceLinkStart(
    scope: CoroutineScope,
    controller: DeviceLinkController,
    auth: DeviceLinkActionAuth,
    onOpened: () -> Unit = {},
) {
    val moving = controller.roster.roster?.hasOtherDevices == true
    val title = if (moving) R.string.device_move_auth_title else R.string.link_device_auth_title
    auth.authorize(title, R.string.link_consent_lock_required) {
        onOpened()
        if (!controller.link?.newDevice.inProgress()) scope.launch { controller.start() }
    }
}

/** One device's page, sending each edit to MDK. The page closes by itself once the roster stops listing the device. */
@Composable
internal fun LinkedDeviceDetailRoute(
    device: LinkedDeviceRow,
    management: DeviceManagement,
    scope: CoroutineScope,
    auth: DeviceLinkActionAuth,
    onClose: () -> Unit,
) {
    DisposableEffect(device.slotIdHex, auth) { onDispose(auth::cancel) }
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
                    auth.authorize(
                        R.string.device_detail_remove_auth_title,
                        R.string.toast_app_lock_screen_lock_required,
                    ) {
                        if (!device.removalPending) scope.launch { management.devices.remove(device.slotIdHex) }
                    }
                },
            ),
    )
}

/**
 * This device's own link, shown in place of the roster. Back only closes it: the link carries on in MDK and the
 * roster offers the way back in. Only Cancel cancels, and Try again starts a fresh request.
 */
@Composable
internal fun LinkThisDeviceRoute(
    controller: DeviceLinkController,
    onClose: () -> Unit,
    failureMessage: Int? = null,
    onStartNewLink: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val state = controller.link?.newDevice
    // Waiting is shown only while a start is running or before MDK has been read, never for a link that isn't there.
    val unread = controller.link == null && !controller.linkReadFailed
    val starting = unread || controller.running == DeviceLinkCommand.Start
    SecureSecretSurface()
    val content: @Composable () -> Unit = {
        BackHandler(onBack = onClose)
        LinkThisDeviceContent(
            step = state?.let(::newDeviceLinkStep) ?: notStartedLinkStep(starting),
            running = controller.running,
            onBack = onClose,
            failureMessage = failureMessage,
            onAction = { action ->
                when (action) {
                    DeviceLinkAction.ConfirmMatch -> scope.launch { controller.confirmMatch() }
                    DeviceLinkAction.Cancel -> scope.launch { controller.cancel() }
                    DeviceLinkAction.TryAgain ->
                        if (onStartNewLink != null) onStartNewLink() else scope.launch { controller.start() }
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
