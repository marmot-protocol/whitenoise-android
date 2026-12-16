package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/** Per-group override for wide group message layout. Null inherits the global default. */
enum class WideGroupMessagesOverride {
    ON,
    OFF,
}

/**
 * Device-local storage for the global wide-group-messages default and account-scoped per-group overrides.
 * Chat keys follow the `<prefix><trimmedAccount>:<lowercaseGroupId>` shape cleared by [AccountResidueStores].
 */
internal object WideGroupMessagesPreferences {
    internal const val KEY_GLOBAL_DEFAULT = "wide_group_messages_global"
    internal const val CHAT_KEY_PREFIX = "wide_group_messages_chat:"

    /** Builds the account- and group-scoped preference key, or null when either identifier is blank. */
    fun chatKey(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef)
        val group = LongMessageCollapsePreferences.normalizedGroupId(groupIdHex)
        return if (account != null && group != null) "$CHAT_KEY_PREFIX$account:$group" else null
    }

    /** Reads the device-wide default (defaults to false, keeping sender photos visible beside group messages). */
    fun readGlobalDefault(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_GLOBAL_DEFAULT, false)

    /** Persists the device-wide default. */
    fun writeGlobalDefault(
        preferences: SharedPreferences,
        enabled: Boolean,
    ) {
        preferences.edit().putBoolean(KEY_GLOBAL_DEFAULT, enabled).apply()
    }

    /** Reads a stored per-group override for [key], or null when the group follows the global default. */
    fun readOverrideByKey(
        preferences: SharedPreferences,
        key: String,
    ): WideGroupMessagesOverride? =
        if (!preferences.contains(key)) {
            null
        } else if (preferences.getBoolean(key, false)) {
            WideGroupMessagesOverride.ON
        } else {
            WideGroupMessagesOverride.OFF
        }

    /** Persists [override] for [key], removing the key when [override] is null. */
    fun writeOverrideByKey(
        preferences: SharedPreferences,
        key: String,
        override: WideGroupMessagesOverride?,
    ) {
        val editor = preferences.edit()
        when (override) {
            null -> editor.remove(key)
            WideGroupMessagesOverride.ON -> editor.putBoolean(key, true)
            WideGroupMessagesOverride.OFF -> editor.putBoolean(key, false)
        }
        editor.apply()
    }

    /** Resolves the effective wide-group-messages boolean from the global default and optional per-group override. */
    fun resolveEffective(
        globalDefaultEnabled: Boolean,
        override: WideGroupMessagesOverride?,
    ): Boolean =
        when (override) {
            WideGroupMessagesOverride.ON -> true
            WideGroupMessagesOverride.OFF -> false
            null -> globalDefaultEnabled
        }

    /** Returns normalized group IDs with an explicit override stored for [accountRef]. */
    fun chatGroupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> {
        val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef) ?: return emptySet()
        val prefix = "$CHAT_KEY_PREFIX$account:"
        return preferences.all.keys
            .filter { it.startsWith(prefix) }
            .mapNotNullTo(mutableSetOf()) { LongMessageCollapsePreferences.normalizedGroupId(it.removePrefix(prefix)) }
    }
}
