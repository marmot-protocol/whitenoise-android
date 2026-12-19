package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.settings.AccountHubGroup
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ErrorCollector
import org.robolectric.annotation.Config

/** Captures the Account screen’s profile row across loading and saved-profile states. */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class ProfileReadinessScreenshotTest : ShotsComposeTest() {
    @get:Rule val screenshotErrors = ErrorCollector()

    /** Every profile state keeps the editor action reachable across themes, direction and font scale. */
    @Test fun readinessMatrix() {
        val empty = profileEditMetadata("", "", "", "", "", "")
        val full = profileEditMetadata("Alice", "Bio", "picture", "banner", "address", "lightning")
        val states =
            listOf(
                "loading" to ProfileReadiness.Loading,
                "unavailable" to ProfileReadiness.Unavailable,
                "empty" to profileReadiness(empty),
                "partial" to profileReadiness(empty.copy(name = "Alice")),
                "full" to profileReadiness(full),
            )
        val frame = mutableStateOf(states.first().second)
        val theme = mutableStateOf("light")
        var opened: SettingsDetail? = null
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = theme.value == "dark" || theme.value == "amoled",
                amoled = theme.value == "amoled",
                fontScale = if (theme.value == "large") 2f else 1f,
                layoutDirection = if (theme.value == "rtl") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface {
                    Column(Modifier.width(if (theme.value == "narrow") 280.dp else 360.dp).padding(16.dp)) {
                        AccountHubGroup(frame.value) { opened = it }
                    }
                }
            }
        }
        for (style in listOf("light", "dark", "amoled", "large", "narrow", "rtl")) {
            for ((name, readiness) in states) {
                composeRule.runOnIdle {
                    theme.value = style
                    frame.value = readiness
                }
                composeRule.onNodeWithText("Profile").assertHasClickAction()
                capture("${name}_$style")
            }
        }
        composeRule.onNodeWithText("Profile").performClick()
        composeRule.runOnIdle { assertEquals(SettingsDetail.Profile, opened) }
    }

    /** Compare every state and appearance before reporting screenshot mismatches. */
    private fun capture(name: String) {
        screenshotErrors.checkSucceeds {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/profile_readiness_$name.png")
        }
    }
}
