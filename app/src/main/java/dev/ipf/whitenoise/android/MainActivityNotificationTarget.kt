package dev.ipf.whitenoise.android

import android.content.Intent
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapGate
import dev.ipf.whitenoise.android.notifications.SignInAlertNavigation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation

private val INTERNAL_NAVIGATION_ACTIONS =
    setOf(
        NotificationProfileTileRoute.ACTION_OPEN,
        AppUpdateNavigation.ACTION_OPEN_UPDATE,
        PinnedConversationNavigation.ACTION_OPEN,
        SignInAlertNavigation.ACTION_OPEN,
        NotificationNavigation.ACTION_OPEN,
    )

/**
 * Authenticates and consumes internal Activity actions (`SignInAlert`, Quick Settings profile tile, and app-update
 * notification taps). Unauthenticated external callers are ignored and never supersede pending routes.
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
): Boolean {
    val signInAlertAccount = SignInAlertNavigation.accountRef(intent, tokens)
    val opensTile = signInAlertAccount == null && notificationProfileTileRoute.accept(intent, tokens)
    val opensUpdate = signInAlertAccount == null && !opensTile && AppUpdateNavigation.isUpdateTap(intent, tokens)
    if (signInAlertAccount == null && !opensTile && !opensUpdate) return false
    // Before the sign-in alert clears the pending tap, so that tap's open priority is released with it.
    notificationInboundState.supersedeTap(appState.notificationOpenPriority)
    signInAlertAccount?.let {
        SignInAlertNavigation.open(it, appState, pinTapGate, notificationInboundState, foregroundConversationDismissal)
    }
    if (opensUpdate) {
        pinTapGate.supersede()
        onUpdateTap()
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
