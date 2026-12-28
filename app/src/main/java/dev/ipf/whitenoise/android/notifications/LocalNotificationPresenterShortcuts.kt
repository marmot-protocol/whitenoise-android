package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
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

/** A resolved Android route for a redacted first delivery. With no child, post quietly on the shared channel. */
internal data class RedactedFirstPostRoute(
    val existingChildId: String?,
    val allowAlert: Boolean = true,
) {
    val mayAlert: Boolean get() = allowAlert && existingChildId != null
}

/**
 * Resolves the post's target channel and its quietness off-main while rechecking [isWriteAllowed]
 * inside the channel creation lock so a locally deleted conversation or departed account cannot
 * materialize a named child channel. A redacted card uses the chat's own channel only when it already exists.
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
    redactedFirstPostRoute: RedactedFirstPostRoute? = null,
    forceQuiet: Boolean = false,
    isWriteAllowed: () -> Boolean,
): ResolvedPostChannel? =
    withContext(Dispatchers.Default) {
        if (!isWriteAllowed()) return@withContext null
        val category = NotificationChannelSpec.forUpdate(update)
        val channelId =
            existingCardChannel ?: profileNotificationSoundAuthor(update)?.let { author ->
                val selection = profileNotificationOverrides.get(update.accountRef, author)
                if (selection.mode == ProfileNotificationMode.CUSTOM) {
                    profileNotificationChannels.existing(
                        accountRef = update.accountRef,
                        author = author,
                        pattern = selection.vibration,
                        title = senderNameOverride ?: update.sender.displayName,
                        redact = redactContent,
                        isWriteAllowed = isWriteAllowed,
                    )
                } else {
                    null
                }
            } ?: redactedFirstPostRoute?.let { it.existingChildId ?: category.id }
                ?: conversationShortcutId(update.accountRef, update.groupIdHex)?.takeIf { redactContent }?.let { id ->
                    conversationNotificationRouting.existingChild(category, id, vibrationPattern)?.id
                } ?: conversationNotificationRouting
                .resolveForPost(
                    channel = category,
                    conversationShortcutId = channelShortcutId,
                    conversationTitle = conversationTitleOverride,
                    primaryVibrationPattern = vibrationPattern,
                    accountRef = update.accountRef,
                    groupIdHex = update.groupIdHex,
                    isWriteAllowed = isWriteAllowed,
                ).channelId
        val validChannelId = channelId.takeIf { isWriteAllowed() } ?: return@withContext null
        // A lowered channel is written silently. A channel with no sound and no vibration, such as Agent completions
        // by default, keeps its banner but must not take the audible alert from the next message.
        val channel =
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(validChannelId)
            }.getOrNull()
        resolvedPostChannel(validChannelId, channel, redactedFirstPostRoute?.existingChildId, forceQuiet)
    }
