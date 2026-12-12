package dev.ipf.whitenoise.android.state

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BubbleColorPreferencesTest {
    private val preferences
        get() =
            RuntimeEnvironment
                .getApplication()
                .applicationContext
                .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)

    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @Test
    fun themeSlotResolvesSystemAgainstPlatformTheme() {
        assertEquals(BubbleTheme.Light, BubbleTheme.resolve(AppThemeMode.Light, systemDarkTheme = true))
        assertEquals(BubbleTheme.Dark, BubbleTheme.resolve(AppThemeMode.Dark, systemDarkTheme = false))
        assertEquals(BubbleTheme.Amoled, BubbleTheme.resolve(AppThemeMode.Amoled, systemDarkTheme = false))
        assertEquals(BubbleTheme.Light, BubbleTheme.resolve(AppThemeMode.System, systemDarkTheme = false))
        assertEquals(BubbleTheme.Dark, BubbleTheme.resolve(AppThemeMode.System, systemDarkTheme = true))
    }

    @Test
    fun legacyGlobalColorsPersistIndependentlyPerThemeAndSide() {
        assertNull(readLegacy(BubbleTheme.Light, BubbleSide.Mine))
        writeLegacy(BubbleTheme.Light, BubbleSide.Mine, 0xFF112233)
        writeLegacy(BubbleTheme.Dark, BubbleSide.Other, 0xFF445566)
        assertEquals(0xFF112233, readLegacy(BubbleTheme.Light, BubbleSide.Mine))
        assertNull(readLegacy(BubbleTheme.Light, BubbleSide.Other))
        assertNull(readLegacy(BubbleTheme.Dark, BubbleSide.Mine))
        assertEquals(0xFF445566, readLegacy(BubbleTheme.Dark, BubbleSide.Other))
    }

    @Test
    fun globalColorsAreLocalToAccountThemeAndSide() {
        writeGlobal("account-a", BubbleTheme.Light, BubbleSide.Mine, 0xFF112233)
        assertEquals(0xFF112233, readGlobal("account-a", BubbleTheme.Light, BubbleSide.Mine))
        assertNull(readGlobal("account-b", BubbleTheme.Light, BubbleSide.Mine))
    }

    @Test
    fun legacyGlobalColorsMigrateToExistingAccountsWithoutOverwritingScopedValues() {
        writeLegacy(BubbleTheme.Light, BubbleSide.Mine, 0xFF112233)
        writeGlobal("account-b", BubbleTheme.Light, BubbleSide.Mine, 0xFF445566)
        assertTrue(LegacyBubbleColorMigration.migrate(preferences, listOf(" account-a ", "account-b", "account-a", "")))
        assertEquals(0xFF112233, readGlobal("account-a", BubbleTheme.Light, BubbleSide.Mine))
        assertEquals(0xFF445566, readGlobal("account-b", BubbleTheme.Light, BubbleSide.Mine))
        assertNull(readLegacy(BubbleTheme.Light, BubbleSide.Mine))
    }

    @Test
    fun legacyGlobalColorsAreConsumedWhenThereAreNoExistingAccounts() {
        writeLegacy(BubbleTheme.Amoled, BubbleSide.Other, 0xFF112233)
        assertTrue(LegacyBubbleColorMigration.migrate(preferences, emptyList()))
        assertNull(readLegacy(BubbleTheme.Amoled, BubbleSide.Other))
        assertFalse(LegacyBubbleColorMigration.migrate(preferences, emptyList()))
        assertNull(readGlobal("created-later", BubbleTheme.Amoled, BubbleSide.Other))
    }

    @Test
    fun clearingGlobalColorRestoresAbsentSentinel() {
        writeGlobal("account-a", BubbleTheme.Amoled, BubbleSide.Mine, 0xFF010203)
        writeGlobal("account-a", BubbleTheme.Amoled, BubbleSide.Mine, null)
        assertNull(readGlobal("account-a", BubbleTheme.Amoled, BubbleSide.Mine))
    }

    @Test
    fun actionColorsPersistAndResetPerAccountAndTheme() {
        ActionColorPreferences.writeColor(preferences, "account-a", BubbleTheme.Light, 0xFF112233)
        ActionColorPreferences.writeColor(preferences, "account-b", BubbleTheme.Light, 0xFF445566)
        ActionColorPreferences.writeColor(preferences, "account-a", BubbleTheme.Dark, 0xFF778899)
        assertEquals(0xFF112233, ActionColorPreferences.readColor(preferences, "account-a", BubbleTheme.Light))
        assertEquals(0xFF445566, ActionColorPreferences.readColor(preferences, "account-b", BubbleTheme.Light))
        assertEquals(0xFF778899, ActionColorPreferences.readColor(preferences, "account-a", BubbleTheme.Dark))
        assertNull(ActionColorPreferences.readColor(preferences, "account-b", BubbleTheme.Dark))
        ActionColorPreferences.writeColor(preferences, "account-a", BubbleTheme.Light, null)
        assertNull(ActionColorPreferences.readColor(preferences, "account-a", BubbleTheme.Light))
        assertEquals(0xFF445566, ActionColorPreferences.readColor(preferences, "account-b", BubbleTheme.Light))
    }

    @Test
    fun actionColorResolverUsesReadableForegroundAndFallsBackAsAPair() {
        assertEquals(
            ActionColorArgb(0xFFFFFFFF, OPAQUE_BLACK_ARGB),
            resolveActionColorArgb(0xFFFFFFFF, 0xFF112233, 0xFF445566),
        )
        assertEquals(
            ActionColorArgb(0xFF000000, OPAQUE_WHITE_ARGB),
            resolveActionColorArgb(0xFF000000, 0xFF112233, 0xFF445566),
        )
        assertEquals(
            ActionColorArgb(0xFF112233, 0xFF445566),
            resolveActionColorArgb(null, 0xFF112233, 0xFF445566),
        )
    }

    @Test
    fun blueFreeActionColorResolverSanitizesBothCustomRoles() {
        val resolved = resolveActionColorArgb(0xFF336699, 0xFFFFC400, OPAQUE_BLACK_ARGB, blueFree = true)
        assertEquals(0xFF336600, resolved.container)
        assertEquals(0, resolved.container and 0xFF)
        assertEquals(0, resolved.content and 0xFF)
        assertTrue(contrastRatio(resolved.content, resolved.container) >= WCAG_AA_NORMAL_TEXT_CONTRAST)
        assertEquals(
            ActionColorArgb(0xFFFFC400, OPAQUE_BLACK_ARGB),
            resolveActionColorArgb(0xFF0000FF, 0xFFFFC400, OPAQUE_BLACK_ARGB, blueFree = true),
        )
    }

    @Test
    fun chatColorsAreLocalToAccountGroupAndSide() {
        BubbleColorPreferences.writeChatColor(preferences, " account-a ", " GROUP-A ", BubbleSide.Mine, 0xFFABCDEF)
        assertEquals(
            0xFFABCDEF,
            BubbleColorPreferences.readChatColor(preferences, "account-a", "group-a", BubbleSide.Mine),
        )
        assertNull(BubbleColorPreferences.readChatColor(preferences, "account-a", "group-a", BubbleSide.Other))
        assertNull(BubbleColorPreferences.readChatColor(preferences, "account-a", "group-b", BubbleSide.Mine))
        assertNull(BubbleColorPreferences.readChatColor(preferences, "account-b", "group-a", BubbleSide.Mine))
    }

    @Test
    fun clearingChatColorFallsBackToGlobalResolver() {
        BubbleColorPreferences.writeChatColor(preferences, "account-a", "group-a", BubbleSide.Other, 0xFFABCDEF)
        BubbleColorPreferences.writeChatColor(preferences, "account-a", "group-a", BubbleSide.Other, null)
        val chatOverride = BubbleColorPreferences.readChatColor(preferences, "account-a", "group-a", BubbleSide.Other)
        assertEquals(0xFF123456, resolveBubbleColorArgb(chatOverride, 0xFF123456, 0xFF654321))
    }

    @Test
    fun resolverPrefersChatThenGlobalThenThemeDefault() {
        assertEquals(0xFF111111, resolveBubbleColorArgb(0xFF111111, 0xFF222222, 0xFF333333))
        assertEquals(0xFF222222, resolveBubbleColorArgb(null, 0xFF222222, 0xFF333333))
        assertEquals(0xFF333333, resolveBubbleColorArgb(null, null, 0xFF333333))
    }

    @Test
    fun customHexParserAcceptsOpaqueRgbOnly() {
        assertEquals(0xFFA1B2C3, parseOpaqueColorHex("#A1b2C3"))
        assertEquals(0xFF00FF11, parseOpaqueColorHex(" 00ff11 "))
        assertNull(parseOpaqueColorHex("#123"))
        assertNull(parseOpaqueColorHex("#80112233"))
        assertNull(parseOpaqueColorHex("not-a-color"))
    }

    @Test
    fun hsvPickerModelRoundTripsOpaqueRgbColors() {
        listOf(0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFF123456, 0xFFFFFFFF, 0xFF000000).forEach { argb ->
            assertEquals(argb, opaqueArgbToHsv(argb).toOpaqueArgb())
        }
    }

    @Test
    fun hsvPickerModelWrapsHueAndClampsChannels() {
        assertEquals(0xFFFF0000, HsvColor(hue = 360f, saturation = 1f, value = 1f).toOpaqueArgb())
        assertEquals(0xFFFFFFFF, HsvColor(hue = -120f, saturation = -1f, value = 2f).toOpaqueArgb())
        assertEquals(0xFF000000, HsvColor(hue = 120f, saturation = 1f, value = -1f).toOpaqueArgb())
    }

    @Test
    fun readableTextAlwaysMeetsWcagAaForOpaqueCustomColors() {
        listOf(0xFF000000, 0xFFFFFFFF, 0xFF777777, 0xFF06B6D4).forEach(::assertReadableContrast)
    }

    @Test
    fun tonalPresetsIncludePureBlackAndWhite() {
        val presets = tonalBubbleColorPresets()
        assertTrue(presets.contains(OPAQUE_BLACK_ARGB))
        assertTrue(presets.contains(OPAQUE_WHITE_ARGB))
    }

    @Test
    fun tonalPresetsMatchDocumentedGoldenPaletteContract() {
        val presets = tonalBubbleColorPresets()
        assertTrue("expected 8-12 presets, got ${presets.size}", presets.size in 8..12)
        assertEquals(
            listOf(
                OPAQUE_BLACK_ARGB,
                OPAQUE_WHITE_ARGB,
                0xFFB91C1CL,
                0xFFC2410CL,
                0xFFA16207L,
                0xFF15803DL,
                0xFF0E7490L,
                0xFF1D4ED8L,
                0xFF6D28D9L,
                0xFFBE185DL,
            ),
            presets,
        )
        presets.forEach(::assertReadableContrast)
    }

    private fun readLegacy(
        theme: BubbleTheme,
        side: BubbleSide,
    ) = BubbleColorPreferences.readLegacyGlobalColor(preferences, theme, side)

    private fun writeLegacy(
        theme: BubbleTheme,
        side: BubbleSide,
        argb: Long?,
    ) = BubbleColorPreferences.writeLegacyGlobalColor(preferences, theme, side, argb)

    private fun readGlobal(
        accountRef: String,
        theme: BubbleTheme,
        side: BubbleSide,
    ) = BubbleColorPreferences.readGlobalColor(preferences, accountRef, theme, side)

    private fun writeGlobal(
        accountRef: String,
        theme: BubbleTheme,
        side: BubbleSide,
        argb: Long?,
    ) = BubbleColorPreferences.writeGlobalColor(preferences, accountRef, theme, side, argb)

    private fun assertReadableContrast(background: Long) {
        val foreground = readableTextArgb(background)
        assertTrue(
            "foreground ${foreground?.toString(16)} on ${background.toString(16)} must meet WCAG AA",
            foreground != null && contrastRatio(foreground, background) >= WCAG_AA_NORMAL_TEXT_CONTRAST,
        )
    }
}
