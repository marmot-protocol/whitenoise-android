package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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
        val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef) ?: return null
        val group = LongMessageCollapsePreferences.normalizedGroupId(groupIdHex) ?: return null
        return "$CHAT_KEY_PREFIX$account:$group"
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
}

/** Observable Compose-backed holder for the global default and account-scoped per-group overrides. */
internal class WideGroupMessagesState(
    registry: ScopedCacheRegistry,
    private val preferences: SharedPreferences,
    maxEntries: Int,
) {
    var globalDefaultEnabled: Boolean by mutableStateOf(
        WideGroupMessagesPreferences.readGlobalDefault(preferences),
    )
        private set

    private val overrides =
        ScopedCache<String, MutableState<WideGroupMessagesOverride?>>(
            registry = registry,
            name = "wide-group-messages",
            maxEntries = maxEntries,
            observable = true,
        )

    /** Updates and persists the global default for all groups without an explicit override. */
    fun updateGlobalDefault(enabled: Boolean) {
        if (globalDefaultEnabled == enabled) return
        globalDefaultEnabled = enabled
        WideGroupMessagesPreferences.writeGlobalDefault(preferences, enabled)
    }

    /** Returns the explicit override for [accountRef] and [groupIdHex], or null when inheriting global default. */
    fun overrideFor(
        accountRef: String?,
        groupIdHex: String,
    ): WideGroupMessagesOverride? {
        val key = WideGroupMessagesPreferences.chatKey(accountRef, groupIdHex) ?: return null
        return overrides
            .getOrPut(key) {
                mutableStateOf(WideGroupMessagesPreferences.readOverrideByKey(preferences, key))
            }.value
    }

    /** Updates and persists the per-group override; null clears it so the group follows the global default. */
    fun updateOverride(
        accountRef: String?,
        groupIdHex: String,
        override: WideGroupMessagesOverride?,
    ) {
        val key = WideGroupMessagesPreferences.chatKey(accountRef, groupIdHex) ?: return
        overrides.getOrPut(key) { mutableStateOf(override) }.value = override
        WideGroupMessagesPreferences.writeOverrideByKey(preferences, key, override)
    }

    /** Returns whether wide group messages are active for [accountRef] in [groupIdHex]. */
    fun isWideGroupMessages(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean {
        val override = overrideFor(accountRef, groupIdHex)
        return WideGroupMessagesPreferences.resolveEffective(globalDefaultEnabled, override)
    }
}
