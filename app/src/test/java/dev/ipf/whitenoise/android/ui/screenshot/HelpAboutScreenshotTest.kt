package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.AboutContent
import dev.ipf.whitenoise.android.ui.settings.BugReportContent
import dev.ipf.whitenoise.android.ui.settings.HelpScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Help, the reviewed bug report with its pinned action, About's build facts, and a refused hand-off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class HelpAboutScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Help in the light theme. */
    @Test
    fun helpLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                HelpScreen(onBack = {}, onOpenBugReport = {}, onOpenAbout = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/help_light.png")
    }

    /** The reviewed bug report: destination, both privacy callouts and the pinned action. */
    @Test
    fun bugReportLight() {
        renderBugReport(accepted = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/help_bug_report_light.png")
    }

    /** A refused hand-off: the recoverable dialog over the screen. */
    @Test
    fun bugReportRefusedLight() {
        renderBugReport(accepted = false)
        composeRule.onNodeWithTag("help.bug.open").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("help.open_failed").captureRoboImage("src/test/snapshots/help_open_failed_light.png")
    }

    /** About in the light theme. */
    @Test
    fun aboutLight() {
        renderAbout()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/about_licenses_light.png")
    }

    /** The retained Developer destination fits alongside build facts and legal links. */
    @Test
    fun aboutDeveloperEnabled() {
        renderAbout(developerMode = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/about_developer_enabled_light.png")
    }

    /** Composes the bug report screen with the given callbacks. */
    private fun renderBugReport(accepted: Boolean) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                BugReportContent(onBack = {}, onOpenReport = { accepted })
            }
        }
    }

    /** Composes the About screen with the given callbacks. */
    private fun renderAbout(developerMode: Boolean = false) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                AboutContent(
                    developerMode = developerMode,
                    versionName = "1.4.0",
                    buildNumber = "140",
                    mdkShortSha = "0a5ab20",
                    onBack = {},
                    onOpenLicenses = { true },
                    onOpenPrivacy = { true },
                )
            }
        }
    }
}
