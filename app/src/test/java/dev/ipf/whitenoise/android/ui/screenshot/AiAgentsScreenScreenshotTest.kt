package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.AiAgentsContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** AI agents in light, dark, AMOLED, RTL, at font scale 2.0 and without a public key, tall enough for Works with. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1280dp-mdpi")
class AiAgentsScreenScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Light theme. */
    @Test
    fun aiAgentsScreenLight() = capture("ai_agents_screen_light", dark = false, amoled = false)

    /** Dark theme. */
    @Test
    fun aiAgentsScreenDark() = capture("ai_agents_screen_dark", dark = true, amoled = false)

    /** AMOLED: outlined groups on black. */
    @Test
    fun aiAgentsScreenAmoled() = capture("ai_agents_screen_amoled", dark = true, amoled = true)

    /** RTL: the copy button, key row and harness grid mirror, logos staying ahead of their names. */
    @Test
    fun aiAgentsScreenRtl() = capture("ai_agents_screen_rtl", dark = false, rtl = true)

    /** Font scale 2.0: the harness grid reflows to fewer columns and every name stays whole. */
    @Test
    @Config(qualifiers = "en-w360dp-h2400dp-mdpi")
    fun aiAgentsScreenFont2x() = capture("ai_agents_screen_font_2x", dark = false, fontScale = 2f)

    /** Without a public key: the error callout above the disabled copy button and key row. */
    @Test
    fun aiAgentsScreenWithoutPublicKey() = capture("ai_agents_screen_no_key_light", dark = false, npub = null)

    /** Renders the fixture and records its screenshot baseline. */
    private fun capture(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        npub: String? = PREVIEW_NPUB,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        render(dark, amoled, npub, fontScale, rtl)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(
        dark: Boolean,
        amoled: Boolean,
        npub: String?,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale) {
                    AiAgentsContent(npub = npub, onBack = {}, onCopy = { _, _ -> true }, onOpenDocs = { true })
                }
            }
        }
    }

    private companion object {
        private const val PREVIEW_NPUB = "npub1" + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
