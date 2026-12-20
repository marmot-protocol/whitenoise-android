package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import dev.ipf.whitenoise.android.updates.AppUpdateNotifier
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Tap tokens, each stored with the digest of the account whose notification or widget it opens. */
class NotificationTapTokens internal constructor(
    openPreferences: () -> SharedPreferences,
    private val randomBytes: (ByteArray) -> Unit = secureRandom::nextBytes,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val protectedKeys: () -> Set<String>? = { emptySet() },
) {
    constructor(
        preferences: SharedPreferences,
        randomBytes: (ByteArray) -> Unit = secureRandom::nextBytes,
        nowMillis: () -> Long = System::currentTimeMillis,
        protectedKeys: () -> Set<String>? = { emptySet() },
    ) : this({ preferences }, randomBytes, nowMillis, protectedKeys)

    internal val preferences by lazy(openPreferences)
    internal val boundTap by lazy { NotificationBoundTap(preferences) }

    internal fun signatureFor(
        notificationKey: String,
        target: NotificationTarget,
    ): String? =
        runCatching {
            boundTap.sign(notificationKey, tokenFor(notificationKey, target.accountRef), target)
        }.getOrNull()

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
            val stamp =
                preferences
                    .edit()
                    .putLong(storageTimeKey(notificationKey), nowMillis())
                    .putString(ownerKeyFor(key), attachmentIdentityDigest(accountRef))
            preferences.getString(key, null)?.takeIf(::isPlausibleToken)?.let {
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

    internal fun removeAccounts(match: AccountResidueMatch) {
        synchronized(tokenMutationLock) {
            val stored = preferences.all
            val gone =
                stored.keys.filter(::isTokenStorageKey).filter { key ->
                    when (val owner = stored[ownerKeyFor(key)] as? String) {
                        null -> match.departed
                        deviceOwnerDigest -> match.emptyInventory
                        else -> match.labelToken(owner)
                    }
                }
            val editor = preferences.edit()
            gone.forEach { editor.removeToken(it) }
            check(editor.commit()) { "tap token cleanup not saved" }
        }
    }

    internal fun isValidForTarget(
        notificationKey: String,
        token: String?,
        target: NotificationTarget,
    ): Boolean {
        val owner =
            preferences
                .getString(ownerKeyFor(storageKey(notificationKey)), null)
                ?.takeIf { isValid(notificationKey, token) }
                ?: return false
        return constantTimeEquals(owner, attachmentIdentityDigest(target.accountRef))
    }

    fun isValid(
        notificationKey: String,
        token: String?,
    ): Boolean {
        val stored = preferences.getString(storageKey(notificationKey), null)?.takeIf(::isPlausibleToken)
        val candidate = token?.takeIf(::isPlausibleToken)
        return stored != null &&
            candidate != null &&
            MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), candidate.toByteArray(Charsets.UTF_8))
    }

    /** Prunes oldest unprotected credentials above [MAX_STORED_TOKENS], preserving active card and shortcut keys. */
    private fun pruneIfNeeded() {
        val tokenKeys =
            preferences.all.keys
                .filter(::isTokenStorageKey)
                .map { key -> key to preferences.getLong(timeKeyFor(key), Long.MIN_VALUE) }
                .sortedBy { (_, lastUsed) -> lastUsed }
        val overflow = tokenKeys.size - MAX_STORED_TOKENS
        if (overflow <= 0) return
        val activeKeys = runCatching { protectedKeys() }.getOrNull() ?: return
        val protectedStorageKeys =
            activeKeys
                .flatMapTo(mutableSetOf()) { key -> listOf(storageKey(key), storageKey(actionTokenKey(key))) }
        val evictable = tokenKeys.filterNot { (key, _) -> key in protectedStorageKeys }
        if (evictable.isNotEmpty()) {
            val editor = preferences.edit()
            evictable.take(overflow).forEach { (key, _) -> editor.removeToken(key) }
            editor.apply()
        }
    }

    internal fun SharedPreferences.Editor.removeToken(key: String) {
        remove(key).remove(timeKeyFor(key)).remove(ownerKeyFor(key))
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
        private const val OWNER_KEY_PREFIX = "owner_"
        private const val ACTION_TOKEN_KEY_PREFIX = "action|"
        private const val TOKEN_BYTES = 24
        private const val TOKEN_ENCODED_LENGTH = 32
        internal const val MAX_STORED_TOKENS = 512
        internal const val DEVICE_SCOPED_OWNER = "device-scoped-owner"
        private val deviceOwnerDigest by lazy { attachmentIdentityDigest(DEVICE_SCOPED_OWNER) }

        private val secureRandom = SecureRandom()
        internal val tokenMutationLock = Any()

        /** Creates the process tap-token store backed by live notification and shortcut protection. */
        fun create(context: Context): NotificationTapTokens {
            val appContext = context.applicationContext
            return NotificationTapTokens(
                openPreferences = { appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE) },
                protectedKeys = { activeProtectedNotificationKeys(appContext) },
            )
        }

        /**
         * Collects notification keys backing active status-bar cards, live shortcuts, and singleton routes.
         * Returns null when either platform query fails so pruning skips instead of evicting live credentials.
         */
        internal fun activeProtectedNotificationKeys(context: Context): Set<String>? =
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return null
                val activeNotifications = manager.activeNotifications.orEmpty()
                val shortcutFlags =
                    ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or
                        ShortcutManagerCompat.FLAG_MATCH_CACHED or
                        ShortcutManagerCompat.FLAG_MATCH_PINNED
                val shortcuts = ShortcutManagerCompat.getShortcuts(context, shortcutFlags)
                buildSet {
                    add(NotificationProfileTileRoute.TAP_KEY)
                    add("user-event-group-summary")
                    activeNotifications.forEach { sbn ->
                        val tag = sbn.tag?.takeIf(String::isNotBlank) ?: return@forEach
                        add(tag)
                        val isSignInAlert =
                            sbn.id == SignInAlertNotifier.REVIEW_ID || sbn.id == SignInAlertNotifier.COMPROMISE_ID
                        if (isSignInAlert && tag.contains('|')) {
                            add(SignInAlertNavigation.tapKey(tag.substringAfter('|'), sbn.id))
                        }
                        if (sbn.id == AppUpdateNotifier.NOTIFICATION_ID) {
                            sbn.notification
                                ?.extras
                                ?.getString(AppUpdateNotifier.EXTRA_TAP_KEY)
                                ?.takeIf(String::isNotBlank)
                                ?.let(::add)
                        }
                    }
                    shortcuts.forEach { shortcut ->
                        NotificationNavigation.notificationKeyFrom(shortcut.intent)?.let(::add)
                    }
                }
            }.getOrNull()

        internal fun actionTokenKey(notificationTag: String): String = ACTION_TOKEN_KEY_PREFIX + notificationTag

        internal fun storageKey(notificationKey: String): String = TOKEN_KEY_PREFIX + sha256Hex(notificationKey)

        internal fun storageTimeKey(key: String): String = TOKEN_TIME_KEY_PREFIX + sha256Hex(key)

        internal fun isPlausibleToken(token: String): Boolean =
            token.length == TOKEN_ENCODED_LENGTH &&
                token.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

        internal fun isTokenStorageKey(key: String): Boolean {
            if (key.startsWith(TOKEN_TIME_KEY_PREFIX)) return false
            return key.startsWith(TOKEN_KEY_PREFIX)
        }

        internal fun ownerKeyFor(tokenKey: String): String = OWNER_KEY_PREFIX + tokenKey.removePrefix(TOKEN_KEY_PREFIX)

        private fun timeKeyFor(key: String): String = TOKEN_TIME_KEY_PREFIX + key.removePrefix(TOKEN_KEY_PREFIX)

        private fun constantTimeEquals(
            left: String,
            right: String,
        ): Boolean = MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
    }
}
