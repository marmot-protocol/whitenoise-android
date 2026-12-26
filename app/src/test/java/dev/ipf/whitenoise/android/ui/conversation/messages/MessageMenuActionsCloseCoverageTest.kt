package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.mdDoc
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every action of the message menu closes the menu. While the chat counts it as open, the bubble keeps drawing the
 * still picture made for it and ignores a new long-press, so an action that forgets to close it freezes the message.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w400dp-h2400dp-mdpi")
class MessageMenuActionsCloseCoverageTest(
    action: String,
) : MessageMenuTestHost() {
    /** Null is Delete, which has no kind of its own. */
    private val kind = MessageActionKind.entries.singleOrNull { it.name == action }

    /** Choosing the action from the real menu closes it. Forward does so once its picker is dismissed. */
    @Test
    fun choosingItClosesTheMenu() {
        val item = messageOffering(kind)
        showBubble(item)
        if (kind == MessageActionKind.Transcribe) finishRecognition(item, recording = 0, transcript("Bonjour"))
        composeRule.runOnIdle { menuOpen = true }
        composeRule.awaitMessageMenu(item.record.messageIdHex)

        choose(kind, delete = context.getString(R.string.delete))
        if (kind == MessageActionKind.Forward) dismissForwardPicker()

        composeRule.runOnIdle { assertFalse("the menu still counts as open", menuOpen) }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
    }

    /** Forward keeps the menu under its full-screen picker, which closes both. */
    private fun dismissForwardPicker() {
        composeRule.runOnIdle { assertTrue("the menu stays under the picker", menuOpen) }
        composeRule.onNode(hasContentDescription("Close") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
    }

    /**
     * A message whose menu offers [kind]. A new action is tried on a plain received message, and fails there until this
     * returns a message that offers it.
     */
    private fun messageOffering(kind: MessageActionKind?): TimelineMessage =
        when (kind) {
            MessageActionKind.Edit -> textTimelineMessage(index = 1, body = BODY, mine = true)
            MessageActionKind.Save, MessageActionKind.Transcribe -> voiceNote()
            MessageActionKind.ShowLess -> textTimelineMessage(index = 1, body = "Line\n".repeat(90))
            MessageActionKind.SpeakCodeLiterally -> codeMessage()
            else -> textTimelineMessage(index = 1, body = BODY)
        }

    /** A received message that is one block of code. */
    private fun codeMessage(): TimelineMessage {
        val item = textTimelineMessage(index = 1, body = "```kotlin\nval x = 1\n```")
        val code = mdDoc(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kotlin", "val x = 1"))
        return item.copy(
            record = item.record.copy(contentTokens = code),
            projected = item.projected?.copy(contentTokens = code),
        )
    }

    companion object {
        private const val BODY = "Bonjour tout le monde"

        /** Every action of the menu by name, so a new one is covered without a change here. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun actions(): List<Array<Any>> = (MessageActionKind.entries.map { it.name } + "Delete").map { arrayOf(it) }
    }
}
