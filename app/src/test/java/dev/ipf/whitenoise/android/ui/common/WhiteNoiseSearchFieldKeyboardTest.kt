package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The shared search field hides the keyboard on its Search key, which Compose leaves without an action (#6199). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WhiteNoiseSearchFieldKeyboardTest {
    @get:Rule val composeRule = createComposeRule()

    private val keyboard = RecordingSearchKeyboard()

    /** The field that takes a string hides the keyboard and keeps its text and focus. */
    @Test fun searchKeyHidesTheKeyboardForAStringValue() {
        var query by mutableStateOf("bob")
        show { WhiteNoiseCompactSearchField(query, { query = it }, "Search", Modifier.testTag(FIELD)) }
        pressSearch()
        assertEquals(1, keyboard.hides)
        composeRule.onNodeWithTag(FIELD).assertTextContains("bob").assertIsFocused()
    }

    /** The field that takes a text state does the same. */
    @Test fun searchKeyHidesTheKeyboardForATextState() {
        val state = TextFieldState("bob")
        show { WhiteNoiseCompactSearchField(state, "Search", Modifier.testTag(FIELD)) }
        pressSearch()
        assertEquals(1, keyboard.hides)
        composeRule.onNodeWithTag(FIELD).assertTextContains("bob").assertIsFocused()
    }

    /** In-chat search steps through matches with the same key, so a caller's own action replaces the default. */
    @Test fun aCallersOwnSearchActionReplacesTheDefault() {
        var searches = 0
        show {
            WhiteNoiseCompactSearchField(
                value = "bob",
                onValueChange = {},
                placeholder = "Search",
                modifier = Modifier.testTag(FIELD),
                keyboardActions = KeyboardActions(onSearch = { searches++ }),
            )
        }
        pressSearch()
        assertEquals(1, searches)
        assertEquals(0, keyboard.hides)
    }

    /** Shows [content] with the recording keyboard. */
    private fun show(content: @Composable () -> Unit) {
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard, content = content)
        }
    }

    /** Focuses the field and presses the keyboard's action key. */
    private fun pressSearch() {
        composeRule.onNodeWithTag(FIELD).performClick()
        composeRule.onNodeWithTag(FIELD).performImeAction()
        composeRule.waitForIdle()
    }

    private companion object {
        const val FIELD = "search-field"
    }
}

/** Counts requests to hide the keyboard. */
internal class RecordingSearchKeyboard : SoftwareKeyboardController {
    var hides = 0
        private set

    /** Showing the keyboard is not under test. */
    override fun show() = Unit

    /** Records one request to hide. */
    override fun hide() {
        hides++
    }
}
