package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Drives the poll composer as a person would: a refused key leaves the draft open for correction. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class PollPrivateKeyRefusalUiTest {
    @get:Rule val composeRule = createComposeRule()

    /** A key typed into an option keeps the poll open with its text; removing the key lets the same poll go. */
    @Test
    fun keyInAnOptionKeepsTheDraftOpenUntilItIsRemoved() {
        val key = "nsec1" + "q".repeat(58)
        val submitted = mutableListOf<Pair<String, List<String>>>()
        var dismissed = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                PollCreateDialog(
                    onDismiss = { dismissed = true },
                    onSubmit = { question, options, _, _, _ -> submitted += question to options },
                )
            }
        }
        composeRule.onNodeWithText("Question").performTextInput("Where to?")
        composeRule.onNodeWithText("Option 1").performTextInput("Library")
        composeRule.onNodeWithText("Option 2").performTextInput(key)
        composeRule.onNodeWithText("Post poll").performClick()

        composeRule.onNodeWithText(BLOCKED).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Where to?").assertExists()
        composeRule.onNodeWithText("Library").assertExists()
        assertEquals(emptyList<Pair<String, List<String>>>(), submitted)
        assertFalse(dismissed)

        composeRule.onNodeWithText(key).performTextReplacement("Cafe")
        composeRule.onNodeWithText(BLOCKED).assertDoesNotExist()
        composeRule.onNodeWithText("Post poll").performClick()
        composeRule.runOnIdle { assertEquals(listOf("Where to?" to listOf("Library", "Cafe")), submitted) }
    }

    private companion object {
        const val BLOCKED = "Not sent. Remove the private key and try again."
    }
}
