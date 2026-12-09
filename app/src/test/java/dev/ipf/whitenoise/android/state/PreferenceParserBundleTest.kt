package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #559: pure preference enums round-trip and fall back on unknown values, so saved choices survive. */
class PreferenceParserBundleTest {
    // ---- AppThemeMode -------------------------------------------------------

    @Test
    fun appThemeMode_roundTripsEveryEntry() {
        AppThemeMode.entries.forEach { mode ->
            assertEquals(mode, AppThemeMode.fromPreference(mode.preferenceValue))
        }
    }

    @Test
    fun appThemeMode_preferenceValuesAreTheStableWireStrings() {
        // These strings are persisted; pin them so a rename is a visible diff.
        assertEquals("system", AppThemeMode.System.preferenceValue)
        assertEquals("light", AppThemeMode.Light.preferenceValue)
        assertEquals("dark", AppThemeMode.Dark.preferenceValue)
        assertEquals("amoled", AppThemeMode.Amoled.preferenceValue)
    }

    @Test
    fun appThemeMode_defaultsToSystemForNullOrUnknown() {
        assertEquals(AppThemeMode.System, AppThemeMode.fromPreference(null))
        assertEquals(AppThemeMode.System, AppThemeMode.fromPreference(""))
        assertEquals(AppThemeMode.System, AppThemeMode.fromPreference("garbage"))
        // Stored values match exactly, so a differently-cased string falls back.
        assertEquals(AppThemeMode.System, AppThemeMode.fromPreference("DARK"))
    }

    @Test
    fun appThemeMode_resolveDarkThemeFollowsTheModeNotTheSystem() {
        // System defers to the platform flag; the explicit modes ignore it.
        assertTrue(AppThemeMode.System.resolveDarkTheme(systemDarkTheme = true))
        assertFalse(AppThemeMode.System.resolveDarkTheme(systemDarkTheme = false))
        assertFalse(AppThemeMode.Light.resolveDarkTheme(systemDarkTheme = true))
        assertTrue(AppThemeMode.Dark.resolveDarkTheme(systemDarkTheme = false))
        assertTrue(AppThemeMode.Amoled.resolveDarkTheme(systemDarkTheme = false))
    }

    @Test
    fun appThemeMode_isAmoledOnlyForAmoled() {
        assertTrue(AppThemeMode.Amoled.isAmoled)
        assertFalse(AppThemeMode.System.isAmoled)
        assertFalse(AppThemeMode.Light.isAmoled)
        assertFalse(AppThemeMode.Dark.isAmoled)
    }

    // ---- EnterKeyBehavior ---------------------------------------------------

    @Test
    fun enterKeyBehavior_roundTripsEveryEntry() {
        EnterKeyBehavior.entries.forEach { behavior ->
            assertEquals(behavior, EnterKeyBehavior.fromPreference(behavior.preferenceValue))
        }
    }

    @Test
    fun enterKeyBehavior_preferenceValuesAreTheStableWireStrings() {
        assertEquals("send", EnterKeyBehavior.SendMessage.preferenceValue)
        assertEquals("newline", EnterKeyBehavior.NewLine.preferenceValue)
    }

    @Test
    fun enterKeyBehavior_defaultsToNewLineForNullOrUnknown() {
        assertEquals(EnterKeyBehavior.NewLine, EnterKeyBehavior.DEFAULT)
        assertEquals(EnterKeyBehavior.DEFAULT, EnterKeyBehavior.fromPreference(null))
        assertEquals(EnterKeyBehavior.DEFAULT, EnterKeyBehavior.fromPreference(""))
        assertEquals(EnterKeyBehavior.DEFAULT, EnterKeyBehavior.fromPreference("garbage"))
        assertEquals(EnterKeyBehavior.DEFAULT, EnterKeyBehavior.fromPreference("SEND"))
    }

    @Test
    fun enterKeyBehavior_preservesExplicitSendPreference() {
        assertEquals(EnterKeyBehavior.SendMessage, EnterKeyBehavior.fromPreference("send"))
    }
}
