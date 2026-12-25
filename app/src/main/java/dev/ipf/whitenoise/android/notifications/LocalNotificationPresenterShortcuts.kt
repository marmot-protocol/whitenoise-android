package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.IMPORTANCE_LOW
import android.os.Build
import androidx.core.content.LocusIdCompat
import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Publishes the conversation's identity shortcut before the first post (#3311), so even a brand-new
 * conversation's first card gets Android's conversation layout and picture without a second write. It reuses the
 * resolved pictures or the monogram and never waits on the network. An unchanged snapshot costs nothing, and a
 * failed publication is contained so the card still posts through the existing fallback. The published shortcut
 * is held in [InFlightConversationShortcuts] until the caller releases it after that write, so a Direct Share
 * refresh in between cannot delete it. Returns the held shortcut id, or null when nothing was published or held.
 */
internal suspend fun LocalNotificationPresenter.publishShortcutBeforePost(
    update: NotificationUpdateFfi,
    content: LocalNotificationContent,
    messaging: MessagingPostContext,
    directShareEligible: Boolean,
    isPublishAllowed: () -> Boolean,
): String? {
    val shortcutId = messaging.shortcutId ?: return null
    return withContext(Dispatchers.Default) {
        conversationShortcuts.publishConversationShortcut(
            update = update,
            content = content,
            shortcutId = shortcutId,
            locusId = LocusIdCompat(shortcutId),
            conversationAvatarUrl = messaging.conversationAvatarUrl,
            conversationAvatarBitmap = messaging.conversationAvatarBitmap,
            senderAvatarUrl = messaging.senderAvatarUrl,
            senderAvatarBitmap = messaging.senderAvatarBitmap,
            sender = messaging.sender,
            directShareEligible = directShareEligible,
            isPublishAllowed = isPublishAllowed,
            holdForPost = true,
            identityContact = messaging.identityContact,
        )
    }.takeIf { it }?.let { shortcutId }
}

/**
 * Publishes the separate reaction shortcut before Android classifies the card for its template. A conversation or
 * account cleanup after [channelWriteEpoch] that cleared this reaction shortcut, or its conversation, stops it.
 */
internal suspend fun LocalNotificationPresenter.publishReactionShortcutBeforePost(
    update: NotificationUpdateFfi,
    content: LocalNotificationContent,
    channelWriteEpoch: Long,
    isPublishAllowed: () -> Boolean,
): String? {
    val id =
        reactionConversationShortcutId(update.accountRef, update.groupIdHex)
            ?.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.R } ?: return null
    val allowed = {
        isPublishAllowed() && NotificationChannelWriteGuard.isCurrent(channelWriteEpoch, update.accountRef, id)
    }
    val published =
        withContext(Dispatchers.Default) {
            conversationShortcuts.publishReactionShortcut(
                update,
                content,
                id,
                allowed,
            )
        }
    return id.takeIf { published }
}

/**
 * Resolves the post's target channel and its quietness off-main while rechecking [isWriteAllowed]
 * inside the channel creation lock so a locally deleted conversation or departed account cannot
 * materialize a named child channel. A card posted without its content uses the general channel, so it is dropped when
 * the chat's own channel is off and silent when that channel makes no sound. It is never louder than the chat (#6351),
 * unless the user gave the sender alerts of their own, which win over the chat here as for any other card.
 */
@Suppress("LongParameterList") // Post-routing parameters shared with LocalNotificationPresenter.show().
internal suspend fun LocalNotificationPresenter.resolvePostChannel(
    update: NotificationUpdateFfi,
    existingCardChannel: String?,
    channelShortcutId: String?,
    conversationTitleOverride: String?,
    senderNameOverride: String?,
    redactContent: Boolean,
    vibrationPattern: ConversationVibrationPattern,
    isWriteAllowed: () -> Boolean,
): ResolvedPostChannel? =
    withContext(Dispatchers.Default) {
        if (!isWriteAllowed()) return@withContext null
        val author = profileNotificationSoundAuthor(update)
        val person =
            author
                ?.let { profileNotificationOverrides.get(update.accountRef, it) }
                ?.takeIf { it.mode == ProfileNotificationMode.CUSTOM }
        val personChannel =
            person?.let {
                profileNotificationChannels.existing(
                    accountRef = update.accountRef,
                    author = checkNotNull(author),
                    pattern = it.vibration,
                    title = senderNameOverride ?: update.sender.displayName,
                    redact = redactContent,
                    isWriteAllowed = isWriteAllowed,
                )
            }
        val hiddenChat = if (redactContent && personChannel == null) chatChannel(update, vibrationPattern) else null
        if (isTurnedOff(hiddenChat)) return@withContext null
        val channelId =
            existingCardChannel ?: personChannel ?: conversationNotificationRouting
                .resolveForPost(
                    channel = NotificationChannelSpec.forUpdate(update),
                    conversationShortcutId = channelShortcutId,
                    conversationTitle = conversationTitleOverride,
                    primaryVibrationPattern = vibrationPattern,
                    accountRef = update.accountRef,
                    groupIdHex = update.groupIdHex,
                    isWriteAllowed = isWriteAllowed,
                ).channelId
        val validChannelId = channelId.takeIf { isWriteAllowed() } ?: return@withContext null
        describePostChannel(validChannelId, hiddenChat)
    }

/**
 * A lowered channel is written silently. A channel with no sound and no vibration, such as Agent completions by
 * default, keeps its banner but must not take the audible alert from the next message. A card standing in for
 * [hiddenChat] is also silent when that chat's own channel is lowered or has no sound.
 */
private fun LocalNotificationPresenter.describePostChannel(
    channelId: String,
    hiddenChat: NotificationChannel?,
): ResolvedPostChannel {
    val channel =
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channelId)
        }.getOrNull()
    val chatIsSilent = hiddenChat != null && (hiddenChat.isLowered() || hiddenChat.sound == null)
    return ResolvedPostChannel(
        channelId = channelId,
        quiet = chatIsSilent || channel != null && channel.isLowered(),
        soundless = channel != null && channel.sound == null && !channel.shouldVibrate(),
    )
}

/** True when Android would show nothing posted on [channel], because it or its group is turned off. */
private fun LocalNotificationPresenter.isTurnedOff(channel: NotificationChannel?): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    return isNotificationSummaryChannelBlocked(manager, channel)
}

/** The channel [update] would use if its chat could be named, or null when that is the general one. */
private fun LocalNotificationPresenter.chatChannel(
    update: NotificationUpdateFfi,
    vibrationPattern: ConversationVibrationPattern,
): NotificationChannel? {
    val shortcutId = conversationShortcutId(update.accountRef, update.groupIdHex) ?: return null
    return conversationNotificationRouting.existingChild(
        channel = NotificationChannelSpec.forUpdate(update),
        conversationShortcutId = shortcutId,
        primaryVibrationPattern = vibrationPattern,
    )
}

/** True for a channel set to Silent or turned off. */
private fun NotificationChannel.isLowered(): Boolean = importance in NotificationManager.IMPORTANCE_NONE..IMPORTANCE_LOW
