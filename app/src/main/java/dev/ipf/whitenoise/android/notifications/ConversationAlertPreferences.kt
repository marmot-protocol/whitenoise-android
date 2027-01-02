package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.ChatUpgradeResources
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
    internal val resources by lazy { ChatUpgradeResources(context) }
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
            val canonicalId = groupIdHex.lowercase()
            val key = key(accountRef, canonicalId, channel) ?: return@synchronized false
            val index = indexKey(accountRef)
            val ids = preferences.getStringSet(index, null)
            val editor = preferences.edit()
            editor.putBoolean(key, enabled)
            editor.putStringSet(index, ids.orEmpty() + canonicalId)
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
        stillCurrent: () -> Boolean = { true },
    ) {
        synchronized(mutationLock) {
            val updated = _state.value.toMutableMap()
            val editor = preferences.edit()
            val rollback = preferences.edit()
            supportedChannels.forEach { channel ->
                val from = key(account, previousId, channel) ?: return@forEach
                val to = key(account, currentId, channel) ?: return@forEach
                if (from != to) {
                    val choice = updated.remove(from) ?: return@forEach
                    editor.remove(from)
                    rollback.putBoolean(from, choice)
                    if (updated.putIfAbsent(to, choice) == null) {
                        editor.putBoolean(to, choice)
                        rollback.remove(to)
                    }
                }
            }
            if (updated != _state.value) {
                val index = indexKey(account)
                val ids = preferences.getStringSet(index, null)
                val retained = ids.orEmpty().filterNotTo(mutableSetOf()) { it.equals(previousId, ignoreCase = true) }
                editor.putStringSet(index, retained + currentId.lowercase())
                if (!stillCurrent()) return
                val saved = editor.commit()
                if (!saved) rollback.putStringSet(index, ids).apply()
                check(saved) { "chat alert choices not saved" }
                _state.value = updated
            }
        }
    }

    /** Store only ids with explicit choices, under the same hashed account prefix as the choice keys. */
    private fun indexKey(account: String): String = sha256Hex(account) + INDEX_SUFFIX

    /** Only a pre-index choice justifies reading the account's local chat inventory at startup. */
    internal fun needsLegacyIndex(account: String): Boolean =
        synchronized(mutationLock) {
            val prefix = sha256Hex(account) + ":"
            val indexed = preferences.getStringSet(indexKey(account), null).orEmpty()
            val hashes = indexed.mapNotNullTo(hashSetOf()) { conversationShortcutId(account, it) }
            _state.value.keys.any {
                it.startsWith(prefix) && it.removePrefix(prefix).substringBeforeLast(':') !in hashes
            }
        }

    /** Recover older hashed choices while their original group ids are still available from MDK. */
    internal fun groupIdsForAccount(
        account: String,
        knownIds: Collection<String> = emptyList(),
    ): Set<String> =
        synchronized(mutationLock) {
            val index = indexKey(account)
            val ids = preferences.getStringSet(index, null).orEmpty()
            val prefix = sha256Hex(account) + ":"
            val choices =
                _state.value.keys
                    .filter { it.startsWith(prefix) }
                    .mapTo(hashSetOf()) { it.substringBeforeLast(':') }

            // A stale index entry must not count as coverage for an unrelated pre-index choice.
            fun selected(id: String): Boolean = prefix + conversationShortcutId(account, id) in choices

            val updated = ids.filterTo(mutableSetOf(), ::selected)
            if (updated.size < choices.size) {
                for (id in knownIds) {
                    val canonical = id.lowercase()
                    if (selected(canonical)) updated += canonical
                    if (canonical != id && selected(id)) updated += id
                }
            }
            // Persist before startup can replace the only inventory containing the former id.
            if (updated != ids && !saveIndex(index, updated)) {
                // A failed commit also mutates SharedPreferences in memory. Restore before the retry.
                preferences.edit().putStringSet(index, ids).apply()
                if (!saveIndex(index, updated)) preferences.edit().putStringSet(index, ids).apply()
            }
            updated
        }

    /** Commit separately from the editor call so a failed disk write can be retried. */
    private fun saveIndex(
        index: String,
        ids: Set<String>,
    ): Boolean {
        val editor = preferences.edit()
        editor.putStringSet(index, ids)
        return editor.commit()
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
            val inventoryRemoved = runCatching { resources.remove(remove) }.getOrDefault(false)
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
                return@synchronized inventoryRemoved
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
            committed && inventoryRemoved
        }

    /** New choices use canonical hex, but pre-index hashes used the exact spelling of the group id. */
    private fun key(
        accountRef: String,
        groupIdHex: String,
        channel: NotificationChannelSpec,
    ): String? {
        if (channel !in supportedChannels) return null
        val prefix = sha256Hex(accountRef)
        val canonicalId = groupIdHex.lowercase()

        fun candidate(id: String): String? = conversationShortcutId(accountRef, id)?.let { "$prefix:$it:${channel.id}" }

        val canonical = candidate(canonicalId)
        val legacy = if (canonicalId != groupIdHex) candidate(groupIdHex) else null
        val choices = _state.value
        return canonical?.takeIf { it in choices } ?: legacy?.takeIf { it in choices } ?: canonical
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
