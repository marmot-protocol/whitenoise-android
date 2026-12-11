package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import java.security.MessageDigest

/** Signs a notification action tuple against a live revocable action token for its card tag. */
internal fun NotificationTapTokens.actionSignatureFor(
    kind: NotificationActionKind,
    actionTarget: NotificationActionTarget,
    acceptsInlineReactionChoices: Boolean = false,
    directReaction: String? = null,
): String? =
    runCatching {
        val key = NotificationTapTokens.actionTokenKey(actionTarget.notificationTag)
        val token = tokenFor(key, actionTarget.target.accountRef)
        boundTap.signAction(kind, actionTarget, token, acceptsInlineReactionChoices, directReaction)
    }.getOrNull()

/** Require a live action token owned by the target account and a valid HMAC over the full action tuple. */
internal fun NotificationTapTokens.isValidAction(
    kind: NotificationActionKind,
    actionTarget: NotificationActionTarget,
    acceptsInlineReactionChoices: Boolean,
    directReaction: String?,
    signature: String?,
): Boolean {
    val key = NotificationTapTokens.storageKey(NotificationTapTokens.actionTokenKey(actionTarget.notificationTag))
    val token = preferences.getString(key, null)?.takeIf(NotificationTapTokens::isPlausibleToken)
    val owner = preferences.getString(NotificationTapTokens.ownerKeyFor(key), null)
    val ownerMatches =
        owner != null &&
            MessageDigest.isEqual(
                owner.toByteArray(Charsets.UTF_8),
                attachmentIdentityDigest(actionTarget.target.accountRef).toByteArray(Charsets.UTF_8),
            )
    return token != null &&
        ownerMatches &&
        boundTap.matchesAction(
            kind,
            actionTarget,
            token,
            acceptsInlineReactionChoices,
            directReaction,
            signature,
        )
}

/** Revokes only the action token for [notificationTag], leaving any long-lived shortcut tap token intact. */
internal fun NotificationTapTokens.removeAction(notificationTag: String) {
    if (notificationTag.isBlank()) return
    synchronized(NotificationTapTokens.tokenMutationLock) {
        val key = NotificationTapTokens.storageKey(NotificationTapTokens.actionTokenKey(notificationTag))
        preferences.edit().apply { removeToken(key) }.apply()
    }
}

/** Drops tokens explicitly owned by [accountRef] (used on plain sign-out without touching other accounts). */
internal fun NotificationTapTokens.removeAccount(accountRef: String) {
    if (accountRef.isBlank()) return
    val targetOwner = attachmentIdentityDigest(accountRef)
    synchronized(NotificationTapTokens.tokenMutationLock) {
        val stored = preferences.all
        val gone =
            stored.keys.filter(NotificationTapTokens::isTokenStorageKey).filter { key ->
                val owner = stored[NotificationTapTokens.ownerKeyFor(key)] as? String
                owner != null &&
                    MessageDigest.isEqual(
                        owner.toByteArray(Charsets.UTF_8),
                        targetOwner.toByteArray(Charsets.UTF_8),
                    )
            }
        if (gone.isEmpty()) return
        val editor = preferences.edit()
        gone.forEach { editor.removeToken(it) }
        check(editor.commit()) { "signed-out tap token cleanup not saved" }
    }
}
