package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The light journey of Read messages aloud from Settings → Read Aloud through Chat defaults to one chat. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class TtsAutoReadScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Device Off in Settings → Read Aloud, account On on Chat defaults, one chat Off. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "tts_auto_read",
                spec = TTS_AUTO_READ,
                device = false,
                account = true,
                chat = false,
                deviceRowTag = TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG,
            ) { appState -> TextToSpeechScreen(appState = appState, onBack = {}) },
        )
    }
}
