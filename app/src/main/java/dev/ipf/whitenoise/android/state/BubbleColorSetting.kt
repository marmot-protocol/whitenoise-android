package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.BubbleColorsEditor
import java.util.Locale

/** One colour per bubble side; null keeps the theme's own fill for that side. */
internal data class BubbleColorPair(
    val mine: Long?,
    val other: Long?,
) {
    fun side(side: BubbleSide): Long? = if (side == BubbleSide.Mine) mine else other
}

/**
 * Bubble colours for each theme. A theme without a pair, or a side without a colour, keeps that theme's own fill, so
 * [THEME] is the theme defaults everywhere.
 */
internal data class BubbleColors(
    val themes: Map<BubbleTheme, BubbleColorPair>,
) {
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

    override fun encode(value: BubbleColors): String =
        BubbleTheme.entries
            .mapNotNull { theme -> value.themes[theme]?.let { "${theme.id}:${hex(it.mine)}:${hex(it.other)}" } }
            .joinToString(";")

    override fun decode(stored: String): BubbleColors? {
        val themes = mutableMapOf<BubbleTheme, BubbleColorPair>()
        stored.split(';').filter(String::isNotEmpty).forEach { entry ->
            val parts = entry.split(':')
            val theme = BubbleTheme.entries.firstOrNull { it.id == parts.first() }
            if (parts.size != PARTS || theme == null || theme in themes) return null
            val mine = color(parts[1]) ?: return null
            val other = color(parts[2]) ?: return null
            themes[theme] = BubbleColorPair(mine.getOrNull(), other.getOrNull())
        }
        return BubbleColors(themes.filterValues { it != BubbleColors.NO_COLORS })
    }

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
