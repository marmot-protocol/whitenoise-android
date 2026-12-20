package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.QUICK_REACTION_SETTING
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.resolveSetting
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences

// A card offers up to six quick reactions, as text choices on Reply or, with a custom emoji, as picture chips.
// Android shows the chips that fit one row, so fewer than six may be visible.
internal const val MAX_NOTIFICATION_QUICK_REACTIONS = 6

/** Resolves the shortcuts for the account and chat that own the card. */
internal fun notificationQuickReactionChoices(
    context: Context,
    owner: SettingOwner? = null,
    groupIdHex: String? = null,
): List<String> {
    val appState = (context.applicationContext as? WhiteNoiseApplication)?.appState
    val choices =
        when {
            appState == null -> RecentEmojiPreferences.loadQuickReactions(context)
            owner != null && groupIdHex != null -> {
                appState.resolveSetting(QUICK_REACTION_SETTING, SettingScope.Chat(owner, groupIdHex)).value
            }
            else -> appState.settingForDevice(QUICK_REACTION_SETTING).value
        }
    return notificationQuickReactionChoices(choices)
}

/** Uses the notification's recipient even when a different account is active. */
internal fun cardReactionChoices(
    context: Context,
    update: NotificationUpdateFfi,
): List<String> {
    val owner = SettingOwner(update.accountRef, update.receiver.accountIdHex)
    return notificationQuickReactionChoices(context, owner, update.groupIdHex)
}

/** A cold action can recover the account identity from the matching active conversation card. */
internal fun notificationActionQuickReactions(
    application: WhiteNoiseApplication,
    action: NotificationAction,
): List<String> {
    val ref = action.target.accountRef
    val owner = application.appState.settingOwner(ref) ?: activeNotificationOwner(application, action)
    return notificationQuickReactionChoices(application, owner, action.target.groupIdHex)
}

/** MessagingStyle stores the receiving account ID on the posting app's own card. */
private fun activeNotificationOwner(
    context: Context,
    action: NotificationAction,
): SettingOwner? {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return null
    val active = runCatching { manager.activeNotifications }.getOrNull().orEmpty()
    val card = active.firstOrNull { it.tag == action.notificationTag && it.id == action.notificationId } ?: return null
    val id =
        NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card.notification)
            ?.user
            ?.key ?: return null
    return SettingOwner(action.target.accountRef, id)
}

internal fun notificationQuickReactionChoices(stored: List<String>): List<String> =
    stored
        .mapNotNull(::normalizeNotificationReaction)
        .distinct()
        .take(MAX_NOTIFICATION_QUICK_REACTIONS)
