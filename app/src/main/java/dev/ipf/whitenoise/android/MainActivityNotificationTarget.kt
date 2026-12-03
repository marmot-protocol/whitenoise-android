package dev.ipf.whitenoise.android

import android.content.Intent
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation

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
    ) { notificationKey, tapToken ->
        tokens.isValid(notificationKey, tapToken)
    }
}

/**
 * The link data [intent] offers for profile and chat-link routing. MainActivity is exported, so another app can name
 * one of this app's internal actions; without the token this app minted for it, its data opens nothing.
 */
internal fun inboundLinkData(
    intent: Intent?,
    tokens: NotificationTapTokens,
): String? = intent?.dataString.takeUnless { isUnauthenticatedInternalAction(intent, tokens) }

/** Whether [intent] names a profile-tile or update action without the token this app minted for it. */
internal fun isUnauthenticatedInternalAction(
    intent: Intent?,
    tokens: NotificationTapTokens,
): Boolean =
    when (intent?.action) {
        NotificationProfileTileRoute.ACTION_OPEN -> !NotificationProfileTileRoute.isTileTap(intent, tokens)
        AppUpdateNavigation.ACTION_OPEN_UPDATE -> !AppUpdateNavigation.isUpdateTap(intent, tokens)
        else -> false
    }
