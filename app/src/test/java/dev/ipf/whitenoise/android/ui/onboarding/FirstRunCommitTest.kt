package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** First-run taps that create the account fire only on a deliberate commit, never on a draft. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunCommitTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun aTypedContactWaitsForGo() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                FirstRunFindPage(
                    resolve = { raw -> raw.takeIf { it == FRIEND } },
                    onBack = {},
                    onContact = { opened += it },
                    onSearchByName = {},
                )
            }
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)

        field.performTextInput(FRIEND)
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), opened)

        field.performImeAction()
        assertEquals(listOf(FRIEND), opened)
    }

    @Test
    fun anInvalidContactShowsAnErrorAndOpensNothing() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                FirstRunFindPage(resolve = { null }, onBack = {}, onContact = { opened += it }, onSearchByName = {})
            }
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)

        field.performTextInput("not a contact")
        field.performImeAction()

        composeRule.onNodeWithText("That isn’t a White Noise contact", substring = true).assertExists()
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun onlyANewNameCanBeSaved() {
        val saved = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                FirstRunChatsContent(
                    nickname = "Apricot Heron",
                    connecting = false,
                    failed = false,
                    suggestName = { "Cedar Wren" },
                    onRename = { saved += it },
                    onAction = {},
                )
            }
        }
        composeRule.onNodeWithTag("first_run.change_name").performClick()
        val name = composeRule.onNodeWithTag("first_run.name", useUnmergedTree = true)

        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        name.performImeAction()
        assertEquals(emptyList<String>(), saved)

        name.performTextReplacement("Cedar Wren")
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf("Cedar Wren"), saved)
    }

    private companion object {
        const val FRIEND = "npub1friend"
    }
}
