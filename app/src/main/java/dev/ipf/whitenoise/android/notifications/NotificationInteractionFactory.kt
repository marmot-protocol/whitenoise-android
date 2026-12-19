package dev.ipf.whitenoise.android.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import dev.ipf.whitenoise.android.ui.chats.chatReadIcon

/** Prepared message notification actions that can re-sign inside the card lock or retry without picture chips. */
internal class NotificationMessageActions(
    val refreshInLock: () -> Unit,
    val fallbackToTextChoices: (() -> Unit)?,
)

/** Builds notification actions and navigation intents using the presenter's existing tap-token owner. */
internal class NotificationInteractionFactory(
    private val context: Context,
    private val tapTokens: NotificationTapTokens,
    private val emojiArtworkTimeoutMs: Long = NOTIFICATION_EMOJI_PREPARE_TIMEOUT_MS,
) {
    /** Builds the conversation-level shortcut launch intent without freezing an individual message anchor. */
    fun conversationShortcutOpenIntent(
        update: NotificationUpdateFfi,
        content: LocalNotificationContent,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            NotificationNavigation.fromUpdate(update)?.let { target ->
                // Dynamic conversation shortcuts open the conversation itself without freezing an older message anchor.
                val conversationTarget = target.copy(messageIdHex = null)
                NotificationNavigation.applyToIntent(
                    this,
                    conversationTarget,
                    content.notificationTag,
                    tapTokens.tokenFor(content.notificationTag, conversationTarget.accountRef),
                )
            }
        }

    /** Stable digest of the conversation shortcut's current tap token so credential renewal triggers republication. */
    internal fun shortcutCredentialDigest(
        notificationTag: String,
        accountRef: String,
    ): String = attachmentIdentityDigest(tapTokens.tokenFor(notificationTag, accountRef))

    /**
     * Prepares the card's Reply, Mark read, and quick-reaction chip artwork off the card lock on Android's native
     * conversation template. Without a custom emoji the reactions ride on Reply as text choices; with one, every
     * reaction is a chip Android draws from a picture and Reply takes typed text only. Returns a handle whose
     * [NotificationMessageActions.refreshInLock] attaches and signs the action PendingIntents for the first time
     * inside the card lock, plus a chip-to-text fallback for retrying after Android refuses a first post.
     */
    suspend fun addMessageActions(
        builder: NotificationCompat.Builder,
        actionTarget: NotificationActionTarget,
        actions: List<NotificationActionKind>,
        quickReactions: List<String>,
    ): NotificationMessageActions {
        val chips = notificationReactionChipArtwork(context, quickReactions, emojiArtworkTimeoutMs)
        val attach = {
            builder.clearActions()
            addReplyAndMarkRead(builder, actionTarget, actions, quickReactions.takeIf { chips.isEmpty() }.orEmpty())
            chips.forEach { (reaction, image) -> builder.addAction(reactionChipAction(actionTarget, reaction, image)) }
        }
        val fallback =
            if (chips.isEmpty()) {
                null
            } else {
                val restore = {
                    builder.clearActions()
                    addReplyAndMarkRead(builder, actionTarget, actions, quickReactions)
                }
                restore
            }
        return NotificationMessageActions(refreshInLock = attach, fallbackToTextChoices = fallback)
    }

    /** Adds Reply, offering [textChoices] as its reactions, and Mark read, in the decided order. */
    private fun addReplyAndMarkRead(
        builder: NotificationCompat.Builder,
        actionTarget: NotificationActionTarget,
        actions: List<NotificationActionKind>,
        textChoices: List<String>,
    ) {
        actions.forEach { action ->
            when (action) {
                NotificationActionKind.REPLY -> builder.addAction(replyNotificationAction(actionTarget, textChoices))
                // Reactions ride on Reply as text choices, or follow as picture chips.
                NotificationActionKind.REACT -> Unit
                NotificationActionKind.MARK_READ -> builder.addAction(markReadNotificationAction(actionTarget))
            }
        }
    }

    /**
     * One reaction as a contextual action, which Android draws as a chip above Reply with [image] in full colour.
     * It reacts to the message the card was built for and never opens the app.
     */
    private fun reactionChipAction(
        actionTarget: NotificationActionTarget,
        reaction: String,
        image: Bitmap,
    ): NotificationCompat.Action =
        NotificationCompat.Action
            .Builder(
                IconCompat.createWithBitmap(image),
                reactionChipLabel(reaction, context.resources),
                reactionPendingIntent(actionTarget, reaction),
            ).setContextual(true)
            .setAllowGeneratedReplies(false)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(true)
            .build()

    /** Builds the conversation direct-reply action with optional inline reactions and lock-screen authentication. */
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
            // On Android 12 and later a locked device must unlock before direct reply runs.
            .setAuthenticationRequired(true)
            .build()
    }

    /** Builds a signed immutable broadcast PendingIntent for one direct quick-reaction chip. */
    fun reactionPendingIntent(
        actionTarget: NotificationActionTarget,
        reaction: String,
    ): PendingIntent {
        val signature =
            tapTokens.actionSignatureFor(
                kind = NotificationActionKind.REACT,
                actionTarget = actionTarget,
                acceptsInlineReactionChoices = false,
                directReaction = reaction,
            )
        val intent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                NotificationActions.applyToIntent(
                    this,
                    NotificationActionKind.REACT,
                    actionTarget,
                    directReaction = reaction,
                    signature = signature,
                )
            }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Mark read without opening the app, drawn with the same open envelope as the in-app Mark read commands
     * (#3566). SystemUI may hide action artwork, and the card's small app icon is unchanged.
     * Asking SystemUI for authentication closes the shade even when unlocked. [NotificationActionReceiver]
     * checks the device lock before queueing work.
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

    /** Builds a signed broadcast PendingIntent for Reply or Mark read, keeping only signed Reply mutable. */
    private fun actionPendingIntent(
        actionTarget: NotificationActionTarget,
        kind: NotificationActionKind,
        acceptsInlineReactionChoices: Boolean = false,
    ): PendingIntent {
        val signature =
            tapTokens.actionSignatureFor(
                kind = kind,
                actionTarget = actionTarget,
                acceptsInlineReactionChoices = acceptsInlineReactionChoices,
            )
        val actionIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                NotificationActions.applyToIntent(
                    this,
                    kind,
                    actionTarget,
                    acceptsInlineReactionChoices,
                    signature = signature,
                )
            }
        // Only REPLY accepts SystemUI RemoteInput fill-in, and only when cryptographically bound.
        val mutableFlag =
            if (kind == NotificationActionKind.REPLY && signature != null) {
                PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_IMMUTABLE
            }
        return PendingIntent.getBroadcast(
            context,
            notificationActionRequestCode(kind, actionTarget.notificationTag, actionTarget.target.messageIdHex),
            actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
        )
    }

    /** Builds a destination-scoped content PendingIntent for [update], honoring [tapMessageIdOverride]. */
    fun conversationPendingIntent(
        update: NotificationUpdateFfi,
        tag: String,
        tapMessageIdOverride: String? = null,
    ): PendingIntent {
        val acceptsDraft = update.trigger == NotificationTriggerFfi.NEW_MESSAGE && update.reactionEmoji.isNullOrBlank()
        val target =
            NotificationNavigation.fromUpdate(update)?.let { base ->
                val overrideId =
                    tapMessageIdOverride?.takeIf { it.isNotBlank() && base.kind == NotificationTargetKind.MESSAGE }
                if (overrideId != null) base.copy(messageIdHex = overrideId) else base
            }
        return conversationPendingIntentForTarget(target, tag, acceptsDraft)
    }

    /** Builds a destination-scoped content PendingIntent for [target] under card token key [tag]. */
    internal fun conversationPendingIntentForTarget(
        target: NotificationTarget?,
        tag: String,
        acceptsDraft: Boolean,
    ): PendingIntent {
        val signature = target?.takeIf { acceptsDraft }?.let { tapTokens.signatureFor(tag, it) }
        val tapIntent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                target?.let { destination ->
                    if (signature != null) {
                        NotificationNavigation.applyBoundToIntent(this, destination, tag, signature)
                    } else {
                        val token = tapTokens.tokenFor(tag, destination.accountRef)
                        NotificationNavigation.applyToIntent(this, destination, tag, token)
                    }
                }
            }
        val code =
            if (target != null) {
                notificationTargetRequestCode(tag, target)
            } else {
                NotificationNavigation.requestCode(tag)
            }
        return PendingIntent.getActivity(
            context,
            code,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (signature != null) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
