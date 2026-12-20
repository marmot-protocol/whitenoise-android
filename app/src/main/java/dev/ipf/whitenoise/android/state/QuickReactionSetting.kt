package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import dev.ipf.whitenoise.android.ui.settings.QuickReactionLevelEditor

/** Stores the complete ordered reaction list at one scope. */
private val quickReactionCodec =
    object : SettingCodec<List<String>> {
        /** Encodes the normalized slots in the same format as the legacy preference. */
        override fun encode(value: List<String>): String {
            val normalized = RecentEmojiList.normalizeQuickChoices(value)
            return normalized.joinToString("\n")
        }

        /** Decodes saved slots using the same bounds and defaults as the editor. */
        override fun decode(stored: String): List<String> = RecentEmojiList.normalizeQuickChoices(stored.split('\n'))
    }

/** The six to eight emoji shortcuts for a device, account or chat. */
internal val QUICK_REACTION_SETTING =
    SettingKey(
        id = "reaction.shortcuts",
        codec = quickReactionCodec,
        default = { RecentEmojiList.DefaultQuickChoices },
        allowedScopes = SettingLevel.entries.toSet(),
    )

/** Imports the old installation-wide list as the device default and leaves Recents alone. */
internal val quickReactionMigration =
    ScopedSettingsMigration(
        markerId = "migration.quick_reactions",
        device = ::importLegacyQuickReactions,
        owner = { _, _, _ -> LegacyImport() },
        legacyLevels = setOf(SettingLevel.Device),
        legacyFile = RecentEmojiPreferences.PreferencesName,
    )

/** Reads only the legacy shortcut list and normalizes it before moving it to the device scope. */
private fun importLegacyQuickReactions(raw: Map<String, *>): LegacyImport {
    val legacy = RecentEmojiPreferences.QuickReactionEmojiKey
    val stored = raw[legacy] as? String ?: return LegacyImport()
    val key = checkNotNull(ScopedPreferenceKey.encode(SettingScope.Device, QUICK_REACTION_SETTING.id))
    val normalized = quickReactionCodec.encode(quickReactionCodec.decode(stored))
    return LegacyImport(values = mapOf(key to normalized), retire = setOf(legacy))
}

/** Registers quick reactions with the shared account, chat and Settings search controls. */
internal val QUICK_REACTIONS =
    ScopedSettingSpec(
        key = QUICK_REACTION_SETTING,
        title = R.string.quick_reactions,
        icon = R.drawable.ic_add_reaction,
        editor = QuickReactionLevelEditor,
        migration = quickReactionMigration,
    )
