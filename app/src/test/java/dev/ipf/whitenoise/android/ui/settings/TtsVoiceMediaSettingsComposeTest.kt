package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelectable
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.TtsEngineChoice
import dev.ipf.whitenoise.android.audio.tts.TtsEngineInfo
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceKey
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceOption
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceUnavailableReason
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.SpeechChoice
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceDialog
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceEditor
import dev.ipf.whitenoise.android.ui.common.SpeechChoicePage
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import android.graphics.Color as AndroidColor

/** Read aloud's speech preferences: the media-mix switch and the voice picker's availability semantics. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en")
class TtsVoiceMediaSettingsComposeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** The switch states the active-media constraint beside its title, and the row toggles. */
    @Test fun mediaMixSwitchExplainsItsConstraintAndToggles() {
        var changed: Boolean? = null
        composeRule.setUiOtherContent {
            SettingsGroup {
                row("media_mix") { context ->
                    SettingsSwitch(
                        context = context,
                        title = app.getString(R.string.tts_media_mix_title),
                        checked = false,
                        onCheckedChange = { changed = it },
                        subtitle = app.getString(R.string.tts_media_mix_subtitle),
                        leading = { SettingsLeadingIcon(R.drawable.ic_volume_up) },
                    )
                }
            }
        }
        composeRule.onNodeWithText(app.getString(R.string.tts_media_mix_subtitle)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.tts_media_mix_title)).assertIsOff().performClick()
        composeRule.runOnIdle { assertEquals(true, changed) }
    }

    /** The persisted enabled state reaches switch semantics. */
    @Test fun mediaMixSwitchReportsTheEnabledState() {
        composeRule.setUiOtherContent {
            SettingsGroup {
                row("media_mix") { context ->
                    SettingsSwitch(
                        context = context,
                        title = app.getString(R.string.tts_media_mix_title),
                        checked = true,
                        onCheckedChange = {},
                        subtitle = app.getString(R.string.tts_media_mix_subtitle),
                        leading = { SettingsLeadingIcon(R.drawable.ic_volume_up) },
                    )
                }
            }
        }
        composeRule.onNodeWithText(app.getString(R.string.tts_media_mix_title)).assertIsOn()
    }

    /** Tapping an available voice on the catalog page applies it once, after the page has closed back to its opener. */
    @Test fun availableVoiceAppliesAndClosesThePage() {
        var applied = 0
        val voice =
            TtsVoiceOption(
                key = TtsVoiceKey("engine.a", "Local voice", "en-US"),
                label = "Local voice",
                localeTag = "en-US",
                unavailableReason = null,
            )
        var open by mutableStateOf(true)
        composeRule.setUiOtherContent {
            if (open) {
                SpeechChoicePage(
                    title = app.getString(R.string.tts_voice_title),
                    choices =
                        listOf(
                            speechVoiceChoice(voice, Locale.US, selected = false) {
                                applied++
                                open = false
                            },
                        ),
                    onDismiss = { open = false },
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(PAGE_MOTION_MS)
        composeRule.onNodeWithText("Local voice").assertIsSelectable().performClick()
        composeRule.mainClock.advanceTimeBy(PAGE_MOTION_MS)
        composeRule.runOnIdle { assertEquals(1, applied) }
        composeRule.onNodeWithText("Local voice").assertDoesNotExist()
    }

    /**
     * A keep-open row such as Speech rate's Custom swaps the rows for its editor inside the same dialog (#4094):
     * the editor's Back and system Back both return to the rows, still scrolled to Custom, and nothing closes or
     * applies.
     */
    @Test fun keepOpenRowShowsItsEditorInPlaceAndBackReturnsToTheRows() {
        var editing by mutableStateOf(false)
        var dismissed = 0
        composeRule.setUiOtherContent {
            SpeechChoiceDialog(
                title = "Speech rate",
                choices =
                    List(12) { SpeechChoice("Rate $it", selected = false) {} } +
                        SpeechChoice("Custom", selected = false, keepOpen = true) { editing = true },
                onDismiss = { dismissed++ },
                editor =
                    if (editing) {
                        SpeechChoiceEditor(
                            title = "Custom rate",
                            onBack = { editing = false },
                            content = { Text("rate field", Modifier.testTag("speech.custom_rate")) },
                            confirm = {},
                        )
                    } else {
                        null
                    },
            )
        }
        composeRule.onNodeWithText("Custom").performScrollTo().performClick()
        composeRule.onNodeWithTag("speech.custom_rate").assertExists()
        composeRule.onNodeWithTag("speech.editor.back").performClick()
        composeRule.onNodeWithTag("speech.custom_rate").assertDoesNotExist()
        composeRule.onNodeWithText("Custom").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("speech.custom_rate").assertExists()
        Espresso.pressBack()
        composeRule.onNodeWithTag("speech.custom_rate").assertDoesNotExist()
        composeRule.onNodeWithText("Custom").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, dismissed) }
    }

    /** A selected choice below the fold opens scrolled into view, so a saved 3× or custom rate is visible (#4347). */
    @Test fun selectedChoiceBelowTheFoldOpensInView() {
        setRateRows(selectedIndex = 12)
        composeRule.onNodeWithText("Rate 12").assertIsDisplayed()
        composeRule.onNodeWithText("Rate 0").assertIsNotDisplayed()
    }

    @Test fun selectedChoiceInViewLeavesTheListAtTheTop() {
        setRateRows(selectedIndex = 1)
        composeRule.onNodeWithText("Rate 0").assertIsDisplayed()
        composeRule.onNodeWithText("Rate 1").assertIsDisplayed()
    }

    /** Shows a speech dialog of fourteen rows, more than its height holds, with [selectedIndex] selected. */
    private fun setRateRows(selectedIndex: Int) {
        composeRule.setUiOtherContent {
            SpeechChoiceDialog(
                title = "Speech rate",
                choices = List(14) { SpeechChoice("Rate $it", selected = it == selectedIndex) {} },
                onDismiss = {},
            )
        }
        composeRule.waitForIdle()
    }

    /**
     * With no engine chosen in White Noise, no engine is attached, so no row is selected; Android's default engine
     * still says "System default" (#4348).
     */
    @Test fun unchosenEngineLeavesEveryRowUnselected() {
        setEngineRows(resolvedPackage = null)
        val unknown = app.getString(R.string.tts_settings_engine_unknown)
        composeRule.onNodeWithText("Vendor speech").assertIsNotSelected()
        composeRule.onNodeWithText("Speech Services").assertIsNotSelected()
        composeRule
            .onNodeWithText(app.getString(R.string.tts_settings_engine_system_default, unknown))
            .assertIsDisplayed()
    }

    /** A chosen engine is the only selected row, and the default engine keeps its "System default" label. */
    @Test fun chosenEngineIsTheOnlySelectedRow() {
        setEngineRows(resolvedPackage = LOCAL_ENGINE)
        val unknown = app.getString(R.string.tts_settings_engine_unknown)
        composeRule.onNodeWithText("Speech Services").assertIsSelected()
        composeRule.onNodeWithText("Vendor speech").assertIsNotSelected()
        composeRule
            .onNodeWithText(app.getString(R.string.tts_settings_engine_system_default, unknown))
            .assertIsDisplayed()
    }

    /** Read aloud asks for an engine only when engines are installed and none resolves. */
    @Test fun engineChoiceIsNeededOnlyWhenNoneResolves() {
        val choice =
            TtsEngineChoice(VENDOR_ENGINE, listOf(TtsEngineInfo(VENDOR_ENGINE, "Vendor speech", EngineTrust.Unknown)))
        assertTrue(needsSpeechEngineChoice(choice, resolvedPackage = null))
        assertFalse(needsSpeechEngineChoice(choice, resolvedPackage = VENDOR_ENGINE))
        assertFalse(needsSpeechEngineChoice(TtsEngineChoice(null, emptyList()), resolvedPackage = null))
    }

    /** Shows the Engine dialog for a vendor default engine and an on-device one, resolved to [resolvedPackage]. */
    private fun setEngineRows(resolvedPackage: String?) {
        val choice =
            TtsEngineChoice(
                defaultPackage = VENDOR_ENGINE,
                engines =
                    listOf(
                        TtsEngineInfo(LOCAL_ENGINE, "Speech Services", EngineTrust.Local),
                        TtsEngineInfo(VENDOR_ENGINE, "Vendor speech", EngineTrust.Unknown),
                    ),
            )
        composeRule.setUiOtherContent {
            SpeechChoiceDialog(
                title = app.getString(R.string.tts_settings_engine_title),
                choices = speechEngineChoices(choice, resolvedPackage) {},
                onDismiss = {},
            )
        }
        composeRule.waitForIdle()
    }

    /** A network-only voice announces its locale and reason and stays unselectable. */
    @Test fun unavailableVoiceNamesLocaleAndReasonAndCannotBeActivated() {
        var clicked = false
        val voice =
            TtsVoiceOption(
                key = TtsVoiceKey("engine.a", "Cloud voice", "en-GB"),
                label = "Cloud voice",
                localeTag = "en-GB",
                unavailableReason = TtsVoiceUnavailableReason.RequiresNetwork,
            )
        composeRule.setUiOtherContent {
            SpeechChoicePage(
                title = app.getString(R.string.tts_voice_title),
                choices = listOf(speechVoiceChoice(voice, Locale.US, selected = false) { clicked = true }),
                onDismiss = {},
            )
        }
        val node = composeRule.onNodeWithText("Cloud voice")
        node.assertIsNotEnabled()
        val description =
            node
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.joinToString()
        assertEquals(
            "Cloud voice. English (United Kingdom). " + app.getString(R.string.tts_voice_requires_network),
            description,
        )
        node.performClick()
        composeRule.runOnIdle { assertFalse(clicked) }
    }

    /** A long speech list stays gated until rows place so the dialog opens directly at its capped height. */
    @Test fun speechChoiceDialogGatesPresentationUntilRowsPlaceAtCappedHeight() {
        val choices =
            (1..16).map { index ->
                SpeechChoice(
                    title = "Voice $index",
                    subtitle = "Locale $index",
                    selected = index == 1,
                    enabled = true,
                    onClick = {},
                )
            }
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setUiOtherContent {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    SpeechChoiceDialog(
                        title = app.getString(R.string.tts_voice_title),
                        choices = choices,
                        onDismiss = {},
                    )
                }
            }
            var firstVisibleHeight: Dp? = null
            repeat(12) {
                composeRule.mainClock.advanceTimeByFrame()
                if (firstVisibleHeight == null &&
                    hasDrawnPixels(composeRule.onNode(isDialog()).captureToImage().asAndroidBitmap())
                ) {
                    firstVisibleHeight =
                        composeRule
                            .onNodeWithTag("speech.choice.list", useUnmergedTree = true)
                            .getUnclippedBoundsInRoot()
                            .height
                }
            }
            composeRule.mainClock.advanceTimeBy(400)
            composeRule.waitForIdle()
            val settledHeight =
                composeRule
                    .onNodeWithTag("speech.choice.list", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .height
            val observed = checkNotNull(firstVisibleHeight) { "SpeechChoiceDialog never drew visible pixels" }
            assertEquals("First visible dialog frame must already use capped height", settledHeight, observed)
            assertTrue("Long list height must stay capped under 400dp (got $settledHeight)", settledHeight <= 400.dp)
            composeRule.onNodeWithText("Voice 1").assertIsDisplayed()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun hasDrawnPixels(bitmap: Bitmap): Boolean {
        for (y in 0 until bitmap.height step 2) {
            for (x in 0 until bitmap.width step 2) {
                if (AndroidColor.alpha(bitmap.getPixel(x, y)) > 0) return true
            }
        }
        return false
    }
}

/** Longer than the page entrance or exit motion. */
private const val PAGE_MOTION_MS = 1_000L

/** An on-device engine package. */
private const val LOCAL_ENGINE = "com.google.android.tts"

/** A vendor engine package the app does not classify as on-device. */
private const val VENDOR_ENGINE = "com.example.vendor.tts"
