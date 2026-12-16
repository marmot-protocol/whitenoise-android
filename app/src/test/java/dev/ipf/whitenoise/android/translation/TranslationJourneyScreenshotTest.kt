package dev.ipf.whitenoise.android.translation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingJourney
import dev.ipf.whitenoise.android.ui.settings.TranslationSettingsScreen
import dev.ipf.whitenoise.android.ui.settings.captureScopedSettingJourney
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class TranslationJourneyScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Automatic translation in light: device On in Settings → Translate, account Off on Chat defaults, one chat On. */
    @Test
    fun automaticTranslationJourneyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "translation",
                spec = TRANSLATION_ENABLED,
                device = true,
                account = false,
                chat = true,
                deviceRowTag = "translation.automatic",
            ) { appState -> TranslationSettingsScreen(appState, onBack = {}) },
        )
    }

    /** The target language in light: device Spanish, account German on Chat defaults, one chat French. */
    @Test
    fun targetLanguageJourneyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "translation_target",
                spec = TRANSLATION_TARGET,
                device = "es",
                account = "de",
                chat = "fr",
                deviceRowTag = "translation.target",
            ) { appState -> TranslationSettingsScreen(appState, onBack = {}) },
        )
    }
}
