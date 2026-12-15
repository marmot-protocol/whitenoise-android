package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.BubbleColorPair
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The light journey of Chat bubble colors from Settings → Appearance through Chat defaults to one chat. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class BubbleColorsJourneyScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Device red sent bubbles in Appearance, account green on Chat defaults, one chat adding blue received ones. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "bubble_colors",
                spec = BUBBLE_COLORS,
                device = light(RED, null),
                account = light(GREEN, null),
                chat = light(GREEN, BLUE),
                deviceRowTag = BUBBLE_COLORS_DEVICE_ROW_TAG,
            ) { appState ->
                AppearanceScreen(appState = appState, onBack = {}, onOpenActionColor = {}, onOpenChatBubbleColors = {})
            },
        )
    }

    /** Only Light has a custom pair in this journey. */
    private fun light(
        mine: Long?,
        other: Long?,
    ) = BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(mine, other))

    private companion object {
        const val RED = 0xFFB91C1CL
        const val GREEN = 0xFF15803DL
        const val BLUE = 0xFF1D4ED8L
    }
}
