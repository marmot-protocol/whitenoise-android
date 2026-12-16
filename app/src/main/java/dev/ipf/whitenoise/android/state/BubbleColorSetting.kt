package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.BubbleColorsEditor
import java.util.Locale

/** One colour per bubble side; null keeps the theme's own fill for that side. */
internal data class BubbleColorPair(
    val mine: Long?,
    val other: Long?,
) {
    /** The chosen colour for [side], or null when it uses its theme's fill. */
    fun side(side: BubbleSide): Long? = if (side == BubbleSide.Mine) mine else other

    /** This pair with [side] set to [argb]. */
    fun withSide(
        side: BubbleSide,
        argb: Long?,
    ): BubbleColorPair = if (side == BubbleSide.Mine) copy(mine = argb) else copy(other = argb)
}

/**
 * Bubble colours for each theme. A theme without a pair, or a side without a colour, keeps that theme's own fill, so
 * [THEME] is the theme defaults everywhere.
 */
internal data class BubbleColors(
    val themes: Map<BubbleTheme, BubbleColorPair>,
) {
    /** The pair for [theme], using both default fills when the theme has no entry. */
    fun pair(theme: BubbleTheme): BubbleColorPair = themes[theme] ?: NO_COLORS

    /** These colours with [pair] for [theme]; every other theme keeps its colours. */
    fun with(
        theme: BubbleTheme,
        pair: BubbleColorPair,
    ): BubbleColors = BubbleColors((themes + (theme to pair)).filterValues { it != NO_COLORS })

    companion object {
        val NO_COLORS = BubbleColorPair(null, null)
        val THEME = BubbleColors(emptyMap())
    }
}

/** Stores each theme as `<theme>:<mine>:<other>`, a colour as eight hex digits or `-`, themes joined by `;`. */
internal object BubbleColorsCodec : SettingCodec<BubbleColors> {
    private const val NONE = "-"
    private const val PARTS = 3

    /** Serializes only stored pairs, in the order of the app's themes. */
    override fun encode(value: BubbleColors): String =
        BubbleTheme.entries
            .mapNotNull { theme -> value.themes[theme]?.let { "${theme.id}:${hex(it.mine)}:${hex(it.other)}" } }
            .joinToString(";")

    /** Rejects bad entries or duplicate themes and drops pairs that only restate the default fills. */
    override fun decode(stored: String): BubbleColors? {
        val entries = stored.split(';').filter(String::isNotEmpty).map(::entry)
        val themes = entries.mapNotNull { it?.first }
        if (null in entries || themes.size != themes.toSet().size) return null
        return BubbleColors(entries.filterNotNull().toMap().filterValues { it != BubbleColors.NO_COLORS })
    }

    /** One `<theme>:<mine>:<other>` entry, or null when it is malformed. */
    private fun entry(text: String): Pair<BubbleTheme, BubbleColorPair>? {
        val parts = text.split(':')
        val theme = BubbleTheme.entries.firstOrNull { it.id == parts.first() }?.takeIf { parts.size == PARTS }
        val mine = parts.getOrNull(1)?.let(::color)
        val other = parts.getOrNull(2)?.let(::color)
        if (theme == null || mine == null || other == null) return null
        return theme to BubbleColorPair(mine.getOrNull(), other.getOrNull())
    }

    /** Encodes an opaque colour in lowercase hexadecimal, or `-` for a default fill. */
    private fun hex(argb: Long?): String = argb?.let { "%08x".format(Locale.ROOT, it) } ?: NONE

    /** A decoded side: success with null for `-`, or null when [text] is not an opaque colour. */
    private fun color(text: String): Result<Long?>? {
        if (text == NONE) return Result.success(null)
        val argb = text.takeIf { it.length == ARGB_HEX_DIGITS }?.toLongOrNull(HEX_RADIX)
        return argb?.takeIf(::isOpaqueArgb)?.let { Result.success(it) }
    }
}

private const val ARGB_HEX_DIGITS = 8
private const val HEX_RADIX = 16

private val BubbleTheme.id: String get() = name.lowercase(Locale.ROOT)

/** Your and other people's bubble colours for each theme: the device's, an account's and a chat's own. */
internal val BUBBLE_COLORS_SETTING =
    SettingKey(
        id = "bubble_colors",
        codec = BubbleColorsCodec,
        default = { BubbleColors.THEME },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/** Chat bubble colours in the shared scoped-settings UI, edited one theme at a time by [BubbleColorsEditor]. */
internal val BUBBLE_COLORS =
    ScopedSettingSpec(
        key = BUBBLE_COLORS_SETTING,
        title = R.string.chat_bubble_colors,
        icon = R.drawable.ic_palette,
        editor = BubbleColorsEditor,
        explanation = R.string.explanation_appearance_chat_bubble_colors,
        migration = LegacyBubbleColors.migration,
    )

/** The colour of [side] bubbles in chat [groupIdHex] of [accountRef] under [theme], or null for the theme's fill. */
internal fun WhiteNoiseAppState.bubbleColorArgb(
    theme: BubbleTheme,
    side: BubbleSide,
    groupIdHex: String,
    accountRef: String?,
): Long? = settingForChat(BUBBLE_COLORS_SETTING, groupIdHex, accountRef).value.pair(theme).side(side)

/** The colours the active account's chats follow under [theme]: the account's own, else the device's. */
internal fun WhiteNoiseAppState.defaultBubbleColors(theme: BubbleTheme): BubbleColorPair =
    settingChatParent(BUBBLE_COLORS_SETTING, activeAccountRef).value.pair(theme)

/** The device's bubble colours, which accounts and chats without their own follow. */
internal fun WhiteNoiseAppState.bubbleColorsForDevice() = settingForDevice(BUBBLE_COLORS_SETTING)

/** Saves the device's bubble colours; null goes back to the theme colours. */
internal fun WhiteNoiseAppState.updateDeviceBubbleColors(colors: BubbleColors?) {
    updateSetting(BUBBLE_COLORS_SETTING, SettingScope.Device, colors)
}
