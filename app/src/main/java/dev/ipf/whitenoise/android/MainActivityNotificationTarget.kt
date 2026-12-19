package dev.ipf.whitenoise.android

import android.content.Intent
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
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation

private val INTERNAL_NAVIGATION_ACTIONS =
    setOf(
        NotificationProfileTileRoute.ACTION_OPEN,
        AppUpdateNavigation.ACTION_OPEN_UPDATE,
        PinnedConversationNavigation.ACTION_OPEN,
        SignInAlertNavigation.ACTION_OPEN,
        NotificationNavigation.ACTION_OPEN,
        UserEventNotificationGroup.ACTION_OPEN_SUMMARY,
    )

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
    val signInAlertAccount = SignInAlertNavigation.accountRef(intent, tokens)
    val opensTile = signInAlertAccount == null && notificationProfileTileRoute.accept(intent, tokens)
    val opensUpdate = signInAlertAccount == null && !opensTile && AppUpdateNavigation.isUpdateTap(intent, tokens)
    val opensSummary =
        signInAlertAccount == null &&
            !opensTile &&
            !opensUpdate &&
            UserEventNotificationGroup.isSummaryTap(intent, tokens)
    if (signInAlertAccount == null && !opensTile && !opensUpdate && !opensSummary) return false
    // Supersede any pending chat target (both live and saved) and incompatible internal routes uniformly.
    notificationInboundState.supersedeTap(appState.notificationOpenPriority)
    pinTapGate.supersede()
    appState.conversationDictation.clearMicrophoneRecovery()
    if (signInAlertAccount == null) {
        appState.signInAlerts.devicesRequest?.let { appState.signInAlerts.updateDevicesRequest(it) }
    }
    if (!opensTile) notificationProfileTileRoute.dismiss()
    if (!opensUpdate) onClearUpdateTap()
    if (!opensSummary) onClearSummaryTap()
    signInAlertAccount?.let {
        SignInAlertNavigation.open(it, appState, pinTapGate, notificationInboundState, foregroundConversationDismissal)
        notificationInboundState.rememberPendingSignInAlertAccount(it)
    }
    if (opensUpdate) {
        foregroundConversationDismissal.onNotificationRouteObserved()
        onUpdateTap()
    }
    if (opensSummary) {
        foregroundConversationDismissal.onNotificationRouteObserved()
        onSummaryTap()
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
