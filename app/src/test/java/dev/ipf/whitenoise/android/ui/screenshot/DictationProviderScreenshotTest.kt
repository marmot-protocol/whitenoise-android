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

    @Test
    @Config(fontScale = 2f)
    fun providerWindowAt200PercentFontAndRtlWrapsAndScrolls() {
        val choice = choice().copy(activity = ComponentName("example", "example.Window"))
        composeRule.setContent {
            ShotsTheme(darkTheme = true, rtl = true) {
                DictationProviderSheet(
                    listOf(ConversationDictationProvider("example", "Example", listOf(choice))),
                    choice,
                    {},
                    {},
                )
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Example"))
        assertAlignedWithTitle("Example", rtl = true, expectedFontScale = 2f)
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText("Opens provider window"))
        composeRule.onNodeWithText("Opens provider window", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Engine", useUnmergedTree = true).assertIsDisplayed()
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

    /** The loading message starts at the title’s right edge in RTL. */
    @Test fun loadingStatusAlignsWithTitleInRtl() = assertRtlStatus(null, "Finding speech providers…")

    /** The empty message starts at the title’s right edge in RTL. */
    @Test fun emptyStatusAlignsWithTitleInRtl() = assertRtlStatus(emptyList(), "No speech provider found.")

    /** The loading message stays aligned with the RTL title at 200% text size. */
    @Test
    @Config(fontScale = 2f)
    fun largeLoadingStatusAlignsWithTitleInRtl() = assertRtlStatus(null, "Finding speech providers…", 2f)

    /** The empty message stays aligned with the RTL title at 200% text size. */
    @Test
    @Config(fontScale = 2f)
    fun largeEmptyStatusAlignsWithTitleInRtl() = assertRtlStatus(emptyList(), "No speech provider found.", 2f)

    /** Scrolls the status into view in the RTL sheet before checking its position. */
    private fun assertRtlStatus(
        providers: List<ConversationDictationProvider>?,
        label: String,
        expectedFontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, rtl = true) {
                DictationProviderSheet(providers, null, {}, {})
            }
        }
        composeRule.onNodeWithTag("dictation_provider_choices").performScrollToNode(hasText(label, substring = true))
        assertAlignedWithTitle(label, rtl = true, expectedFontScale = expectedFontScale)
    }

    /** Checks the sheet’s font scale, direction and shared 24 dp inset for the title and label. */
    private fun assertAlignedWithTitle(
        label: String,
        rtl: Boolean = false,
        expectedFontScale: Float = 1f,
    ) {
        // The modal window can use a different font scale from the activity.
        val choices = composeRule.onNodeWithTag("dictation_provider_choices")
        val layout = choices.fetchSemanticsNode().layoutInfo
        assertEquals(expectedFontScale, layout.density.fontScale, 0f)
        assertEquals(if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, layout.layoutDirection)
        val sheet = choices.getUnclippedBoundsInRoot()
        val title = composeRule.onNodeWithText("Speech provider").assertIsDisplayed().getUnclippedBoundsInRoot()
        val target = composeRule.onNodeWithText(label, substring = true).assertIsDisplayed()
        val text = target.getUnclippedBoundsInRoot()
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
