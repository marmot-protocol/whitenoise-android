package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSetupDestinationFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Verifies the relay choice, accessibility state and explicit save boundary. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SetupDirectoryTest : ShotsComposeTest() {
    private val destinations =
        listOf(
            AccountSetupDestinationFfi("wss://relay.example", true, true, true),
            AccountSetupDestinationFfi("wss://extra.example/path?secret=value", false, false, true),
        )

    /** A shared relay stays under account relays and the additional directory contains only a host. */
    @Test fun ordinary() = preview("setup_directory_light", false)

    /** Check long lines, the checked switch and mirrored layout on a narrow phone. */
    @Test fun limited() = preview("setup_directory_limited_rtl_amoled", true)

    /** Exercise the actual switch and verify both groups remain readable at phone width. */
    private fun preview(
        name: String,
        limited: Boolean,
    ) {
        val choice = mutableStateOf(limited)
        composeRule.setContent {
            ShotsTheme(darkTheme = limited, amoled = limited, rtl = limited, fontScale = if (limited) 1.4f else 1f) {
                Surface { DirectoryChoices(choice.value, destinations) { choice.value = it } }
            }
        }
        val toggle = composeRule.onNodeWithText("Selected relays only")
        if (limited) toggle.assertIsOn() else toggle.assertIsOff()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        toggle.performClick()
        assertEquals(!limited, choice.value)
        composeRule.onNodeWithText("relay.example").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("extra.example").performScrollTo().assertIsDisplayed()
    }

    /** Reconnection pauses submission without losing the pending edit or closing the dialog. */
    @Test fun retryKeepsDialogAndDraft() {
        val busy = mutableStateOf(false)
        val saves = mutableListOf<Boolean>()
        composeRule.setContent {
            ShotsTheme {
                DirectoryAction(false, !busy.value, { destinations }) { saves.add(it) }
            }
        }
        composeRule.onNodeWithTag("setup-directory").performClick()
        val toggle = composeRule.onNodeWithText("Selected relays only")
        toggle.performClick()
        composeRule.runOnIdle { busy.value = true }
        toggle.assertIsOn()
        val save = composeRule.onNodeWithText("Save")
        save.assertIsNotEnabled()
        assertEquals(emptyList<Boolean>(), saves)
        composeRule.runOnIdle { busy.value = false }
        save.performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(true), saves)
    }

    /** If retry won the race with the tap, keep the draft and allow an explicit second save. */
    @Test fun declinedSaveKeepsDraft() {
        var attempts = 0
        composeRule.setContent {
            ShotsTheme {
                DirectoryAction(false, true, { destinations }) { it && ++attempts > 1 }
            }
        }
        composeRule.onNodeWithTag("setup-directory").performClick()
        val toggle = composeRule.onNodeWithText("Selected relays only")
        toggle.performClick()
        val save = composeRule.onNodeWithText("Save")
        save.performClick()
        toggle.assertIsOn()
        save.performClick()
        composeRule.waitForIdle()
        assertEquals(2, attempts)
        save.assertDoesNotExist()
    }

    /** Failed previews cannot commit a change. Cancelling discards the draft, including after Retry. */
    @Test fun retryCancelAndSave() {
        var attempts = 0
        val saves = mutableListOf<Boolean>()
        composeRule.setContent {
            ShotsTheme {
                DirectoryAction(false, true, {
                    check(++attempts > 1)
                    destinations
                }) { saves.add(it) }
            }
        }
        val open = composeRule.onNodeWithTag("setup-directory")
        open.performClick()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithText("Retry loading setup relays").performClick()
        val toggle = composeRule.onNodeWithText("Selected relays only")
        toggle.assertIsOff().performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<Boolean>(), saves)
        open.performClick()
        toggle.assertIsOff().performClick()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(true), saves)
    }
}
