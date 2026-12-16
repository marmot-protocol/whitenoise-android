package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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

    private val mutationLock = Any()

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
        return synchronized(mutationLock) {
            overrides
                .getOrPut(key) {
                    mutableStateOf(WideGroupMessagesPreferences.readOverrideByKey(preferences, key))
                }.value
        }
    }

    /** Updates and persists the per-group override; null clears it so the group follows the global default. */
    fun updateOverride(
        accountRef: String?,
        groupIdHex: String,
        override: WideGroupMessagesOverride?,
    ) {
        val key = WideGroupMessagesPreferences.chatKey(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            overrides.getOrPut(key) { mutableStateOf(override) }.value = override
            WideGroupMessagesPreferences.writeOverrideByKey(preferences, key, override)
        }
    }

    /** Returns whether wide group messages are active for [accountRef] in [groupIdHex]. */
    fun isWideGroupMessages(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean {
        val override = overrideFor(accountRef, groupIdHex)
        return WideGroupMessagesPreferences.resolveEffective(globalDefaultEnabled, override)
    }

    /** Moves a per-group override across an MLS group upgrade without overwriting a newer choice on [currentId]. */
    fun moveGroup(
        accountRef: String,
        previousId: String,
        currentId: String,
    ) {
        val oldKey = WideGroupMessagesPreferences.chatKey(accountRef, previousId)
        val newKey = WideGroupMessagesPreferences.chatKey(accountRef, currentId)
        val movable = oldKey != null && newKey != null && oldKey != newKey
        if (!movable) return
        synchronized(mutationLock) {
            if (!preferences.contains(oldKey)) return
            val oldOverride = WideGroupMessagesPreferences.readOverrideByKey(preferences, oldKey)
            val hasNew = preferences.contains(newKey)
            val editor = preferences.edit().remove(oldKey)
            if (!hasNew && oldOverride != null) {
                editor.putBoolean(newKey, oldOverride == WideGroupMessagesOverride.ON)
            }
            check(editor.commit()) { "wide group messages move not saved" }
            overrides.remove(oldKey)
            if (!hasNew && oldOverride != null) {
                overrides.getOrPut(newKey) { mutableStateOf(oldOverride) }.value = oldOverride
            }
        }
    }
}

/** Device-wide default for omitting sender photos beside incoming group messages for wider bubbles. */
val WhiteNoiseAppState.wideGroupMessagesGlobalDefault: Boolean
    get() = wideGroupMessagesState.globalDefaultEnabled

/** Updates the device-wide default for wide group messages. */
fun WhiteNoiseAppState.updateWideGroupMessagesGlobalDefault(enabled: Boolean) {
    wideGroupMessagesState.updateGlobalDefault(enabled)
}

/** Explicit per-group wide-message override for [accountRef], or null to inherit the global default. */
fun WhiteNoiseAppState.wideGroupMessagesOverrideInGroup(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): WideGroupMessagesOverride? = wideGroupMessagesState.overrideFor(accountRef, groupIdHex)

/** Updates the per-group wide-message override for [accountRef]; null clears it to follow the global default. */
fun WhiteNoiseAppState.updateWideGroupMessagesOverrideInGroup(
    groupIdHex: String,
    override: WideGroupMessagesOverride?,
    accountRef: String? = activeAccountRef,
) {
    wideGroupMessagesState.updateOverride(accountRef, groupIdHex, override)
}

/** Whether incoming messages in [groupIdHex] use the wide group layout for [accountRef]. */
fun WhiteNoiseAppState.wideGroupMessagesInGroup(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): Boolean = wideGroupMessagesState.isWideGroupMessages(accountRef, groupIdHex)
