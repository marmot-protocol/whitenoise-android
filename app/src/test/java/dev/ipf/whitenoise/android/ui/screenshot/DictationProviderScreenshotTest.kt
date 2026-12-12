package dev.ipf.whitenoise.android.ui.screenshot

import android.content.ComponentName
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.ConversationDictationCallerAudioRequirement
import dev.ipf.whitenoise.android.audio.ConversationDictationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice
import dev.ipf.whitenoise.android.ui.settings.DictationProviderSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class DictationProviderScreenshotTest : ShotsComposeTest() {
    @Test fun providerChoicesHaveTruthfulLabelsAndSelectionSemantics() {
        var selected: ConversationDictationProviderChoice? = null
        val choice = choice()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                DictationProviderSheet(
                    listOf(ConversationDictationProvider("example", "Example", listOf(choice))),
                    choice,
                    { selected = it },
                    {},
                )
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Engine"))
        assertAlignedWithTitle("Example")
        composeRule.onNodeWithText("Engine").assertIsSelected()
        composeRule.onNodeWithText("In-app support not verified").assertIsDisplayed()
        composeRule.onNodeWithText("Works inside White Noise").assertDoesNotExist()
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_unknown_light.png")
        composeRule.onNodeWithText("Engine").performClick()
        composeRule.runOnIdle { assertEquals(choice, selected) }
    }

    @Test fun providerWindowAt200PercentFontAndRtlWrapsAndScrolls() {
        val choice = choice().copy(activity = ComponentName("example", "example.Window"))
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl) {
                DictationProviderSheet(
                    listOf(ConversationDictationProvider("example", "Example", listOf(choice))),
                    choice,
                    {},
                    {},
                )
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Opens provider window"))
        composeRule.onNodeWithText("Opens provider window").assertIsDisplayed()
        assertAlignedWithTitle("Example", rtl = true)
        val choices = composeRule.onNodeWithTag("dictation_provider_choices").getUnclippedBoundsInRoot()
        val engine = composeRule.onNodeWithText("Engine").assertIsSelected().getUnclippedBoundsInRoot()
        assertTrue(
            "The selected choice stays inside both sheet edges",
            engine.left > choices.left && engine.right < choices.right,
        )
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_window_large_rtl_dark.png")
    }

    @Test fun emptyProviderListShowsSetupWithoutCompatibilityClaim() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { DictationProviderSheet(emptyList(), null, {}, {}) }
        }
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .performScrollToNode(hasText("No speech provider found.", substring = true))
        composeRule.onNodeWithText("No speech provider found.", substring = true).assertIsDisplayed()
        assertAlignedWithTitle("No speech provider found.")
        composeRule.onNodeWithText("Works inside White Noise").assertDoesNotExist()
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_empty_light.png")
    }

    @Test fun loadingProviderListDoesNotPrematurelyClaimNoProvider() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { DictationProviderSheet(null, null, {}, {}) }
        }
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .performScrollToNode(hasText("Finding speech providers…"))
        composeRule.onNodeWithText("Finding speech providers…").assertIsDisplayed()
        assertAlignedWithTitle("Finding speech providers…")
        composeRule.onNodeWithText("No speech provider found.", substring = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_loading_light.png")
    }

    @Test fun verifiedCallerAudioServiceIsDistinct() {
        val supported = choice().copy(callerAudio = ConversationDictationCallerAudioRequirement.Supported)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                DictationProviderSheet(
                    listOf(ConversationDictationProvider("example", "Example", listOf(supported))),
                    null,
                    {},
                    {},
                )
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Works inside White Noise"))
        composeRule.onNodeWithText("Works inside White Noise").assertIsDisplayed()
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_verified_light.png")
    }

    @Test fun keyboardOnlyProviderIsDistinct() {
        val keyboard =
            ConversationDictationProviderChoice(
                "keyboard",
                1,
                "Keyboard",
                "Voice typing",
                keyboard = ComponentName("keyboard", "keyboard.Ime"),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                DictationProviderSheet(
                    listOf(ConversationDictationProvider("keyboard", "Keyboard", listOf(keyboard))),
                    null,
                    {},
                    {},
                )
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Keyboard only"))
        composeRule.onNodeWithText("Keyboard only").assertIsDisplayed()
        composeRule
            .onNodeWithTag("dictation_provider_choices")
            .captureRoboImage("src/test/snapshots/dictation_provider_capabilities_light.png")
    }

    @Test fun loadingStatusAlignsWithTitleInRtl() = assertRtlStatus(null, "Finding speech providers…")

    @Test fun emptyStatusAlignsWithTitleInRtl() = assertRtlStatus(emptyList(), "No speech provider found.")

    private fun assertRtlStatus(
        providers: List<ConversationDictationProvider>?,
        label: String,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl) {
                DictationProviderSheet(providers, null, {}, {})
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText(label, substring = true))
        assertAlignedWithTitle(label, rtl = true)
    }

    private fun assertAlignedWithTitle(
        label: String,
        rtl: Boolean = false,
    ) {
        val sheet = composeRule.onNodeWithTag("dictation_provider_choices").getUnclippedBoundsInRoot()
        val title = composeRule.onNodeWithText("Speech provider").getUnclippedBoundsInRoot()
        val text = composeRule.onNodeWithText(label, substring = true).getUnclippedBoundsInRoot()
        assertEquals("Title inset", 24.dp, if (rtl) sheet.right - title.right else title.left - sheet.left)
        assertEquals("Start edge of $label", if (rtl) title.right else title.left, if (rtl) text.right else text.left)
    }

    private fun choice() =
        ConversationDictationProviderChoice(
            "example",
            1,
            "Example",
            "Engine",
            service = ComponentName("example", "example.Engine"),
        )
}
