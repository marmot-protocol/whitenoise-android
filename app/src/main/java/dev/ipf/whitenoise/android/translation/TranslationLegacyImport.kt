package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.BooleanSettingCodec
import dev.ipf.whitenoise.android.state.LegacyImport
import dev.ipf.whitenoise.android.state.ScopedPreferenceKey
import dev.ipf.whitenoise.android.state.ScopedSettingsEdit
import dev.ipf.whitenoise.android.state.ScopedSettingsMigration
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.legacyPreferences
import dev.ipf.whitenoise.android.state.lengthPrefixedAccount
import dev.ipf.whitenoise.android.state.removeCommitted
import java.util.Locale

/** Retires an account's old translation choices and outgoing language under the same lock as scoped imports. */
internal suspend fun WhiteNoiseAppState.removeLegacyTranslationChoices(
    match: AccountResidueMatch,
    current: () -> Boolean,
): Result<Unit> {
    val legacy = TranslationLegacyImport.migration.legacyPreferences(appContext) ?: return Result.success(Unit)
    return scopedSettings.edit { _, _ ->
        val keys =
            legacy.all.keys.filter { key ->
                lengthPrefixedAccount(key, TRANSLATION_CHAT_KEY_PREFIX)?.let(match::label) == true
            }
        if (keys.isEmpty() || !current()) return@edit null
        legacy.removeCommitted(keys)
        ScopedSettingsEdit()
    }
}

/**
 * The incoming translation choices of [TRANSLATION_PREFERENCES_NAME], read only to import them into
 * [TRANSLATION_ENABLED_SETTING] and [TRANSLATION_TARGET_SETTING]. The device switch was the `global` boolean and its
 * language the `target` string; a chat's mode was `chat:<label length>:<label>:<group>` holding `ON` or `OFF`, with
 * its language under the same key plus `:target`. A missing mode inherited. The composer's `:outgoing` language stays
 * in that file as chat history.
 */
internal object TranslationLegacyImport {
    /**
     * Imports the switch and language independently. Choices saved before the provider notice existed import as Off.
     * A language of the wrong type imports as an unusable code, so translation stays paused as before. Malformed
     * records remain for diagnosis.
     */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.translation",
            device = { raw -> importDevice(raw) },
            owner = { raw, owner, owners -> importChats(raw, owner, owners) },
            chatKeys = { label, groupIdHex -> legacyChatKeys(label, groupIdHex) },
            legacyFile = TRANSLATION_PREFERENCES_NAME,
        )

    /** Imports the device's toggle and target, applying the privacy reset to the old toggle. */
    private fun importDevice(raw: Map<String, *>): LegacyImport {
        val values = mutableMapOf<String, String>()
        val retire = mutableSetOf<String>()
        (raw[KEY_GLOBAL] as? Boolean)?.let { enabled ->
            putValue(values, SettingScope.Device, TRANSLATION_ENABLED_SETTING.id, enabled && !resetPending(raw))
            retire += KEY_GLOBAL
        }
        raw[KEY_TARGET]?.let { target ->
            putValue(values, SettingScope.Device, TRANSLATION_TARGET_SETTING.id, target as? String ?: "")
            if (target is String) retire += KEY_TARGET
        }
        return LegacyImport(values, retire)
    }

    /**
     * Imports every chat stored under [owner]'s exact label for each loaded account with that label. Group IDs that
     * differ only by case become one chat: Off wins over On, and the already lowercase record's language wins.
     */
    private fun importChats(
        raw: Map<String, *>,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport {
        val chats = LegacyChats(resetPending(raw))
        // Sorted, so which of two case variants wins never depends on the map's order.
        raw.keys.sorted().forEach { key -> parseChatKey(key, owner.label)?.let { chats.add(it, key, raw[key]) } }
        val claimants = (owners + owner).filter { it.label == owner.label }.distinct()
        val values = mutableMapOf<String, String>()
        claimants.forEach { claimant ->
            chats.enabled.forEach { (group, on) ->
                putValue(values, SettingScope.Chat(claimant, group), TRANSLATION_ENABLED_SETTING.id, on)
            }
            chats.targets.forEach { (group, target) ->
                putValue(values, SettingScope.Chat(claimant, group), TRANSLATION_TARGET_SETTING.id, target.value)
            }
        }
        return LegacyImport(values, chats.retire)
    }

    /** Stores [value] under the canonical key when [scope] has a valid identity. */
    private fun putValue(
        values: MutableMap<String, String>,
        scope: SettingScope,
        settingId: String,
        value: Any,
    ) {
        val stored = if (value is Boolean) BooleanSettingCodec.encode(value) else value.toString()
        ScopedPreferenceKey.encode(scope, settingId)?.let { values[it] = stored }
    }

    /** Earlier previews enabled automatic translation before the provider notice; their opt-ins import as Off. */
    private fun resetPending(raw: Map<String, *>): Boolean = (raw[KEY_PRIVACY_NOTICE_VERSION] as? Int ?: 0) < 1

    /** Every key chat [groupIdHex] of account [label] may have used, including the composer's outgoing language. */
    private fun legacyChatKeys(
        label: String,
        groupIdHex: String,
    ): Set<String> {
        if (label.isBlank() || groupIdHex.isBlank()) return emptySet()
        val groups = setOf(groupIdHex, groupIdHex.lowercase(Locale.ROOT))
        return groups.flatMapTo(mutableSetOf()) { group ->
            val base = "$TRANSLATION_CHAT_KEY_PREFIX${label.length}:$label:$group"
            listOf(base, base + SUFFIX_TARGET, base + SUFFIX_OUTGOING)
        }
    }

    /** The group and suffix of a legacy chat key written for exactly [label], or null for any other key. */
    private fun parseChatKey(
        key: String,
        label: String,
    ): LegacyChatKey? {
        val expected = "$TRANSLATION_CHAT_KEY_PREFIX${label.length}:$label:"
        val rest = key.takeIf { label.isNotBlank() && it.startsWith(expected) }?.removePrefix(expected)
        val group = rest?.substringBefore(':')
        val suffix = rest?.substring(group.orEmpty().length)
        return group?.takeIf { suffix == "" || suffix == SUFFIX_TARGET }?.let { LegacyChatKey(it, suffix.orEmpty()) }
    }

    private data class LegacyChatKey(
        val group: String,
        val suffix: String,
    )

    /** A chat language and whether it came from a record whose group was already lowercase. */
    private data class LegacyTarget(
        val value: String,
        val canonical: Boolean,
    )

    /** The chat choices decoded so far, keyed by normalized group. */
    private class LegacyChats(
        private val reset: Boolean,
    ) {
        val enabled = sortedMapOf<String, Boolean>()
        val targets = sortedMapOf<String, LegacyTarget>()
        val retire = mutableSetOf<String>()

        /** Normalizes the chat ID before collecting its mode or target. */
        fun add(
            chat: LegacyChatKey,
            key: String,
            value: Any?,
        ) {
            val group = ScopedPreferenceKey.normalizedId(chat.group) ?: return
            when (chat.suffix) {
                SUFFIX_TARGET -> addTarget(group, canonical = chat.group == group, key, value)
                else -> addMode(group, key, value)
            }
        }

        /** Keeps Off if any case variant has it or the privacy reset is pending. */
        private fun addMode(
            group: String,
            key: String,
            value: Any?,
        ) {
            val on =
                when (value) {
                    MODE_ON -> !reset
                    MODE_OFF -> false
                    else -> return
                }
            enabled[group] = enabled[group] != false && on
            retire += key
        }

        /** Prefers the lowercase record if multiple legacy keys name the same chat. */
        private fun addTarget(
            group: String,
            canonical: Boolean,
            key: String,
            value: Any?,
        ) {
            val current = targets[group]
            if (current == null || (canonical && !current.canonical)) {
                targets[group] = LegacyTarget(value as? String ?: "", canonical)
            }
            if (value is String) retire += key
        }
    }

    private const val KEY_GLOBAL = "global"
    private const val KEY_TARGET = "target"
    private const val KEY_PRIVACY_NOTICE_VERSION = "privacy_notice_version"
    private const val SUFFIX_TARGET = ":target"
    private const val SUFFIX_OUTGOING = ":outgoing"
    private const val MODE_ON = "ON"
    private const val MODE_OFF = "OFF"
}
