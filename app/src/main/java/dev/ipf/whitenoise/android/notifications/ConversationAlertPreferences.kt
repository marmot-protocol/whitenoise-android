package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Device-local presentation choices, independent of MDK mute and Android channel settings. */
internal class ConversationAlertPreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences("whitenoise.conversation_alerts", Context.MODE_PRIVATE),
) {
    private val mutationLock = Any()
    private val _state =
        MutableStateFlow(preferences.all.mapNotNull { (key, value) -> (value as? Boolean)?.let { key to it } }.toMap())
    val state: StateFlow<Map<String, Boolean>> = _state.asStateFlow()

    fun choice(
        accountRef: String,
        groupIdHex: String,
        channel: NotificationChannelSpec,
    ): Boolean? = key(accountRef, groupIdHex, channel)?.let { _state.value[it] }

    fun setEnabled(
        accountRef: String,
        groupIdHex: String,
        channel: NotificationChannelSpec,
        enabled: Boolean,
    ): Boolean =
        synchronized(mutationLock) {
            val key = key(accountRef, groupIdHex, channel) ?: return@synchronized false
            val index = indexKey(accountRef)
            val ids = preferences.getStringSet(index, null)
            val editor = preferences.edit()
            editor.putBoolean(key, enabled)
            editor.putStringSet(index, ids.orEmpty() + groupIdHex)
            val committed = editor.commit()
            if (committed) {
                _state.value = _state.value + (key to enabled)
            } else {
                val rollback = preferences.edit()
                _state.value[key]?.let { rollback.putBoolean(key, it) } ?: rollback.remove(key)
                rollback.putStringSet(index, ids)
                rollback.apply()
            }
            committed
        }

    /** Transfer only channels that have a user choice, publishing the updated map in one edit. */
    internal fun moveAlertChoices(
        account: String,
        previousId: String,
        currentId: String,
    ) {
        synchronized(mutationLock) {
            val updated = _state.value.toMutableMap()
            val editor = preferences.edit()
            supportedChannels.forEach { channel ->
                val from = key(account, previousId, channel) ?: return@forEach
                val to = key(account, currentId, channel) ?: return@forEach
                if (from != to) {
                    val choice = updated.remove(from) ?: return@forEach
                    editor.remove(from)
                    if (updated.putIfAbsent(to, choice) == null) editor.putBoolean(to, choice)
                }
            }
            if (updated != _state.value) {
                val index = indexKey(account)
                editor.putStringSet(index, preferences.getStringSet(index, null).orEmpty() - previousId + currentId)
                editor.apply()
                _state.value = updated
            }
        }
    }

    /** Store only ids with explicit choices, under the same hashed account prefix as the choice keys. */
    private fun indexKey(account: String): String = sha256Hex(account) + INDEX_SUFFIX

    /** Recover older hashed choices while their original group ids are still available from MDK. */
    internal fun groupIdsForAccount(
        account: String,
        knownIds: Collection<String> = emptyList(),
    ): Set<String> =
        synchronized(mutationLock) {
            val index = indexKey(account)
            val ids = preferences.getStringSet(index, null).orEmpty()
            if (knownIds.isEmpty()) return@synchronized ids.toSet()
            val prefix = sha256Hex(account) + ":"
            val choices =
                _state.value.keys
                    .filter { it.startsWith(prefix) }
                    .mapTo(hashSetOf()) { it.substringBeforeLast(':') }
            if (choices.size <= ids.size) return@synchronized ids.toSet()
            val recovered = knownIds.filter { it !in ids && prefix + conversationShortcutId(account, it) in choices }
            if (recovered.isEmpty()) return@synchronized ids.toSet()
            val updated = ids + recovered
            preferences.edit().putStringSet(index, updated).apply()
            updated
        }

    fun retainAccounts(accountRefs: Collection<String>): Boolean {
        val retained = accountRefs.map(::sha256Hex).toSet()
        return removeChoices(durable = false) { key -> key.substringBefore(':') !in retained }
    }

    fun clearAccount(accountRef: String): Boolean {
        val prefix = sha256Hex(accountRef)
        return removeChoices { key -> key.substringBefore(':') == prefix }
    }

    private fun removeChoices(
        durable: Boolean = true,
        remove: (String) -> Boolean,
    ): Boolean =
        synchronized(mutationLock) {
            val updated = _state.value.filterKeys { !remove(it) }
            val indexes =
                preferences.all.keys
                    .filter { it.endsWith(INDEX_SUFFIX) && remove(it) }
                    .associateWith { preferences.getStringSet(it, null) }
            val editor = preferences.edit()
            indexes.keys.forEach { editor.remove(it) }
            (_state.value.keys - updated.keys).forEach { editor.remove(it) }
            if (!durable) {
                editor.apply()
                _state.value = updated
                return@synchronized true
            }
            val committed = editor.commit()
            if (committed) {
                _state.value = updated
            } else {
                val rollback = preferences.edit()
                _state.value.forEach { (key, value) -> rollback.putBoolean(key, value) }
                indexes.forEach { (key, ids) -> rollback.putStringSet(key, ids) }
                rollback.apply()
            }
            committed
        }

    private fun key(
        accountRef: String,
        groupIdHex: String,
        channel: NotificationChannelSpec,
    ): String? =
        if (channel in supportedChannels) {
            conversationShortcutId(accountRef, groupIdHex)?.let { "${sha256Hex(accountRef)}:$it:${channel.id}" }
        } else {
            null
        }

    companion object {
        private const val INDEX_SUFFIX = ":alert_groups"
        val supportedChannels =
            setOf(
                NotificationChannelSpec.DIRECT_MESSAGES,
                NotificationChannelSpec.GROUP_MESSAGES,
                NotificationChannelSpec.MENTIONS,
                NotificationChannelSpec.REACTIONS,
            )
    }
}
