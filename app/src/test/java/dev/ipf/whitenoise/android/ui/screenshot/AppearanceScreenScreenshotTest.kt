package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.DateFormatPreference
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.TimeFormatPreference
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.AppearanceScreen
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Screenshot baselines for the Appearance settings screen.
 * The tall viewport keeps every group visible so the whole screen is one comparable frame.
 */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AppearanceScreenScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()
    private val originalTimeFormat = DateTimeFormatState.timeFormat
    private val originalDateFormat = DateTimeFormatState.dateFormat
    private val originalSystem24Hour = DateTimeFormatState.system24Hour
    private val originalDeviceRegion = DateTimeFormatState.deviceRegion

    /** Platform inputs are process-wide; start every frame from the regional defaults. */
    @Before fun resetPlatformInputs() {
        DateTimeFormatState.system24Hour = null
        DateTimeFormatState.deviceRegion = null
    }

    /** Restores process-wide date and time inputs for subsequent tests. */
    @After fun restoreTimeFormatting() {
        DateTimeFormatState.timeFormat = originalTimeFormat
        DateTimeFormatState.dateFormat = originalDateFormat
        DateTimeFormatState.system24Hour = originalSystem24Hour
        DateTimeFormatState.deviceRegion = originalDeviceRegion
    }

    /** Default light rendering with the System theme card selected. */
    @Test fun appearanceLight() {
        render(AppThemeMode.System)
        capture("light")
    }

    @Test fun appearanceDark() {
        render(AppThemeMode.Dark, ShotsLook.Dark)
        capture("dark")
    }

    /** The current Amoled palette with its outlined group and the AMOLED card selected. */
    @Test fun appearanceAmoled() {
        render(AppThemeMode.Amoled, ShotsLook.Amoled)
        capture("amoled")
    }

    /** Titles, subtitles and the long colour descriptions at 200% font scale. */
    @Test fun appearanceLargeFont() {
        render(AppThemeMode.System, ShotsLook(fontScale = 2f))
        capture("large_font")
    }

    /** Right-to-left mirroring of icons, radio buttons and text alignment. */
    @Test fun appearanceRtl() {
        render(AppThemeMode.System, ShotsLook(rtl = true))
        capture("rtl")
    }

    /** The date and time dialog: every choice labelled by its example, Automatic selected. */
    @Test fun dateTimeFormatDialogLight() {
        render(AppThemeMode.System)
        captureDateTimeDialog("light")
    }

    /** The date and time format dialog enables Reset once a non-default format is chosen. */
    @Test fun dateTimeFormatDialogExplicitEnablesReset() {
        render(AppThemeMode.System) {
            it.updateTimeFormat(TimeFormatPreference.TwentyFourHour)
            it.updateDateFormat(DateFormatPreference.YearMonthDay)
        }
        captureDateTimeDialog(null)
        composeRule.onNodeWithTag("date_time_format.reset").assertIsEnabled()
    }

    /** The localized dialog fits at double font size in RTL. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
    fun dateTimeFormatDialogLargeRtl() {
        render(AppThemeMode.System, ShotsLook.LargeRtl)
        captureDateTimeDialog("large_rtl")
    }

    private fun captureDateTimeDialog(variant: String?) {
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("appearance.date_time_format"))
        composeRule.onNodeWithTag("appearance.date_time_format").performClick()
        composeRule.waitForIdle()
        if (variant == null) return
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/appearance_date_time_format_dialog_$variant.png")
    }

    /** The actual local-only sample and its controls remain visible in the light palette. */
    @Test fun accessibilityPreviewLight() {
        render(AppThemeMode.System)
        capturePreview("light")
    }

    /** The dark preview keeps synthetic bubbles separate from its local simulation controls. */
    @Test fun accessibilityPreviewDark() {
        render(AppThemeMode.Dark, ShotsLook.Dark)
        capturePreview("dark")
    }

    /** Lazily compose the whole preview before capturing its production content and simulation controls. */
    private fun capturePreview(variant: String) {
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("appearance.accessibility.preview"))
        composeRule.onNodeWithText("Readability preview").performScrollTo().performClick()
        composeRule.onNodeWithTag("appearance.accessibility.preview").performScrollTo()
        composeRule
            .onNodeWithTag("appearance.accessibility.preview")
            .captureRoboImage("src/test/snapshots/appearance_accessibility_preview_$variant.png")
    }

    /** Compose the production screen with an isolated app state and no-op navigation callbacks. */
    private fun render(
        mode: AppThemeMode,
        look: ShotsLook = ShotsLook.Light,
        prepare: (WhiteNoiseAppState) -> Unit = {},
    ) {
        ShotsSettingsFixtures.clearedPrefs()
        val appState =
            ShotsSettingsFixtures.settingsAppState().also {
                it.updateThemeMode(mode)
                prepare(it)
            }
        composeRule.setScaledContent(look) {
            AppearanceScreen(
                appState = appState,
                onBack = {},
                onOpenActionColor = {},
                onOpenChatBubbleColors = {},
            )
        }
    }

    /** Capture the whole window so the top bar, both groups and their spacing are all pinned. */
    private fun capture(variant: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/appearance_screen_$variant.png")
    }
}
