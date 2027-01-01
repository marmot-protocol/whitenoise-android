package dev.ipf.whitenoise.android.notifications

import android.content.Intent
import android.net.Uri
import androidx.core.app.RemoteInput
import dev.ipf.marmotkit.NotificationUpdateFfi

enum class NotificationActionKind { REPLY, REACT, MARK_READ }

/** What a card's actions act on. [readThroughMessageIdHex] is explained at [NotificationAction]. */
data class NotificationActionTarget(
    val target: NotificationTarget,
    val notificationTag: String,
    val notificationId: Int,
    val readThroughMessageIdHex: String? = null,
)

/**
 * One tapped card action on [target]. [readThroughMessageIdHex] is the newest message the chat held when the card was
 * posted, set only when the card is about a message above it, which would leave the ones between them unread.
 */
data class NotificationAction(
    val kind: NotificationActionKind,
    val target: NotificationTarget,
    val notificationTag: String,
    val notificationId: Int,
    val readThroughMessageIdHex: String? = null,
) {
    /** The message this action marks the chat read through. */
    val markReadMessageIdHex: String get() = readThroughMessageIdHex ?: target.messageIdHex.orEmpty()
}

object NotificationActions {
    const val ACTION_REPLY = "dev.ipf.whitenoise.android.action.REPLY_NOTIFICATION"
    const val ACTION_REACT = "dev.ipf.whitenoise.android.action.REACT_NOTIFICATION"
    const val ACTION_MARK_READ = "dev.ipf.whitenoise.android.action.MARK_NOTIFICATION_READ"
    const val KEY_TEXT_REPLY = "dev.ipf.whitenoise.android.extra.TEXT_REPLY"
    const val KEY_REACTION_CHOICE = "dev.ipf.whitenoise.android.extra.REACTION_CHOICE"

    private const val EXTRA_NOTIFICATION_TAG = "dev.ipf.whitenoise.android.extra.NOTIFICATION_TAG"
    private const val EXTRA_NOTIFICATION_ID = "dev.ipf.whitenoise.android.extra.NOTIFICATION_ID"
    internal const val EXTRA_READ_THROUGH_MESSAGE_ID = "dev.ipf.whitenoise.android.extra.READ_THROUGH_MESSAGE_ID"
    private const val EXTRA_INLINE_REACTION_CHOICES = "dev.ipf.whitenoise.android.extra.INLINE_REACTION_CHOICES"
    internal const val EXTRA_ACTION_SIGNATURE = "dev.ipf.whitenoise.android.extra.ACTION_SIGNATURE"
    private const val LEGACY_EXTRA_REACTION = "dev.ipf.whitenoise.android.extra.REACTION"
    internal const val URI_SCHEME = "whitenoise-notify"

    /**
     * What the actions of [update]'s card act on, or null when it is not about one message. A failed agent run also
     * carries the chat's newest message from its alert's receipt, because the run's own message is an old one.
     */
    fun targetFromUpdate(
        update: NotificationUpdateFfi,
        notificationTag: String,
        notificationId: Int,
    ): NotificationActionTarget? {
        val target = NotificationNavigation.fromUpdate(update) ?: return null
        if (target.kind != NotificationTargetKind.MESSAGE) return null
        if (target.messageIdHex.isNullOrBlank()) return null
        val tag = notificationTag.takeIf { it.isNotBlank() } ?: return null
        val failure = AgentFailureRegistry.receipt(target.accountRef, target.groupIdHex, target.messageIdHex)
        return NotificationActionTarget(target, tag, notificationId, failure?.newestMessageIdHex)
    }

    fun actionUriString(
        kind: NotificationActionKind,
        notificationTag: String,
    ): String = "$URI_SCHEME://action/${kind.name.lowercase()}/${notificationTag.ifBlank { "unknown" }}"

    fun requestCode(
        kind: NotificationActionKind,
        notificationTag: String,
    ): Int = 31 * notificationTag.hashCode() + kind.name.hashCode()

    @Suppress("LongParameterList") // Mirrors the full signed action tuple applied to the broadcast intent.
    fun applyToIntent(
        intent: Intent,
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        acceptsInlineReactionChoices: Boolean = false,
        directReaction: String? = null,
        signature: String? = null,
    ) {
        intent.action = actionName(kind)
        // The URI binds the PendingIntent to the original action, card tag, and direct reaction choice.
        intent.data = expectedNotificationActionUri(kind, actionTarget, directReaction)
        NotificationNavigation.applyTargetExtras(intent, actionTarget.target)
        intent.putExtra(EXTRA_NOTIFICATION_TAG, actionTarget.notificationTag)
        intent.putExtra(EXTRA_NOTIFICATION_ID, actionTarget.notificationId)
        actionTarget.readThroughMessageIdHex?.let { intent.putExtra(EXTRA_READ_THROUGH_MESSAGE_ID, it) }
        if (acceptsInlineReactionChoices) intent.putExtra(EXTRA_INLINE_REACTION_CHOICES, true)
        if (directReaction != null) {
            intent.putExtra(LEGACY_EXTRA_REACTION, directReaction)
        }
        if (signature != null) {
            intent.putExtra(EXTRA_ACTION_SIGNATURE, signature)
        }
    }

    /**
     * The action an intent carries, verified against its expected data URI and bound HMAC signature,
     * reading a Reply that returned a chosen chip as a reaction. Fails closed when unverified.
     */
    @Suppress("ReturnCount") // Each structural and cryptographic gate fails closed independently.
    fun parse(
        intent: Intent?,
        isTrustedActionSignature: (
            kind: NotificationActionKind,
            actionTarget: NotificationActionTarget,
            acceptsInlineReactionChoices: Boolean,
            directReaction: String?,
            signature: String?,
        ) -> Boolean = { _, _, _, _, _ -> false },
    ): NotificationAction? {
        intent ?: return null
        val parsedKind = kindForAction(intent.action) ?: return null
        val target = NotificationNavigation.parseTarget(intent) ?: return null
        val baseAction =
            parseFields(
                actionKind = parsedKind,
                target = target,
                notificationTag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG),
                notificationId =
                    if (intent.hasExtra(EXTRA_NOTIFICATION_ID)) {
                        intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
                    } else {
                        null
                    },
            ) ?: return null
        val actionTarget =
            NotificationActionTarget(
                target = baseAction.target,
                notificationTag = baseAction.notificationTag,
                notificationId = baseAction.notificationId,
                readThroughMessageIdHex = intent.getStringExtra(EXTRA_READ_THROUGH_MESSAGE_ID),
            )
        val acceptsInlineReactionChoices = intent.getBooleanExtra(EXTRA_INLINE_REACTION_CHOICES, false)
        val directReaction = intent.getStringExtra(LEGACY_EXTRA_REACTION)
        if (intent.data != expectedNotificationActionUri(parsedKind, actionTarget, directReaction)) return null
        val signature = intent.getStringExtra(EXTRA_ACTION_SIGNATURE)
        if (
            !isTrustedActionSignature(
                parsedKind,
                actionTarget,
                acceptsInlineReactionChoices,
                directReaction,
                signature,
            )
        ) {
            return null
        }
        val effectiveKind =
            if (parsedKind == NotificationActionKind.REPLY && isInlineReactionChoice(intent)) {
                NotificationActionKind.REACT
            } else {
                parsedKind
            }
        return baseAction.copy(kind = effectiveKind, readThroughMessageIdHex = actionTarget.readThroughMessageIdHex)
    }

    /**
     * The direct value carried by artwork actions and earlier cards, subject to the receiver's allowlist.
     */
    internal fun legacyReaction(intent: Intent): String? =
        normalizeNotificationReaction(
            intent.getStringExtra(LEGACY_EXTRA_REACTION),
        )

    internal fun isInlineReactionChoice(intent: Intent): Boolean =
        intent.getBooleanExtra(EXTRA_INLINE_REACTION_CHOICES, false) &&
            RemoteInput.getResultsSource(intent) == RemoteInput.SOURCE_CHOICE

    fun parseRawFields(
        action: String?,
        accountRef: String?,
        groupIdHex: String?,
        messageIdHex: String?,
        targetKindName: String?,
        notificationTag: String?,
        notificationId: Int?,
    ): NotificationAction? {
        val actionKind = kindForAction(action) ?: return null
        val target = NotificationNavigation.parseTargetExtras(accountRef, groupIdHex, messageIdHex, targetKindName) ?: return null
        return parseFields(actionKind, target, notificationTag, notificationId)
    }

    private fun parseFields(
        actionKind: NotificationActionKind,
        target: NotificationTarget,
        notificationTag: String?,
        notificationId: Int?,
    ): NotificationAction? {
        if (target.kind != NotificationTargetKind.MESSAGE) return null
        if (target.messageIdHex.isNullOrBlank()) return null
        val tag = notificationTag?.takeIf { it.isNotBlank() } ?: return null
        val id = notificationId ?: return null
        return NotificationAction(actionKind, target, tag, id)
    }

    private fun actionName(kind: NotificationActionKind): String =
        when (kind) {
            NotificationActionKind.REPLY -> ACTION_REPLY
            NotificationActionKind.REACT -> ACTION_REACT
            NotificationActionKind.MARK_READ -> ACTION_MARK_READ
        }

    internal fun kindForAction(action: String?): NotificationActionKind? =
        when (action) {
            ACTION_REPLY -> NotificationActionKind.REPLY
            ACTION_REACT -> NotificationActionKind.REACT
            ACTION_MARK_READ -> NotificationActionKind.MARK_READ
            else -> null
        }
}

/**
 * Cheap main-thread structural gate: checks only the action name, URI scheme, and presence of
 * a non-blank signature extra without touching SharedPreferences or cryptographic state.
 */
internal fun hasPlausibleNotificationActionEnvelope(intent: Intent): Boolean =
    NotificationActions.kindForAction(intent.action) != null &&
        intent.data?.scheme == NotificationActions.URI_SCHEME &&
        !intent.getStringExtra(NotificationActions.EXTRA_ACTION_SIGNATURE).isNullOrBlank()

/** Destination-scoped request code so candidate actions for a newer message never mutate a visible card. */
internal fun notificationActionRequestCode(
    kind: NotificationActionKind,
    notificationTag: String,
    messageIdHex: String?,
): Int = java.util.Objects.hash(NotificationActions.requestCode(kind, notificationTag), messageIdHex)

/** Builds the destination-bound URI matching a signed notification action PendingIntent. */
internal fun expectedNotificationActionUri(
    kind: NotificationActionKind,
    actionTarget: NotificationActionTarget,
    directReaction: String? = null,
): Uri {
    val builder =
        Uri
            .parse(NotificationActions.actionUriString(kind, actionTarget.notificationTag))
            .buildUpon()
    actionTarget.target.messageIdHex
        ?.takeIf(String::isNotBlank)
        ?.let(builder::appendPath)
    if (directReaction != null) {
        builder.appendPath(directReaction)
    }
    return builder.build()
}

internal fun ByteArray.toLowercaseHexString(): String =
    buildString(size * 2) {
        this@toLowercaseHexString.forEach { byte ->
            val value = byte.toInt() and HEX_BYTE_MASK
            append(HEX_DIGITS[value ushr HEX_NIBBLE_SHIFT])
            append(HEX_DIGITS[value and HEX_NIBBLE_MASK])
        }
    }

internal fun normalizeNotificationReaction(raw: String?): String? {
    val reaction = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val codePoints = reaction.codePointCount(0, reaction.length)
    return reaction.takeIf { codePoints <= MAX_NOTIFICATION_REACTION_CODE_POINTS }
}

private const val MAX_NOTIFICATION_REACTION_CODE_POINTS = 32
private const val HEX_BYTE_MASK = 0xff
private const val HEX_NIBBLE_SHIFT = 4
private const val HEX_NIBBLE_MASK = 0x0f
private const val HEX_DIGITS = "0123456789abcdef"
