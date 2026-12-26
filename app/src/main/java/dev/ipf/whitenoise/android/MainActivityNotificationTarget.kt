package dev.ipf.whitenoise.android

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.audio.clearMicrophoneRecovery
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapGate
import dev.ipf.whitenoise.android.notifications.SignInAlertNavigation
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.isUserEventSummaryTap
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation
import dev.ipf.whitenoise.android.updates.AppUpdateTapState

private val INTERNAL_NAVIGATION_ACTIONS =
    setOf(
        NotificationProfileTileRoute.ACTION_OPEN,
        AppUpdateNavigation.ACTION_OPEN_UPDATE,
        PinnedConversationNavigation.ACTION_OPEN,
        SignInAlertNavigation.ACTION_OPEN,
        NotificationNavigation.ACTION_OPEN,
        UserEventNotificationGroup.ACTION_OPEN_SUMMARY,
    )

private enum class AuthenticatedInternalAction { SIGN_IN_ALERT, PROFILE_TILE, APP_UPDATE, GROUP_SUMMARY }

private data class ClassifiedInternalAction(
    val action: AuthenticatedInternalAction,
    val signInAlertAccount: String? = null,
    val signInAlertOpenReview: Boolean = false,
)

/** Authenticates an internal navigation intent into one mutually exclusive route action, or null. */
private fun classifyInternalNavigationAction(
    intent: Intent?,
    tokens: NotificationTapTokens,
    notificationProfileTileRoute: NotificationProfileTileRoute,
): ClassifiedInternalAction? {
    SignInAlertNavigation.tap(intent, tokens)?.let { tap ->
        return ClassifiedInternalAction(
            AuthenticatedInternalAction.SIGN_IN_ALERT,
            signInAlertAccount = tap.accountRef,
            signInAlertOpenReview = tap.openReview,
        )
    }
    return when {
        notificationProfileTileRoute.accept(intent, tokens) ->
            ClassifiedInternalAction(AuthenticatedInternalAction.PROFILE_TILE)
        AppUpdateNavigation.isUpdateTap(intent, tokens) ->
            ClassifiedInternalAction(AuthenticatedInternalAction.APP_UPDATE)
        isUserEventSummaryTap(intent, tokens) ->
            ClassifiedInternalAction(AuthenticatedInternalAction.GROUP_SUMMARY)
        else -> null
    }
}

/**
 * Authenticates and consumes internal Activity actions (`SignInAlert`, Quick Settings profile tile, app-update
 * notification taps, and grouped summary taps). Unauthenticated external callers are ignored and never supersede
 * pending routes.
 */
@Suppress("LongParameterList")
internal fun consumeInternalNavigationIntent(
    intent: Intent?,
    tokens: NotificationTapTokens,
    appState: WhiteNoiseAppState,
    pinTapGate: PinnedShortcutTapGate,
    notificationInboundState: NotificationInboundState,
    foregroundConversationDismissal: ForegroundConversationDismissalCoordinator,
    notificationProfileTileRoute: NotificationProfileTileRoute,
    onUpdateTap: () -> Unit,
    onClearUpdateTap: () -> Unit = {},
    onSummaryTap: () -> Unit = {},
    onClearSummaryTap: () -> Unit = {},
): Boolean {
    val classified = classifyInternalNavigationAction(intent, tokens, notificationProfileTileRoute) ?: return false
    // Supersede any pending chat target (both live and saved) and incompatible internal routes uniformly.
    notificationInboundState.supersedeTap(appState.notificationOpenPriority)
    pinTapGate.supersede()
    appState.conversationDictation.clearMicrophoneRecovery()
    if (classified.action != AuthenticatedInternalAction.SIGN_IN_ALERT) {
        appState.signInAlerts.devicesRequest?.let { appState.signInAlerts.updateDevicesRequest(it) }
        appState.signInAlerts.clearSignInReview()
    }
    if (classified.action != AuthenticatedInternalAction.PROFILE_TILE) notificationProfileTileRoute.dismiss()
    if (classified.action != AuthenticatedInternalAction.APP_UPDATE) onClearUpdateTap()
    if (classified.action != AuthenticatedInternalAction.GROUP_SUMMARY) onClearSummaryTap()
    when (classified.action) {
        AuthenticatedInternalAction.SIGN_IN_ALERT -> {
            val account = requireNotNull(classified.signInAlertAccount)
            SignInAlertNavigation.open(
                accountRef = account,
                appState = appState,
                pinTapGate = pinTapGate,
                inbound = notificationInboundState,
                foreground = foregroundConversationDismissal,
                openReview = classified.signInAlertOpenReview,
            )
            notificationInboundState.rememberPendingSignInAlertAccount(account, classified.signInAlertOpenReview)
        }
        AuthenticatedInternalAction.PROFILE_TILE -> Unit
        AuthenticatedInternalAction.APP_UPDATE -> {
            foregroundConversationDismissal.onNotificationRouteObserved()
            onUpdateTap()
        }
        AuthenticatedInternalAction.GROUP_SUMMARY -> {
            foregroundConversationDismissal.onNotificationRouteObserved()
            onSummaryTap()
        }
    }
    return true
}

/**
 * Returns the external link URI string for profile/chat-link routing, suppressing internal navigation actions so
 * an unauthenticated or malformed internal intent can never fall through and disrupt active or pending routes.
 */
internal fun inboundProfileDataString(
    intent: Intent?,
    retainNotification: Boolean,
): String? =
    intent?.dataString.takeUnless {
        retainNotification || intent?.action in INTERNAL_NAVIGATION_ACTIONS
    }

internal fun parseNotificationTarget(
    intent: Intent?,
    retainPendingShareOnRecreation: Boolean,
    retainNotification: Boolean,
    pinTarget: NotificationTarget?,
    tokens: NotificationTapTokens,
): NotificationTarget? {
    if (retainNotification) return null
    return pinTarget ?: NotificationNavigation.parse(
        intent,
        importReplyDraft = !retainPendingShareOnRecreation,
        isTrustedTargetSignature = tokens::isValidTarget,
        isTrustedTapToken = tokens::isValidForTarget,
    )
}

/** Delegates Activity internal-navigation intent handling using this Activity's retained owners. */
internal fun MainActivity.consumeActivityInternalNavigationIntent(intent: Intent?): Boolean =
    consumeInternalNavigationIntent(
        intent = intent,
        tokens = notificationTapTokens,
        appState = appState,
        pinTapGate = pinTapGate,
        notificationInboundState = notificationInboundState,
        foregroundConversationDismissal = foregroundConversationDismissal,
        notificationProfileTileRoute = notificationProfileTileRoute,
        onUpdateTap = appUpdateTaps::recordUpdateTap,
        onClearUpdateTap = appUpdateTaps::clearUpdateTap,
        onSummaryTap = appUpdateTaps::recordSummaryTap,
        onClearSummaryTap = appUpdateTaps::clearSummaryTap,
    )

/** Restores pending notification and sign-in alert taps saved across process death behind App Lock. */
internal fun MainActivity.restoreSavedInboundNotificationRoutes(
    launch: Intent?,
    onRestoreNotificationTap: (NotificationTarget) -> Unit,
) {
    notificationInboundState.pendingNotificationTap
        ?.takeIf { saved ->
            val alreadyEarlyOpenedInProcess =
                mainShellStateHolder.notificationFirstFrame.earlyOpenRequestId(appState.runtimeGeneration) != 0L &&
                    mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef == saved.accountRef
            launch == null && inboundNotificationTarget == null && !alreadyEarlyOpenedInProcess
        }?.let(onRestoreNotificationTap)
    notificationInboundState.pendingSignInAlertAccount
        ?.takeIf { launch == null && appState.signInAlerts.devicesRequest == null }
        ?.let { accountRef ->
            SignInAlertNavigation.open(
                accountRef = accountRef,
                appState = appState,
                pinTapGate = pinTapGate,
                inbound = notificationInboundState,
                foreground = foregroundConversationDismissal,
                openReview = notificationInboundState.pendingSignInAlertOpenReview,
            )
        }
}

/** True when any inbound notification, sign-in alert, update, summary, or link route owns the foreground. */
internal fun activityInboundRouteOwnsForeground(
    inboundNotificationTarget: NotificationTarget?,
    appState: WhiteNoiseAppState,
    appUpdateTaps: AppUpdateTapState,
    profilePayload: String?,
): Boolean =
    inboundIntentOwnsForeground(
        inboundNotificationTarget != null ||
            appState.signInAlerts.devicesRequest != null ||
            appUpdateTaps.pending != 0 ||
            appUpdateTaps.summaryPending != 0,
        profilePayload,
        readsHeld = appState.suppression.readsHeld,
    )

/** Clears special internal routes superseded when a new chat, share, or link route is admitted. */
internal fun MainActivity.clearCompetingInternalRoutesForInbound() {
    clearCompetingInternalRoutesForInbound(
        appState = appState,
        appUpdateTaps = appUpdateTaps,
        notificationProfileTileRoute = notificationProfileTileRoute,
        notificationInboundState = notificationInboundState,
    )
}

/** Clears special internal routes (including queued Devices and Sign-ins review handoffs) on a superseding route. */
internal fun clearCompetingInternalRoutesForInbound(
    appState: WhiteNoiseAppState,
    appUpdateTaps: AppUpdateTapState,
    notificationProfileTileRoute: NotificationProfileTileRoute,
    notificationInboundState: NotificationInboundState,
) {
    appState.conversationDictation.clearMicrophoneRecovery()
    appUpdateTaps.clearUpdateTap()
    appUpdateTaps.clearSummaryTap()
    notificationProfileTileRoute.dismiss()
    appState.signInAlerts.devicesRequest?.let { appState.signInAlerts.updateDevicesRequest(it) }
    appState.signInAlerts.clearSignInReview()
    notificationInboundState.clearPendingSignInAlertAccount()
}

/** Settles an acknowledged notification tap, retaining its saved bundle only while an early switch lands. */
internal fun MainActivity.settleActivityNotificationTarget(
    handledTarget: NotificationTarget,
    handledRequestId: Long,
) {
    val openContext = mainShellStateHolder.selectedChatOpenContext.value
    val awaitingAccountPublication =
        handledTarget.accountRef != appState.activeAccountRef &&
            openContext.pinnedAccountRef == handledTarget.accountRef &&
            openContext.notificationRouteTraceRequestId == handledRequestId
    if (
        notificationInboundState.settleNotificationTap(
            handledTarget = handledTarget,
            handledRequestId = handledRequestId,
            retainSavedUntilAccountActive = awaitingAccountPublication,
        )
    ) {
        foregroundConversationDismissal.onNotificationRouteHandled()
    }
}

/** Clears saved early-open and sign-in alert bundles once their account publishes or the route completes. */
@Composable
@Suppress("FunctionNaming")
internal fun ClearSettledSavedNotificationRoutesEffect(activity: MainActivity) {
    val state = activity.appState
    val mainShellStateHolder = activity.mainShellStateHolder
    val notificationInboundState = activity.notificationInboundState
    val inboundNotificationTarget = activity.inboundNotificationTarget
    LaunchedEffect(
        state.activeAccountRef,
        state.accounts,
        mainShellStateHolder.selectedChat.value?.id,
        mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef,
        inboundNotificationTarget,
    ) {
        val saved = notificationInboundState.pendingNotificationTap ?: return@LaunchedEffect
        if (notificationInboundState.target != null) return@LaunchedEffect
        val accountSignedOutOrGone =
            state.accounts.isNotEmpty() &&
                state.accounts.none { it.label == saved.accountRef && !it.signedOut }
        val pinnedOpenMatches =
            mainShellStateHolder.selectedChat.value != null &&
                mainShellStateHolder.selectedChatOpenContext.value.pinnedAccountRef == saved.accountRef
        if (state.activeAccountRef == saved.accountRef || accountSignedOutOrGone || !pinnedOpenMatches) {
            notificationInboundState.clearSavedPendingNotificationTap(saved)
        }
    }
    LaunchedEffect(state.signInAlerts.devicesRequest) {
        if (state.signInAlerts.devicesRequest == null) {
            notificationInboundState.clearPendingSignInAlertAccount()
        }
    }
}
