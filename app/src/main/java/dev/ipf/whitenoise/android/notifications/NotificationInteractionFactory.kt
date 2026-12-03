package dev.ipf.whitenoise.android.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.chatReadIcon

/** Builds notification actions and navigation intents using the presenter's existing tap-token owner. */
internal class NotificationInteractionFactory(
    private val context: Context,
    private val tapTokens: NotificationTapTokens,
) {
    fun conversationShortcutOpenIntent(
        update: NotificationUpdateFfi,
        content: LocalNotificationContent,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            NotificationNavigation.fromUpdate(update)?.let { target ->
                NotificationNavigation.applyToIntent(
                    this,
                    target,
                    content.notificationTag,
                    tapTokens.tokenFor(content.notificationTag, target.accountRef),
                )
            }
        }

    suspend fun addMessageActions(
        builder: NotificationCompat.Builder,
        actionTarget: NotificationActionTarget,
        actions: List<NotificationActionKind>,
        quickReactions: List<String>,
    ) {
        actions.forEach { action ->
            when (action) {
                NotificationActionKind.REPLY -> builder.addAction(replyNotificationAction(actionTarget, quickReactions))
                // Native reaction choices ride on Reply's RemoteInput.
                NotificationActionKind.REACT -> Unit
                NotificationActionKind.MARK_READ -> builder.addAction(markReadNotificationAction(actionTarget))
            }
        }
        val artwork = notificationReactionChipArtwork(context, quickReactions)
        if (artwork.isEmpty()) return
        builder.extras.apply {
            putString(EXTRA_QUICK_REACTION_TARGET, actionTarget.target.messageIdHex)
            putBundle(
                EXTRA_QUICK_REACTION_CHIPS,
                quickReactionChipsExtra(quickReactions, artwork) { reactionPendingIntent(actionTarget, it) },
            )
        }
    }

    fun replyNotificationAction(
        actionTarget: NotificationActionTarget,
        reactionChoices: List<String>,
    ): NotificationCompat.Action {
        val remoteInput =
            RemoteInput
                .Builder(NotificationActions.KEY_TEXT_REPLY)
                .setLabel(context.getString(R.string.message))
                .setChoices(reactionChoices.toTypedArray())
                .setAllowFreeFormInput(true)
                .setEditChoicesBeforeSending(RemoteInput.EDIT_CHOICES_BEFORE_SENDING_DISABLED)
                .build()
        return NotificationCompat
            .Action
            .Builder(
                R.drawable.ic_stat_whitenoise,
                context.getString(R.string.reply),
                actionPendingIntent(
                    actionTarget,
                    NotificationActionKind.REPLY,
                    acceptsInlineReactionChoices = reactionChoices.isNotEmpty(),
                ),
            ).addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    fun reactionPendingIntent(
        actionTarget: NotificationActionTarget,
        reaction: String,
    ): PendingIntent {
        val intent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                NotificationActions.applyToIntent(
                    this,
                    NotificationActionKind.REACT,
                    actionTarget,
                    directReaction = reaction,
                )
            }
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * Mark read without opening the app, drawn with the same open envelope as the in-app Mark read commands
     * (#3566). SystemUI may hide action artwork, and the card's small app icon is unchanged.
     */
    fun markReadNotificationAction(actionTarget: NotificationActionTarget): NotificationCompat.Action =
        NotificationCompat
            .Action
            .Builder(
                chatReadIcon(markRead = true),
                context.getString(R.string.chat_row_action_mark_read),
                actionPendingIntent(actionTarget, NotificationActionKind.MARK_READ),
            ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()

    private fun actionPendingIntent(
        actionTarget: NotificationActionTarget,
        kind: NotificationActionKind,
        acceptsInlineReactionChoices: Boolean = false,
    ): PendingIntent {
        val actionIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                NotificationActions.applyToIntent(
                    this,
                    kind,
                    actionTarget,
                    acceptsInlineReactionChoices,
                )
            }
        val mutableFlag =
            if (kind == NotificationActionKind.REPLY || kind == NotificationActionKind.REACT) {
                PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_IMMUTABLE
            }
        return PendingIntent.getBroadcast(
            context,
            NotificationActions.requestCode(kind, actionTarget.notificationTag),
            actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
        )
    }

    fun conversationPendingIntent(
        update: NotificationUpdateFfi,
        tag: String,
    ): PendingIntent {
        val acceptsDraft = update.trigger == NotificationTriggerFfi.NEW_MESSAGE && update.reactionEmoji.isNullOrBlank()
        val target = NotificationNavigation.fromUpdate(update)
        val signature = target?.takeIf { acceptsDraft }?.let { tapTokens.signatureFor(tag, it) }
        val tapIntent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                // Key the tap target on the notification tag (per-conversation
                // for messages) so the accumulating card always reopens the
                // same conversation. PendingIntents compare by URI, not extras.
                target?.let { destination ->
                    if (signature != null) {
                        NotificationNavigation.applyBoundToIntent(this, destination, tag, signature)
                    } else {
                        val token = tapTokens.tokenFor(tag, destination.accountRef)
                        NotificationNavigation.applyToIntent(this, destination, tag, token)
                    }
                }
            }
        return PendingIntent.getActivity(
            context,
            NotificationNavigation.requestCode(tag),
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (signature != null) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
