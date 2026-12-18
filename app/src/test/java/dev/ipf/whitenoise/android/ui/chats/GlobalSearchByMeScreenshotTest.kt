package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The "By me" quick filter (#3349) at the head of the search mode chips, inactive and active, across themes. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class GlobalSearchByMeScreenshotTest : ShotsComposeV2Test() {
    @Test fun inactiveLight() = capture("inactive_light", active = false)

    @Test fun activeLight() = capture("active_light", active = true)

    @Test fun activeDark() = capture("active_dark", active = true, dark = true)

    @Test fun activeAmoled() = capture("active_amoled", active = true, dark = true, amoled = true)

    /** Active, right-to-left at double font scale on a narrow screen. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun activeLargeRtl() = capture("active_large_rtl", active = true, largeRtl = true)

    /** Tapping toggles the stable self sender filter; TalkBack reads the visible "By me" with its selected state. */
    @Test fun tapTogglesTheSelfSenderFilterWithAnAccessibleSelectedState() {
        var state by mutableStateOf(GlobalSearchState(isOpen = true))
        composeRule.setContent {
            WhiteNoiseTheme {
                GlobalSearchAttachmentModes(
                    state = state,
                    onSelectionChange = {},
                    byMe = GlobalSearchByMe(SELF, "You") { state = toggleGlobalSearchByMe(state, SELF, "You") },
                )
            }
        }
        val chip = composeRule.onNodeWithTag(GLOBAL_SEARCH_BY_ME_TAG)
        chip.assertHeightIsAtLeast(32.dp)
        assertEquals(false, chip.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        assertEquals(null, chip.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription))
        composeRule.onNodeWithText("By me", useUnmergedTree = true).assertExists()
        chip.performClick()
        composeRule.runOnIdle { assertEquals(true, state.byMeActive(SELF)) }
        assertEquals(true, chip.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
    }

    private fun capture(
        name: String,
        active: Boolean,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val base = GlobalSearchState(isOpen = true)
        val state = if (active) toggleGlobalSearchByMe(base, SELF, "You") else base
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(Modifier.width(if (largeRtl) 320.dp else 360.dp).testTag("modes")) {
                    GlobalSearchAttachmentModes(
                        state = state,
                        onSelectionChange = {},
                        byMe = GlobalSearchByMe(SELF, "You") {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("modes").captureRoboImage("src/test/snapshots/global_search_by_me_$name.png")
    }

    private companion object {
        val SELF = "ab".repeat(32)
    }
}
