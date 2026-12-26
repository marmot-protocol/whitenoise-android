package dev.ipf.whitenoise.android.notifications

import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Authenticates routing fields while SystemUI is allowed to add an unsent reply extra. */
internal class NotificationBoundTap(
    private val preferences: SharedPreferences,
) {
    /** Persist the routing secret before issuing a signature; callers fall back to an immutable tap on failure. */
    fun sign(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
    ): String = signFields(tapFields(notificationKey, tapToken, target))

    /** Validate the complete destination against the current card token using a constant-time signature comparison. */
    fun matches(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
        candidateSignature: String?,
    ): Boolean = matchesFields(tapFields(notificationKey, tapToken, target), candidateSignature)

    /** Authenticate the full action target tuple against a live revocable token. */
    fun signAction(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
    ): String =
        signFields(
            actionFields(kind, actionTarget, tapToken, acceptsInlineReactionChoices, directReaction),
        )

    /** Validate the full action target tuple against the current action token in constant time. */
    @Suppress("LongParameterList") // Matches the complete signed action tuple without wrapper allocation.
    fun matchesAction(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
        candidateSignature: String?,
    ): Boolean =
        matchesFields(
            actionFields(kind, actionTarget, tapToken, acceptsInlineReactionChoices, directReaction),
            candidateSignature,
        )

    private fun signFields(fields: List<String>): String =
        synchronized(secretLock) {
            val secret =
                readSecret() ?: ByteArray(SECRET_BYTES).also {
                    SecureRandom().nextBytes(it)
                    if (!preferences.edit().putString(SECRET_KEY, encode(it)).commit()) {
                        preferences.edit().remove(SECRET_KEY).apply()
                        error("Could not persist notification routing secret")
                    }
                }
            signature(secret, fields)
        }

    private fun matchesFields(
        fields: List<String>,
        candidateSignature: String?,
    ): Boolean {
        val secret = readSecret()
        val candidate = candidateSignature?.takeIf { it.length == SIGNATURE_CHARS }
        return secret != null &&
            candidate != null &&
            MessageDigest.isEqual(
                signature(secret, fields).toByteArray(Charsets.UTF_8),
                candidate.toByteArray(Charsets.UTF_8),
            )
    }

    /** Malformed or missing secrets cannot authenticate a tap and are never replaced during validation. */
    private fun readSecret(): ByteArray? =
        preferences.getString(SECRET_KEY, null)?.let {
            val decoded = runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull()
            decoded?.takeIf { bytes -> bytes.size == SECRET_BYTES }
        }

    private fun tapFields(
        notificationKey: String,
        tapToken: String,
        target: NotificationTarget,
    ): List<String> =
        listOf(
            notificationKey,
            tapToken,
            target.accountRef,
            target.groupIdHex,
            target.messageIdHex.orEmpty(),
            target.kind.name,
        )

    /**
     * Domain-separated action tuple so tap and action signatures can never collide. The read-through message is
     * signed only when there is one, so cards posted by earlier versions keep their signature.
     */
    private fun actionFields(
        kind: NotificationActionKind,
        actionTarget: NotificationActionTarget,
        tapToken: String,
        acceptsInlineReactionChoices: Boolean,
        directReaction: String?,
    ): List<String> =
        listOf(
            ACTION_SIGNATURE_DOMAIN,
            kind.name,
            actionTarget.notificationTag,
            actionTarget.notificationId.toString(),
            tapToken,
            actionTarget.target.accountRef,
            actionTarget.target.groupIdHex,
            actionTarget.target.messageIdHex.orEmpty(),
            actionTarget.target.kind.name,
            acceptsInlineReactionChoices.toString(),
            directReaction.orEmpty(),
        ) + listOfNotNull(actionTarget.readThroughMessageIdHex)

    /** Length prefixes prevent ambiguous field boundaries; reply plaintext is deliberately excluded. */
    private fun signature(
        secret: ByteArray,
        fields: List<String>,
    ): String {
        val input = fields.joinToString(separator = "") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return encode(mac.doFinal(input))
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val SECRET_KEY = "bound_route_secret_v1"
        const val ACTION_SIGNATURE_DOMAIN = "action_v1"
        const val SECRET_BYTES = 32
        const val SIGNATURE_CHARS = 43
        val secretLock = Any()
    }
}
