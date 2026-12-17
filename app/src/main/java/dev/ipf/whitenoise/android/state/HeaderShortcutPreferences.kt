package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.HeaderShortcutsEditor

/** Optional conversation header shortcuts; each one reuses the chat details action of the same name. */
internal enum class HeaderShortcut { Search, MuteUnmute, ReadAloud, Members, AddMembers, Agent }

/**
 * Stores an ordered shortcut list as comma-separated names. Unknown or repeated names are dropped, so a corrupt or
 * newer value can neither repeat nor invent a button; an empty string is an explicit choice of no shortcuts.
 */
internal object HeaderShortcutListCodec : SettingCodec<List<HeaderShortcut>> {
    /** Joins the shortcut names in their order. */
    override fun encode(value: List<HeaderShortcut>): String = value.joinToString(",") { it.name }

    /** Reads the names in order and drops unknown or repeated ones. */
    override fun decode(stored: String): List<HeaderShortcut> =
        stored
            .split(',')
            .mapNotNull { name -> HeaderShortcut.entries.firstOrNull { it.name == name } }
            .distinct()
}

/**
 * Which optional buttons a chat header shows, in the order they were checked. Each level stores the whole list, so
 * an explicit empty list hides every shortcut even when the parent level has some. The factory default is none.
 */
internal val HEADER_SHORTCUTS_SETTING =
    SettingKey(
        id = "header.shortcuts",
        codec = HeaderShortcutListCodec,
        default = { emptyList() },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/**
 * The legacy device-wide `conversation_header_shortcuts` list, read only to import it into
 * [HEADER_SHORTCUTS_SETTING]. There were never account or chat choices to import.
 */
internal object HeaderShortcutPreferences {
    internal const val LEGACY_KEY = "conversation_header_shortcuts"

    /** Imports the device list with the old reader's normalization, keeping an explicitly empty list. */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.header_shortcuts",
            device = { raw -> importDevice(raw) },
            owner = { _, _, _ -> LegacyImport() },
        )

    /** A non-string legacy value read as no shortcuts before; it stays for recovery rather than being guessed at. */
    private fun importDevice(raw: Map<String, *>): LegacyImport {
        val stored = raw[LEGACY_KEY] as? String ?: return LegacyImport()
        val key = ScopedPreferenceKey.encode(SettingScope.Device, HEADER_SHORTCUTS_SETTING.id)
        val value = HeaderShortcutListCodec.encode(HeaderShortcutListCodec.decode(stored))
        return LegacyImport(
            values = key?.let { mapOf(it to value) }.orEmpty(),
            retire = setOf(LEGACY_KEY),
        )
    }
}

/** Chat header shortcuts in the shared scoped-settings UI: one ordered list per device, account or chat. */
internal val HEADER_SHORTCUTS =
    ScopedSettingSpec(
        key = HEADER_SHORTCUTS_SETTING,
        title = R.string.header_shortcuts_title,
        icon = R.drawable.ic_tune,
        editor = HeaderShortcutsEditor,
        description = R.string.header_shortcuts_hint,
        migration = HeaderShortcutPreferences.migration,
    )

/** The shortcut list with [shortcut] appended at the end, or removed when it is already there. */
internal fun List<HeaderShortcut>.toggled(shortcut: HeaderShortcut): List<HeaderShortcut> {
    val checked = shortcut in this
    return if (checked) this - shortcut else this + shortcut
}

/** The device list, which accounts and chats without their own list follow. */
internal fun WhiteNoiseAppState.headerShortcutsForDevice() = settingForDevice(HEADER_SHORTCUTS_SETTING)

/** Saves the device list. */
internal fun WhiteNoiseAppState.updateHeaderShortcutsForDevice(shortcuts: List<HeaderShortcut>) {
    updateSetting(HEADER_SHORTCUTS_SETTING, SettingScope.Device, shortcuts)
}

/** The header shortcuts of chat [groupIdHex] of [accountRef]; before that account loads, the device list applies. */
internal fun WhiteNoiseAppState.headerShortcutsForChat(
    groupIdHex: String,
    accountRef: String?,
): ResolvedSetting<List<HeaderShortcut>> = settingForChat(HEADER_SHORTCUTS_SETTING, groupIdHex, accountRef)
