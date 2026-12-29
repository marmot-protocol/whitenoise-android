package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.AiAgentsContent
import org.junit.Test
import org.robolectric.annotation.Config

/** AI agents in light, dark, AMOLED, RTL, at font scale 2.0 and without a public key, tall enough for Works with. */
@Config(qualifiers = "en-w360dp-h1280dp-mdpi")
class AiAgentsScreenScreenshotTest : ShotsComposeTest() {
    @Test fun aiAgentsScreenLight() = capture("ai_agents_screen_light", dark = false, amoled = false)

    @Test fun aiAgentsScreenAmoled() = capture("ai_agents_screen_amoled", dark = true, amoled = true)

    /** RTL: the copy and share buttons, key row and harness grid mirror, each logo staying above its name. */
    @Test fun aiAgentsScreenRtl() = capture("ai_agents_screen_rtl", dark = false, rtl = true)

    /** Font scale 2.0: the harness grid reflows to fewer columns and every name stays whole. */
    @Test
    @Config(qualifiers = "en-w360dp-h2400dp-mdpi")
    fun aiAgentsScreenFont2x() = capture("ai_agents_screen_font_2x", dark = false, fontScale = 2f)

    /** Without a public key: the error callout above the disabled copy and share buttons and key row. */
    @Test fun aiAgentsScreenWithoutPublicKey() = capture("ai_agents_screen_no_key_light", dark = false, npub = null)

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

    /** Mounts the AI agents screen under the requested look without live runtime calls. */
    private fun render(
        dark: Boolean,
        amoled: Boolean,
        npub: String?,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        composeRule.setThemedContent(ShotsLook(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl)) {
            AiAgentsContent(npub = npub, onBack = {}, onCopy = { _, _ -> true }, onOpenDocs = { true })
        }
    }

    private companion object {
        private const val PREVIEW_NPUB = "npub1" + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
