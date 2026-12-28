package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.translation.ComposerTranslationBar
import dev.ipf.whitenoise.android.translation.ComposerTranslationEditing
import dev.ipf.whitenoise.android.translation.TranslationFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w400dp-h800dp-mdpi")
class ComposerTranslationBarScreenshotTest : ShotsComposeTest() {
    private var chosen = 0
    private var retried = 0

    /** The language chip opens the picker, not the editor of the translated text beside it. */
    @Test fun languageChipOpensThePicker() {
        render()
        composeRule.onNodeWithText(TRANSLATED).assertIsDisplayed()
        composeRule.onNodeWithTag("composer.translation.language").performClick()
        assertEquals(1, chosen)
        assertEquals(0, retried)
    }

    /** A failed request retries from the line itself and offers engine recovery. */
    @Test fun failureRetriesAndOffersTheEngine() {
        render(Appearance(outgoing = null, failure = TranslationFailure.MISSING_ENGINE))
        composeRule.onNodeWithTag("composer.translation.text").performClick()
        assertEquals(1, retried)
        composeRule.onNodeWithTag("translation.engine").assertIsDisplayed()
    }

    @Test fun light() = capture("composer_translation_light.png")

    @Test fun largeRtl() = capture("composer_translation_large_rtl.png", Appearance(scale = 2f, rtl = true))

    @Test fun pending() = capture("composer_translation_pending.png", Appearance(outgoing = null, pending = true))

    @Test fun empty() = capture("composer_translation_empty.png", Appearance(outgoing = null))

    @Test fun missingEngine() =
        capture(
            "composer_translation_missing_engine.png",
            Appearance(outgoing = null, failure = TranslationFailure.MISSING_ENGINE),
        )

    @Test fun detectionFailed() =
        capture(
            "composer_translation_detection_failed.png",
            Appearance(outgoing = null, failure = TranslationFailure.DETECTION),
        )

    @Test fun editedLight() = capture("composer_translation_edited_light.png", EDITED)

    @Test fun editedDark() = capture("composer_translation_edited_dark.png", EDITED.copy(dark = true))

    @Test fun editedLargeRtl() = capture("composer_translation_edited_large_rtl.png", EDITED.largeRtl())

    @Test fun outdatedLight() = capture("composer_translation_outdated_light.png", OUTDATED)

    @Test fun outdatedDark() = capture("composer_translation_outdated_dark.png", OUTDATED.copy(dark = true))

    @Test fun outdatedLargeRtl() = capture("composer_translation_outdated_large_rtl.png", OUTDATED.largeRtl())

    /** Translating again failed: the edit stays, with the problem and both ways out below it. */
    @Test fun outdatedFailure() =
        capture(
            "composer_translation_outdated_failure.png",
            OUTDATED.copy(failure = TranslationFailure.CONNECTION),
        )

    /** A cleared translation offers a new one instead of the original. */
    @Test fun cleared() = capture("composer_translation_cleared.png", Appearance(outgoing = null, edited = ""))

    private data class Appearance(
        val dark: Boolean = false,
        val amoled: Boolean = false,
        val scale: Float = 1f,
        val rtl: Boolean = false,
        val outgoing: String? = TRANSLATED,
        val pending: Boolean = false,
        val failure: TranslationFailure? = null,
        val edited: String? = null,
        val outdated: Boolean = false,
    ) {
        /** The same state at 200% text and right to left. */
        fun largeRtl() = copy(scale = 2f, rtl = true)
    }

    private fun capture(
        name: String,
        appearance: Appearance = Appearance(),
    ) {
        render(appearance)
        composeRule.onNodeWithTag("composer.translation.fixture").captureRoboImage("src/test/snapshots/$name")
    }

    private fun render(appearance: Appearance = Appearance()) {
        composeRule.setContent {
            ShotsTheme(
                darkTheme = appearance.dark,
                amoled = appearance.amoled,
                fontScale = appearance.scale,
                rtl = appearance.rtl,
            ) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Box(Modifier.width(360.dp).testTag("composer.translation.fixture")) {
                        ComposerTranslationBar(
                            targetLabel = "German",
                            outgoing = appearance.outgoing,
                            pending = appearance.pending,
                            failure = appearance.failure,
                            onChooseLanguage = { chosen += 1 },
                            onRetry = { retried += 1 },
                            onOpenEngine = { true },
                            editing = ComposerTranslationEditing(appearance.edited, appearance.outdated),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TRANSLATED = "Ich bin in zehn Minuten da, bring bitte den Schlüssel mit."
        const val CHANGED = "Bin in zehn Minuten da, bring bitte den Schlüssel mit!"
        val EDITED = Appearance(outgoing = CHANGED, edited = CHANGED)
        val OUTDATED = Appearance(outgoing = null, edited = CHANGED, outdated = true)
    }
}
