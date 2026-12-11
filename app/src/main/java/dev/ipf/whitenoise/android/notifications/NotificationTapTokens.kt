package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Tap tokens, each stored with the digest of the account whose notification or widget it opens. */
class NotificationTapTokens internal constructor(
    openPreferences: () -> SharedPreferences,
    private val randomBytes: (ByteArray) -> Unit = secureRandom::nextBytes,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** Uses the provided storage for the lifetime of the token store. */
    constructor(
        preferences: SharedPreferences,
        randomBytes: (ByteArray) -> Unit = secureRandom::nextBytes,
        nowMillis: () -> Long = System::currentTimeMillis,
    ) : this({ preferences }, randomBytes, nowMillis)

    internal val preferences by lazy(openPreferences)
    internal val boundTap by lazy { NotificationBoundTap(preferences) }

    /** A signing/storage failure disables mutable draft handoff without preventing the ordinary notification tap. */
    internal fun signatureFor(
        notificationKey: String,
        target: NotificationTarget,
    ): String? =
        runCatching {
            boundTap.sign(notificationKey, tokenFor(notificationKey, target.accountRef), target)
        }.getOrNull()

    /** Require both this card's live token and its authenticated account/chat/message/kind destination. */
    internal fun isValidTarget(
        notificationKey: String,
        signature: String?,
        target: NotificationTarget,
    ): Boolean {
        val token = preferences.getString(storageKey(notificationKey), null)?.takeIf(::isPlausibleToken) ?: return false
        return boundTap.matches(notificationKey, token, target, signature)
    }

    fun tokenFor(
        notificationKey: String,
        accountRef: String,
    ): String =
        synchronized(tokenMutationLock) {
            val key = storageKey(notificationKey)
            val timeKey = storageTimeKey(notificationKey)
            val owner = attachmentIdentityDigest(accountRef)
            val stamp = preferences.edit().putLong(timeKey, nowMillis()).putString(ownerKeyFor(key), owner)
            preferences.getString(key, null)?.takeIf { isPlausibleToken(it) }?.let {
                stamp.apply()
                return@synchronized it
            }
            val token = newToken()
            stamp.putString(key, token).apply()
            pruneIfNeeded()
            token
        }

    fun remove(notificationKey: String) {
        synchronized(tokenMutationLock) {
            preferences
                .edit()
                .apply {
                    removeToken(storageKey(notificationKey))
                    removeToken(storageKey(actionTokenKey(notificationKey)))
                }.apply()
        }
    }

    /**
     * Drops the tokens of accounts [match] accepts. On Sign Out & Wipe, tokens issued before tokens recorded their
     * account go too, so a notification posted before that by another account opens as a plain launch.
     */
    internal fun removeAccounts(match: AccountResidueMatch) {
        synchronized(tokenMutationLock) {
            val stored = preferences.all
            val gone =
                stored.keys.filter(::isTokenStorageKey).filter { key ->
                    val owner = stored[ownerKeyFor(key)] as? String
                    owner?.let(match::labelToken) ?: match.departed
                }
            val editor = preferences.edit()
            gone.forEach { editor.removeToken(it) }
            check(editor.commit()) { "tap token cleanup not saved" }
        }
    }

    /** Legacy (unsigned) taps: the token must also have been issued for the account the intent names. */
    internal fun isValidForTarget(
        notificationKey: String,
        token: String?,
        target: NotificationTarget,
    ): Boolean {
        val owner =
            preferences
                .getString(ownerKeyFor(storageKey(notificationKey)), null)
                ?.takeIf { isValid(notificationKey, token) }
        return owner != null &&
            MessageDigest.isEqual(
                owner.toByteArray(Charsets.UTF_8),
                attachmentIdentityDigest(target.accountRef).toByteArray(Charsets.UTF_8),
            )
    }

    fun isValid(
        notificationKey: String,
        token: String?,
    ): Boolean {
        val expected =
            preferences
                .getString(storageKey(notificationKey), null)
                ?.takeIf(::isPlausibleToken)
                ?: return false
        val candidate = token?.takeIf { isPlausibleToken(it) } ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8),
        )
    }

    private fun pruneIfNeeded() {
        val tokenKeys =
            preferences.all.keys
                .filter(::isTokenStorageKey)
                .map { key -> key to preferences.getLong(timeStorageKeyForTokenStorageKey(key), Long.MIN_VALUE) }
                .sortedBy { (_, lastUsed) -> lastUsed }
        val overflow = tokenKeys.size - MAX_STORED_TOKENS
        if (overflow <= 0) return
        val editor = preferences.edit()
        tokenKeys.take(overflow).forEach { (key, _) -> editor.removeToken(key) }
        editor.apply()
    }

    internal fun SharedPreferences.Editor.removeToken(key: String) {
        remove(key)
        remove(timeStorageKeyForTokenStorageKey(key))
        remove(ownerKeyFor(key))
    }

    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        randomBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val PREFERENCES_NAME = "notification_tap_tokens"
        private const val TOKEN_KEY_PREFIX = "tap_"
        private const val TOKEN_TIME_KEY_PREFIX = "tap_time_"

        // Not under `tap_`, which marks a token key.
        private const val OWNER_KEY_PREFIX = "owner_"
        private const val ACTION_TOKEN_KEY_PREFIX = "action|"
        private const val TOKEN_BYTES = 24
        private const val TOKEN_ENCODED_LENGTH = 32
        internal const val MAX_STORED_TOKENS = 512

        private val secureRandom = SecureRandom()
        internal val tokenMutationLock = Any()

        /** Opens token preferences only when an issued or received notification actually needs them. */
        fun create(context: Context): NotificationTapTokens {
            val appContext = context.applicationContext
            return NotificationTapTokens({ appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE) })
        }

        internal fun actionTokenKey(notificationTag: String): String = ACTION_TOKEN_KEY_PREFIX + notificationTag

        internal fun storageKey(notificationKey: String): String = TOKEN_KEY_PREFIX + sha256Hex(notificationKey)

        internal fun storageTimeKey(notificationKey: String): String = TOKEN_TIME_KEY_PREFIX + sha256Hex(notificationKey)

        internal fun isPlausibleToken(token: String): Boolean =
            token.length == TOKEN_ENCODED_LENGTH &&
                token.all { char ->
                    char in 'a'..'z' ||
                        char in 'A'..'Z' ||
                        char in '0'..'9' ||
                        char == '-' ||
                        char == '_'
                }

        internal fun isTokenStorageKey(key: String): Boolean {
            return key.startsWith(TOKEN_KEY_PREFIX) && !key.startsWith(TOKEN_TIME_KEY_PREFIX)
        }

        internal fun ownerKeyFor(tokenKey: String): String = OWNER_KEY_PREFIX + tokenKey.removePrefix(TOKEN_KEY_PREFIX)

        private fun timeStorageKeyForTokenStorageKey(key: String): String = TOKEN_TIME_KEY_PREFIX + key.removePrefix(TOKEN_KEY_PREFIX)

        private fun sha256Hex(value: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString(separator = "") { "%02x".format(it) }
    }
}
