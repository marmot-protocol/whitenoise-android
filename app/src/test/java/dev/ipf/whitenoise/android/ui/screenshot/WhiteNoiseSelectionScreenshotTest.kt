package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.common.DialogToggleControl
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogToggleRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.settings.SettingsCheckbox
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import org.junit.Test
import org.robolectric.annotation.Config

/** Circular selection marks and rows across Light, Dark, AMOLED, and RTL 2x font (#5587). */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class WhiteNoiseSelectionScreenshotTest : ShotsComposeTest() {
    /** Circular unchecked, checked, indeterminate, and disabled marks in Light theme. */
    @Test fun circularSelectionControlsLight() {
        render()
        capture("light")
    }

    /** Circular unchecked, checked, indeterminate, and disabled marks in Dark theme. */
    @Test fun circularSelectionControlsDark() {
        render(darkTheme = true)
        capture("dark")
    }

    /** Circular selection controls maintain crisp outline and fill contrast on pure black AMOLED. */
    @Test fun circularSelectionControlsAmoled() {
        render(darkTheme = true, amoled = true)
        capture("amoled")
    }

    /** RTL layout mirrors check rows cleanly and keeps circular marks aligned at 2x font scale. */
    @Test fun circularSelectionControlsRtlLargeFont() {
        render(layoutDirection = LayoutDirection.Rtl, fontScale = 2f)
        capture("rtl_large_font")
    }

    /** Renders standalone circular marks plus dialog and settings checkbox rows under [ShotsScaledTheme]. */
    private fun render(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                amoled = amoled,
                fontScale = fontScale,
                layoutDirection = layoutDirection,
            ) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    Column(
                        modifier = Modifier.padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        StandaloneMarksStrip()
                        DialogCheckRowsSample()
                        SettingsCheckboxSample()
                    }
                }
            }
        }
    }

    /** Standalone enabled and disabled off/on/indeterminate circular marks. */
    @Suppress("FunctionNaming")
    @Composable
    private fun StandaloneMarksStrip() {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WhiteNoiseSelectionCheckbox(checked = false, enabled = true)
            WhiteNoiseSelectionCheckbox(checked = true, enabled = true)
            WhiteNoiseSelectionCheckbox(state = ToggleableState.Indeterminate, enabled = true)
            WhiteNoiseSelectionCheckbox(checked = false, enabled = false)
            WhiteNoiseSelectionCheckbox(checked = true, enabled = false)
            WhiteNoiseSelectionCheckbox(state = ToggleableState.Indeterminate, enabled = false)
        }
    }

    /** Dialog checkbox rows showing unchecked, checked, and disabled states. */
    @Suppress("FunctionNaming")
    @Composable
    private fun DialogCheckRowsSample() {
        Column(modifier = Modifier.padding(horizontal = 24.dp)) {
            WhiteNoiseDialogToggleRow(
                title = "Unchecked option",
                checked = false,
                onCheckedChange = {},
                control = DialogToggleControl.Checkbox,
            )
            WhiteNoiseDialogToggleRow(
                title = "Selected option",
                checked = true,
                onCheckedChange = {},
                control = DialogToggleControl.Checkbox,
            )
            WhiteNoiseDialogToggleRow(
                title = "Disabled selected option",
                checked = true,
                onCheckedChange = {},
                control = DialogToggleControl.Checkbox,
                enabled = false,
            )
        }
    }

    /** Settings group with checked and unchecked circular checkboxes. */
    @Suppress("FunctionNaming")
    @Composable
    private fun SettingsCheckboxSample() {
        SettingsGroup {
            row("checked") { context ->
                SettingsCheckbox(
                    context = context,
                    title = "Include attachments",
                    subtitle = "Export saved media files",
                    checked = true,
                    onCheckedChange = {},
                    leading = null,
                )
            }
            row("unchecked") { context ->
                SettingsCheckbox(
                    context = context,
                    title = "Delete after export",
                    checked = false,
                    onCheckedChange = {},
                    leading = null,
                )
            }
        }
    }

    /** Captures [TAG] into the shared snapshots directory. */
    private fun capture(variant: String) {
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/white_noise_selection_$variant.png")
    }

    private companion object {
        const val TAG = "white-noise-selection"
    }
}
