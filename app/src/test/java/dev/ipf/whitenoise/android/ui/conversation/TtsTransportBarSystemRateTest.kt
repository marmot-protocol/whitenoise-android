package dev.ipf.whitenoise.android.ui.conversation

import android.app.Application
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.ttsRateLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/** Verifies [TtsTransportBar] observes live OS System TTS rate changes and requeues buffered speech. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TtsTransportBarSystemRateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun systemRateContentObserverChangeRequeuesBufferedSpeechAtNextBoundary() {
        val resolver = app.contentResolver
        val uri = Settings.Secure.getUriFor(Settings.Secure.TTS_DEFAULT_RATE)
        val originalSystemRate = Settings.Secure.getString(resolver, Settings.Secure.TTS_DEFAULT_RATE)
        Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 150f)

        val appState = UiOtherFixtures.appState(app, activeAccountRef = "account-a")
        appState.setTtsRateOverride(null)
        assertNull(appState.ttsRatePreferences.rateOverride.value)
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)

        try {
            assertTrue(appState.ttsController.speak("First. Second. Third.", Locale.US))
            composeRule.setContent {
                WhiteNoiseTheme {
                    TtsTransportBar(appState = appState)
                }
            }
            composeRule.waitForIdle()
            assertEquals(listOf(1.5f, 1.5f, 1.5f), engine.appliedRates.take(3))
            val initialRateDescription = app.getString(R.string.tts_bar_rate_control, ttsRateLabel(1.5f, Locale.US))
            composeRule.onNodeWithContentDescription(initialRateDescription).assertExists()

            // Change OS System TTS rate and dispatch registered ContentObservers while the bar is mounted.
            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 200f)
            shadowOf(resolver).getContentObservers(uri).forEach { it.dispatchChange(false, uri) }
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()

            val updatedRateDescription = app.getString(R.string.tts_bar_rate_control, ttsRateLabel(2.0f, Locale.US))
            composeRule.onNodeWithContentDescription(updatedRateDescription).assertExists()

            // Completing the current sentence requeues remaining buffered chunks at the new OS rate.
            engine.complete(0)
            assertEquals(listOf(2.0f, 2.0f), engine.appliedRates.takeLast(2))
        } finally {
            appState.ttsController.stop()
            appState.ttsController.detachEngine()
            Settings.Secure.putString(resolver, Settings.Secure.TTS_DEFAULT_RATE, originalSystemRate)
        }
    }
}
