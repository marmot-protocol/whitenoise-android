package dev.ipf.whitenoise.android.state

import java.util.Locale

/**
 * Bubble colours older versions stored in the main SharedPreferences file as one opaque ARGB Long per key, read only
 * to import them into [BUBBLE_COLORS_SETTING]: `bubble_color_global:<theme>:<side>` for the device,
 * `bubble_color_global:<trimmedAccount>:<theme>:<side>` for an account and
 * `bubble_color_chat:<trimmedAccount>:<lowercaseGroupId>:<side>` for a chat. Every account whose label trims to a
 * key's label read that key, so each of them keeps its colours. A chat's colours applied in every theme, and a side
 * it left unset followed the account, so the import copies the chat's pair into each theme over the account's colours.
 */
internal object LegacyBubbleColors {
    const val GLOBAL_PREFIX = "bubble_color_global:"
    const val CHAT_PREFIX = "bubble_color_chat:"

    val migration =
        ScopedSettingsMigration(
            markerId = "migration.bubble_colors",
            device = ::importDevice,
            owner = ::importOwner,
            chatKeys = ::chatKeys,
            legacyAccountLabel = ::legacyAccountLabel,
        )

    /** The historical account bucket in a chat or account colour key, excluding device keys. */
    private fun legacyAccountLabel(key: String): String? {
        if (!key.startsWith(GLOBAL_PREFIX) && !key.startsWith(CHAT_PREFIX)) return null
        return key
            .substringAfter(':')
            .substringBeforeLast(':', "")
            .substringBeforeLast(':', "")
            .takeIf(String::isNotEmpty)
    }

    /** Imports the unqualified global values as the device pair for each theme. */
    private fun importDevice(raw: Map<String, *>): LegacyImport {
        val entries = globalEntries(raw, account = "")
        val values = colors(entries)?.let { value(SettingScope.Device, it) }.orEmpty()
        return LegacyImport(values, entries.mapTo(mutableSetOf()) { it.key })
    }

    /** Retains the old account and chat colours for every loaded claimant of the trimmed label. */
    private fun importOwner(
        raw: Map<String, *>,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport {
        val account = owner.label.trim()
        if (account.isEmpty()) return LegacyImport()
        val claimants = (owners + owner).filter { it.label.trim() == account }.distinct()
        val global = globalEntries(raw, account)
        val device = stored(raw, SettingScope.Device) ?: colors(globalEntries(raw, ""))
        // Older versions copied the device's colours into each slot an account left unset, so the account keeps them.
        val accountColors = colors(global)?.let { own -> device?.let(own::over) ?: own }
        val parent = accountColors ?: device ?: BubbleColors.THEME
        val values = mutableMapOf<String, String>()
        val retire = global.mapTo(mutableSetOf()) { it.key }
        claimants.forEach { claimant ->
            accountColors?.let { values += value(SettingScope.Account(claimant), it) }
        }
        chatEntries(raw, account).groupBy { it.group }.forEach { (group, entries) ->
            retire += entries.map { it.key }
            val colors = chatColors(entries, parent) ?: return@forEach
            claimants.forEach { values += value(SettingScope.Chat(it, group), colors) }
        }
        return LegacyImport(values, retire)
    }

    /** Chats that still hold legacy colours under [owner]'s trimmed label, for the chat-upgrade inventory. */
    fun chatGroupIds(
        raw: Map<String, *>,
        owner: String,
    ): Set<String> {
        val account = owner.trim()
        if (account.isEmpty()) return emptySet()
        return entries(raw, CHAT_PREFIX, account).mapTo(mutableSetOf()) { it.second }
    }

    /** The legacy keys that held chat [groupIdHex]'s colours under account [label]. */
    private fun chatKeys(
        label: String,
        groupIdHex: String,
    ): Set<String> {
        val group = normalizedLowerHex(groupIdHex) ?: return emptySet()
        return BubbleSide.entries.mapTo(mutableSetOf()) { "$CHAT_PREFIX${label.trim()}:$group:${it.id}" }
    }

    private class Entry(
        val key: String,
        val group: String,
        val theme: BubbleTheme?,
        val side: BubbleSide,
        val argb: Long?,
    )

    /** The `bubble_color_global` entries of trimmed label [account], where an empty label is the device's. */
    private fun globalEntries(
        raw: Map<String, *>,
        account: String,
    ): List<Entry> =
        entries(raw, GLOBAL_PREFIX, account).mapNotNull { (key, theme, side) ->
            val parsed = BubbleTheme.entries.firstOrNull { it.id == theme } ?: return@mapNotNull null
            Entry(key, "", parsed, side, raw[key].opaque())
        }

    /** Matches [account]'s legacy chat sides, which applied the same colour in every theme. */
    private fun chatEntries(
        raw: Map<String, *>,
        account: String,
    ): List<Entry> {
        val found = entries(raw, CHAT_PREFIX, account)
        return found.map { (key, group, side) -> Entry(key, group, null, side, raw[key].opaque()) }
    }

    /** `(key, middle segment, side)` of each [prefix] key whose account part is exactly [account]. */
    private fun entries(
        raw: Map<String, *>,
        prefix: String,
        account: String,
    ): List<Triple<String, String, BubbleSide>> =
        raw.keys.mapNotNull { key ->
            val parts =
                key
                    .takeIf { it.startsWith(prefix) }
                    ?.removePrefix(prefix)
                    ?.split(':')
                    .orEmpty()
            val side = BubbleSide.entries.firstOrNull { it.id == parts.lastOrNull() }
            val owner = parts.dropLast(2).joinToString(":")
            if (side == null || owner != account || parts.size < 2) return@mapNotNull null
            Triple(key, parts[parts.size - 2], side)
        }

    /** The colours of global [entries], or null when none of them holds a colour. */
    private fun colors(entries: List<Entry>): BubbleColors? {
        var colors = BubbleColors.THEME
        entries.filter { it.argb != null }.forEach { entry ->
            val theme = entry.theme ?: return@forEach
            colors = colors.with(theme, colors.pair(theme).withSide(entry.side, entry.argb))
        }
        return colors.takeUnless { it == BubbleColors.THEME }
    }

    /** A chat's pair in every theme, each side it left unset taken from [parent], or null when it held no colour. */
    private fun chatColors(
        entries: List<Entry>,
        parent: BubbleColors,
    ): BubbleColors? {
        val chat = entries.mapNotNull { entry -> entry.argb?.let { entry.side to it } }.toMap()
        if (chat.isEmpty()) return null
        return BubbleTheme.entries.fold(BubbleColors.THEME) { colors, theme ->
            val inherited = parent.pair(theme)
            val pair =
                BubbleColorPair(
                    mine = chat[BubbleSide.Mine] ?: inherited.mine,
                    other = chat[BubbleSide.Other] ?: inherited.other,
                )
            colors.with(theme, pair)
        }
    }

    /** Reads colours already imported or set at [scope], for inheriting an unset legacy side. */
    private fun stored(
        raw: Map<String, *>,
        scope: SettingScope,
    ): BubbleColors? {
        val key = ScopedPreferenceKey.encode(scope, BUBBLE_COLORS_SETTING.id)
        return (raw[key] as? String)?.let(BubbleColorsCodec::decode)
    }

    /** Encodes [colors] under the scoped store's key when [scope] is valid. */
    private fun value(
        scope: SettingScope,
        colors: BubbleColors,
    ): Map<String, String> {
        val key = ScopedPreferenceKey.encode(scope, BUBBLE_COLORS_SETTING.id) ?: return emptyMap()
        return mapOf(key to BubbleColorsCodec.encode(colors))
    }

    /** These colours with each side they leave unset in a theme taken from [parent]. */
    private fun BubbleColors.over(parent: BubbleColors): BubbleColors =
        BubbleTheme.entries.fold(this) { colors, theme ->
            val own = pair(theme)
            val inherited = parent.pair(theme)
            colors.with(theme, BubbleColorPair(own.mine ?: inherited.mine, own.other ?: inherited.other))
        }

    /** Legacy SharedPreferences used opaque ARGB `Long` values for bubble colours. */
    private fun Any?.opaque(): Long? = (this as? Long)?.takeIf(::isOpaqueArgb)

    private val BubbleTheme.id: String get() = name.lowercase(Locale.ROOT)

    private val BubbleSide.id: String get() = name.lowercase(Locale.ROOT)
}
