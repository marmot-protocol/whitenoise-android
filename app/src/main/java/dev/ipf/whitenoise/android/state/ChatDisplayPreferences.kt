package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

internal object ChatScreenshotPreferences {
    private const val KEY_ALLOW = "allow_chat_screenshots"

    fun readAllowChatScreenshots(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_ALLOW, true)

    fun readAllowChatScreenshots(context: Context): Boolean =
        readAllowChatScreenshots(context.applicationContext.getSharedPreferences("whitenoise", Context.MODE_PRIVATE))

    fun writeAllowChatScreenshots(
        preferences: SharedPreferences,
        enabled: Boolean,
    ) {
        editAllowChatScreenshots(preferences.edit(), enabled).apply()
    }

    fun editAllowChatScreenshots(
        editor: SharedPreferences.Editor,
        enabled: Boolean,
    ): SharedPreferences.Editor = editor.putBoolean(KEY_ALLOW, enabled)
}

internal object LongMessageCollapsePreferences {
    internal const val KEY_PREFIX = "collapse_long_messages:"

    fun normalizedAccountRef(accountRef: String?): String? = normalizedTrimmed(accountRef)

    fun normalizedGroupId(groupIdHex: String): String? = normalizedLowerHex(groupIdHex)

    fun preferenceKey(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        val group = normalizedGroupId(groupIdHex) ?: return null
        return "$KEY_PREFIX$account:$group"
    }

    fun readCollapseLongMessages(
        preferences: SharedPreferences,
        accountRef: String?,
        groupIdHex: String,
    ): Boolean = preferenceKey(accountRef, groupIdHex)?.let { readCollapseLongMessagesByKey(preferences, it) } ?: true

    fun readCollapseLongMessagesByKey(
        preferences: SharedPreferences,
        key: String,
    ): Boolean = preferences.getBoolean(key, true)

    fun writeCollapseLongMessages(
        preferences: SharedPreferences,
        accountRef: String?,
        groupIdHex: String,
        enabled: Boolean,
    ) {
        val key = preferenceKey(accountRef, groupIdHex) ?: return
        writeCollapseLongMessagesByKey(preferences, key, enabled)
    }

    fun writeCollapseLongMessagesByKey(
        preferences: SharedPreferences,
        key: String,
        enabled: Boolean,
    ) {
        preferences.edit().apply { if (enabled) remove(key) else putBoolean(key, false) }.apply()
    }

    fun chatGroupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> {
        val account = normalizedAccountRef(accountRef) ?: return emptySet()
        val prefix = "$KEY_PREFIX$account:"
        return preferences.all.keys
            .filter { it.startsWith(prefix) }
            .mapNotNullTo(mutableSetOf()) { normalizedGroupId(it.removePrefix(prefix)) }
    }
}

/** Observable, account-scoped view of the persisted long-message preference. */
internal class LongMessageCollapseState(
    registry: ScopedCacheRegistry,
    private val preferences: SharedPreferences,
    maxEntries: Int,
) {
    private val mutationLock = Any()

    private val values =
        ScopedCache<String, MutableState<Boolean>>(
            registry = registry,
            name = "collapse-long-messages",
            maxEntries = maxEntries,
            observable = true,
        )

    fun collapseLongMessages(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean {
        val key = LongMessageCollapsePreferences.preferenceKey(accountRef, groupIdHex) ?: return true
        return synchronized(mutationLock) {
            values
                .getOrPut(key) {
                    mutableStateOf(LongMessageCollapsePreferences.readCollapseLongMessagesByKey(preferences, key))
                }.value
        }
    }

    fun updateCollapseLongMessages(
        accountRef: String?,
        groupIdHex: String,
        enabled: Boolean,
    ) {
        val key = LongMessageCollapsePreferences.preferenceKey(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            values.getOrPut(key) { mutableStateOf(enabled) }.value = enabled
            LongMessageCollapsePreferences.writeCollapseLongMessagesByKey(preferences, key, enabled)
        }
    }

    fun moveGroup(
        accountRef: String,
        previousId: String,
        currentId: String,
    ) {
        val oldKey = LongMessageCollapsePreferences.preferenceKey(accountRef, previousId)
        val newKey = LongMessageCollapsePreferences.preferenceKey(accountRef, currentId)
        val movable = oldKey != null && newKey != null && oldKey != newKey
        if (!movable) return
        synchronized(mutationLock) {
            if (!preferences.contains(oldKey)) return
            val oldValue = LongMessageCollapsePreferences.readCollapseLongMessagesByKey(preferences, oldKey)
            val hasNew = preferences.contains(newKey)
            val editor = preferences.edit().remove(oldKey)
            if (!hasNew) editor.putBoolean(newKey, oldValue)
            check(editor.commit()) { "long-message collapse move not saved" }
            values.remove(oldKey)
            if (!hasNew) values.getOrPut(newKey) { mutableStateOf(oldValue) }.value = oldValue
        }
    }
}
