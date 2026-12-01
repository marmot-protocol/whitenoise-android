package dev.ipf.whitenoise.android

import android.content.Intent
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget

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
