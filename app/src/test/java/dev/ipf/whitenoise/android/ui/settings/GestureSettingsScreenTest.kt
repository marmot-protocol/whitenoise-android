package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.SwipeAction
import dev.ipf.whitenoise.android.state.SwipeBinding
import dev.ipf.whitenoise.android.state.SwipePreferenceState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real settings controls and deterministic visuals across themes and large RTL text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GestureSettingsScreenTest {
    @get:Rule val rule = createComposeRule()

    /** Records the default gesture choices in the light theme. */
    @Test fun light() = screen("light")

    /** Records the same default choices with dark-theme surface and text contrast. */
    @Test fun dark() = screen("dark", dark = true)

    /** Records default choices against the AMOLED surface tokens. */
    @Test fun amoled() = screen("amoled", dark = true, amoled = true)

    /** Records mirrored layout and scroll reachability at twice the default text scale. */
    @Test fun largeRtl() = screen("large_rtl", scale = 2f, rtl = true)

    /** Records independently configured message and chat bindings rather than only their defaults. */
    @Test fun configured() =
        screen(
            "configured",
            state =
                SwipePreferenceState(
                    SwipeAction.Reply,
                    SwipeAction.Forward,
                    SwipeAction.ReadUnread,
                    SwipeAction.MuteUnmute,
                ),
        )

    /** Every binding opens its selector and Reset invokes only the explicit reset action. */
    @Test fun allFourChoicesAreReachableAndResetIsExplicit() {
        val changes = mutableListOf<Pair<SwipeBinding, SwipeAction>>()
        var resets = 0
        rule.setContent {
            WhiteNoiseTheme {
                GestureSettingsContent(SwipePreferenceState(), { b, a -> changes.add(b to a) }, { resets++ }, {})
            }
        }
        val picks = listOf("Reply", "Forward", "Read / unread", "Pin / unpin")
        SwipeBinding.entries.forEachIndexed { index, binding ->
            rule.onNodeWithTag("gestures." + binding.name).performScrollTo().performClick()
            rule.onNodeWithText(picks[index], useUnmergedTree = true).performClick()
        }
        rule.onNodeWithTag("gestures.reset").performScrollTo().performClick()
        assertEquals(SwipeBinding.entries, changes.map { it.first })
        assertEquals(1, resets)
    }

    @Test fun pullUnreadSettingExposesIndependentOptOut() {
        var enabled = true
        rule.setContent {
            WhiteNoiseTheme {
                GestureSettingsContent(SwipePreferenceState(), { _, _ -> }, {}, {}, { enabled = it })
            }
        }
        rule.onNodeWithTag("gestures.pull_unread").performScrollTo().performClick()
        assertEquals(false, enabled)
    }

    @Test fun flipToShowQrSettingIsAnOptIn() {
        var enabled = false
        rule.setContent {
            WhiteNoiseTheme {
                GestureSettingsContent(
                    SwipePreferenceState(),
                    { _, _ -> },
                    {},
                    {},
                    onFlipToShowQrChange = { enabled = it },
                )
            }
        }
        val toggleTag = "gestures.flip_to_show_qr"
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(toggleTag))
        rule.onNodeWithTag(toggleTag).assertIsOff()
        rule.onRoot().captureRoboImage("src/test/snapshots/gesture_settings_flip_available.png")
        rule.onNodeWithTag(toggleTag).performClick()
        assertEquals(true, enabled)
    }

    @Test fun flipToShowQrSettingIsUnavailableWithoutAGravitySensor() {
        var changes = 0
        rule.setContent {
            WhiteNoiseTheme {
                GestureSettingsContent(
                    SwipePreferenceState(flipToShowQr = true),
                    { _, _ -> },
                    {},
                    {},
                    flipToShowQrSupported = false,
                    onFlipToShowQrChange = { changes++ },
                )
            }
        }
        val toggleTag = "gestures.flip_to_show_qr"
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(toggleTag))
        rule.onNodeWithTag(toggleTag).assertIsNotEnabled().assertIsOff()
        rule.onRoot().captureRoboImage("src/test/snapshots/gesture_settings_flip_unavailable.png")
        rule.onNodeWithTag(toggleTag).performTouchInput { click() }
        assertEquals(0, changes)
    }

    /** Mounts the stateless settings screen under controlled theme, direction, text scale and binding state. */
    private fun screen(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
        state: SwipePreferenceState = SwipePreferenceState(),
    ) {
        rule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = scale) {
                    GestureSettingsContent(state, { _, _ -> }, {}, {})
                }
            }
        }
        rule.onRoot().captureRoboImage("src/test/snapshots/gesture_settings_$name.png")
        if (scale > 1f) {
            SwipeBinding.entries.forEach { rule.onNodeWithTag("gestures." + it.name).performScrollTo() }
            val flipTag = "gestures.flip_to_show_qr"
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(flipTag))
            rule.onNodeWithTag(flipTag).assertIsOff().assertIsDisplayed()
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("gestures.reset"))
        }
    }
}
