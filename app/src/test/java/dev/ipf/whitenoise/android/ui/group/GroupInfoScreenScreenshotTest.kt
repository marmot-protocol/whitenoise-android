package dev.ipf.whitenoise.android.ui.group

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual regression coverage for a chat's Developer tools with the member CSV export row. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h520dp-xxhdpi")
class GroupInfoScreenScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Identifiers and member export, light. */
    @Test
    fun membersExportLight() = capture(darkTheme = false, "group_info_members_export_light.png")

    /** Identifiers and member export, dark. */
    @Test
    fun membersExportDark() = capture(darkTheme = true, "group_info_members_export_dark.png")

    /** Right-to-left layout. */
    @Test
    @Config(qualifiers = "ar-w360dp-h520dp-xxhdpi")
    fun membersExportRtl() = capture(darkTheme = false, "group_info_members_export_rtl.png")

    /** 200% font scale. */
    @Test
    @Config(qualifiers = "en-w360dp-h720dp-xxhdpi")
    fun membersExportLargeText() = capture(darkTheme = false, "group_info_members_export_font_200.png", fontScale = 2f)

    private fun capture(
        darkTheme: Boolean,
        name: String,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                Screen(darkTheme)
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    @Composable
    private fun Screen(darkTheme: Boolean) {
        WhiteNoiseTheme(darkTheme = darkTheme) {
            Surface {
                GroupInfoScreen(
                    groupIdHex = "4f1d2c3b5a6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f7a8",
                    nostrGroupIdHex = "9c8b7a6f5e4d3c2b1a0f9e8d7c6b5a4f3e2d1c0b9a8f7e6d5c4b3a2f1e0d9c8b",
                    memberCount = 12,
                    buildMembersCsv = { "" },
                    onBack = {},
                )
            }
        }
    }
}
