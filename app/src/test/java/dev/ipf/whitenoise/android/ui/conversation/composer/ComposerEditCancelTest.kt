package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Checks the first committed composition after the Edit chip disappears. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerEditCancelTest {
    @get:Rule val rule = createComposeRule()

    /** Capture the value during composition so a later restoration effect cannot hide a stale frame. */
    @Test
    fun firstCompositionWithoutTheEditChipShowsTheOriginalDraftAndSelection() {
        val draft = TextFieldValue("Unsent draft", TextRange(1, 4))
        val state = ComposerTextState(draft)
        var editingId by mutableStateOf<String?>("one")
        val restored = mutableListOf<TextFieldValue>()
        rule.setUiOtherContent {
            Surface {
                if (editingId == null) {
                    val value = state.valueState.value
                    SideEffect { restored.add(value) }
                }
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("Cancel must not send") },
                    textState = state,
                    editingMessageId = editingId,
                    editingInitialText = "Edited message",
                    onCancelEdit = { editingId = null },
                )
            }
        }
        rule.runOnIdle { assertEquals("Edited message", state.valueState.value.text) }
        rule.onNodeWithTag(COMPOSER_EDIT_CANCEL_TAG).performClick()
        rule.onNodeWithTag(COMPOSER_EDIT_CANCEL_TAG).assertDoesNotExist()
        rule.runOnIdle { assertEquals(draft, restored.first()) }
    }

    /** A delayed click on the previous chip must leave the new edit and its draft intact. */
    @Test
    fun staleCancelCannotDismissTheNextEdit() {
        val draft = TextFieldValue("Unsent draft")
        val state = ComposerTextState(draft)
        state.beginEdit("one", "First")
        state.beginEdit("two", "Second")
        state.cancelEdit("one") { error("The active edit changed") }
        assertEquals("two", state.editOwnerId)
        assertEquals("Second", state.valueState.value.text)
        assertEquals(draft, state.preEditState.value)
    }
}
