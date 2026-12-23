package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTransitions
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.updates.AppSelfUpdateState

/** True when startup usage diagnostics can prompt without obstructing an inbound route or wipe/update overlay. */
internal fun isWhiteNoiseDiagnosticsRootUnobstructed(
    appState: WhiteNoiseAppState,
    inboundRoutePending: Boolean,
    diagnosticsEligible: Boolean = true,
): Boolean {
    if (!diagnosticsEligible || appState.wipeInProgress || inboundRoutePending) return false
    return appState.pendingWipeReport == null && appState.appSelfUpdateState == AppSelfUpdateState.Idle
}

/** Cancels a pending quick account switch and restores [targetAccountRef] if activation already crossed. */
internal fun cancelPendingQuickAccountSwitch(
    appState: WhiteNoiseAppState,
    targetAccountRef: String,
    cancellationRequestId: Long,
    isStillCurrent: (Long) -> Boolean,
) {
    appState.launchMutation {
        if (appState.activeAccountRef != targetAccountRef) {
            appState.setActiveAccount(
                label = targetAccountRef,
                shouldActivate = { isStillCurrent(cancellationRequestId) },
            )
        }
    }
}

/** Retires an abandoned early-opened conversation so its background switch cannot hijack later navigation. */
internal fun NotificationFirstFramePriority.abandonEarlyOpen(requestId: Long) {
    if (earlyOpenRouteRequestId == requestId) {
        earlyOpenRouteGeneration = -1
        earlyOpenRouteRequestId = 0L
    }
    claimRoute()
    release(requestId)
}

/** Keep an early-opened chat only when its own switch lands on the pinned account (#586). */
internal fun NotificationOpenRouteState.landsPinnedAccount(
    current: String?,
    selected: ConversationOpenContext,
): Boolean =
    current != null &&
        earlyOpenRequestId != 0L &&
        selected.pinnedAccountRef == current &&
        selected.notificationRouteTraceRequestId == earlyOpenRequestId

/** Retires process-owned early-open tracking and route claims when competing navigation takes over. */
internal fun MainShellStateHolder.retireNotificationSwitchOwnership(runtimeGeneration: Int) {
    notificationFirstFrame.setEarlyOpenRequestId(runtimeGeneration, 0L)
    notificationFirstFrame.claimRoute()
}

/** Retires an inconclusive pending notification tap and any process-owned switch claim on user navigation. */
internal fun MainShellStateHolder.retireNotificationForUserNavigation(
    runtimeGeneration: Int,
    pending: NotificationTarget?,
    requestId: Long,
    routingActive: Boolean,
    onHandled: (NotificationTarget, Long) -> Unit,
) {
    if (pending != null && !routingActive) onHandled(pending, requestId)
    retireNotificationSwitchOwnership(runtimeGeneration)
}

/** Clears same-chat Group Info and composer settings once per notification open request, surviving recreation. */
@Composable
@Suppress("FunctionNaming")
internal fun DismissConversationOverlaysOnNotificationOpen(
    surfaceState: ConversationSurfaceState,
    notificationOpenRequestId: Long,
) {
    val dismissedId = rememberSaveable { mutableLongStateOf(0L) }
    if (notificationOpenRequestId != 0L && dismissedId.longValue != notificationOpenRequestId) {
        dismissedId.longValue = notificationOpenRequestId
        surfaceState.showDetails.value = false
        surfaceState.showComposerSettings.value = false
    }
}

/** Clears profile, share, staged share, search filter, and list dialogs when an accepted notification takes over. */
@Suppress("LongParameterList")
internal fun dismissCompetingOverlaysForNotificationRoute(
    appState: WhiteNoiseAppState,
    shellStateHolder: MainShellStateHolder,
    globalSearch: MainShellGlobalSearchStateHolder,
    clearSharePickerRequest: () -> Unit,
    onBumpDialogDismissSignal: () -> Unit,
) {
    appState.clearPresentedProfile()
    clearSharePickerRequest()
    shellStateHolder.pendingStagedShareOpen = null
    if (globalSearch.scopedState().filterSheetOpen) {
        globalSearch.update { GlobalSearchTransitions.dismissFilterSheet(it) }
    }
    onBumpDialogDismissSignal()
}

/** Advances shell navigation state when a notification opens [groupIdHex]. */
internal fun reduceNotificationConversationOpen(
    shellNavState: ShellNavigationState,
    groupIdHex: String,
): ShellNavigationState =
    reduceShellNavigation(
        shellNavState,
        ShellNavigationEvent.NotificationRoutedConversationOpened(groupIdHex),
    ).state

/** Builds the [NotificationOpenRouter] for [MainShell] without inflating its body. */
@Suppress("LongParameterList")
internal fun buildMainShellNotificationOpenRouter(
    appState: WhiteNoiseAppState,
    chats: ChatsController,
    shellStateHolder: MainShellStateHolder,
    state: NotificationOpenRouteState,
    selectedOpenContext: () -> ConversationOpenContext,
    onArmRequest: () -> Unit,
    onCloseConversationForAccountSwitch: () -> Unit,
    onExitSettings: () -> Unit,
    onOpenRoutedConversation: (ChatListItem, ConversationOpenContext) -> Unit,
    onTargetHandled: (NotificationTarget, Long) -> Unit,
): NotificationOpenRouter =
    NotificationOpenRouter(
        appState = appState,
        chats = chats,
        firstFrame = shellStateHolder.notificationFirstFrame,
        state = state,
        shell =
            object : NotificationOpenShell {
                override val selectedOpenContext: ConversationOpenContext
                    get() = selectedOpenContext()

                override fun armRequest() = onArmRequest()

                override fun closeConversationForAccountSwitch() = onCloseConversationForAccountSwitch()

                override fun fallBackToChatList() {
                    onExitSettings()
                    onCloseConversationForAccountSwitch()
                }

                override fun openRoutedConversation(
                    item: ChatListItem,
                    openContext: ConversationOpenContext,
                ) = onOpenRoutedConversation(item, openContext)

                override fun targetHandled(
                    target: NotificationTarget,
                    requestId: Long,
                ) = onTargetHandled(target, requestId)
            },
    )

/** Handles app-update and grouped-summary notification taps by returning cleanly to Chats. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MainShellSpecialNotificationEffects(
    appState: WhiteNoiseAppState,
    shellStateHolder: MainShellStateHolder,
    notificationRoute: NotificationOpenRouteState,
    inboundAppUpdateTap: Int,
    onAppUpdateTapHandled: (Int) -> Unit,
    onClearRoutingAppUpdate: () -> Unit,
    inboundSummaryTap: Int,
    onSummaryTapHandled: (Int) -> Unit,
    onClearRoutingSummaryTap: () -> Unit,
    onLandOnChats: () -> Unit,
) {
    LaunchedEffect(inboundAppUpdateTap, appState.phase) {
        val tap = inboundAppUpdateTap
        if (tap == 0 || appState.phase != AppPhase.Ready) return@LaunchedEffect
        shellStateHolder.retireNotificationSwitchOwnership(appState.runtimeGeneration)
        onLandOnChats()
        notificationRoute.routing = false
        onClearRoutingAppUpdate()
        appState.showAppUpdateBannerFromNotification()
        onAppUpdateTapHandled(tap)
    }

    LaunchedEffect(inboundSummaryTap, appState.phase) {
        val tap = inboundSummaryTap
        if (tap == 0 || appState.phase != AppPhase.Ready) return@LaunchedEffect
        shellStateHolder.retireNotificationSwitchOwnership(appState.runtimeGeneration)
        onLandOnChats()
        notificationRoute.routing = false
        onClearRoutingSummaryTap()
        onSummaryTapHandled(tap)
    }
}
