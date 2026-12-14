package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemCut
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * A failed turn, an error or a clipped warning that carries a diagnostic opens to the whole text and offers Copy
 * details, which copies exactly that text with its line breaks. A failure with nothing to show offers neither. The
 * chat transcript and Agent activity draw these items with the same renderers exercised here.
 */
@Config(qualifiers = "w360dp-h1800dp-mdpi")
class AgentDiagnosticDisclosureCoverageTest : ShotsComposeV2Test() {
    @Test fun failedTurnWithLongOneLineDiagnosticOpensAndCopiesIt() {
        val turn = turn(LONG_LINE)
        assertTrue(agentTurnExpandable(turn))
        assertEquals(LONG_LINE, agentDiagnosticCopyText(turn))
    }

    @Test fun failedTurnWithMultilineDiagnosticCopiesEveryLine() {
        val turn = turn("\nFirst\n\n  Second\nThird\n")
        assertTrue(agentTurnExpandable(turn))
        assertEquals("First\n\n  Second\nThird", agentDiagnosticCopyText(turn))
    }

    @Test fun failedTurnWithoutDiagnosticHasNoDisclosureOrCopy() {
        val turn = turn("  \n ")
        assertFalse(agentTurnExpandable(turn))
        assertNull(agentDiagnosticCopyText(turn))
    }

    @Test fun unfailedTurnsNeverOpenOrCopy() {
        AgentItemState.entries.filter { it != AgentItemState.Failed }.forEach { state ->
            val turn = turn(LONG_LINE).copy(state = state)
            assertFalse("$state", agentTurnExpandable(turn))
            assertNull("$state", agentDiagnosticCopyText(turn))
        }
    }

    @Test fun oneLineWarningOpensOnlyOnceItsLineClips() {
        val long = notice(AgentNoticeKind.Warning, LONG_LINE)
        assertFalse(agentActivityExpandable(long))
        assertTrue(agentActivityExpandable(long, labelClipped = true))
        assertEquals(LONG_LINE, agentDiagnosticCopyText(long))
        // A clipped title with no text has nothing more to show.
        assertFalse(agentActivityExpandable(notice(AgentNoticeKind.Warning, " "), labelClipped = true))
    }

    @Test fun otherNoticesKeepTheirRules() {
        val retry = notice(AgentNoticeKind.Retry, LONG_LINE)
        assertFalse(agentActivityExpandable(retry, labelClipped = true))
        assertNull(agentDiagnosticCopyText(retry))
        assertTrue(agentActivityExpandable(notice(AgentNoticeKind.Retry, "One\nTwo")))
    }

    @Test fun errorWithCodeAndRetryOpensAndCopiesOnlyItsText() {
        val error = error("Rate limited\nTry again later", AgentItemBody.Error(429L, "req-1", willRetry = true))
        assertTrue(agentActivityExpandable(error))
        assertEquals("Rate limited\nTry again later", agentDiagnosticCopyText(error))
    }

    @Test fun errorWithOnlyACodeOpensButHasNothingToCopy() {
        val error = error("", AgentItemBody.Error(500L, null, willRetry = null))
        assertTrue(agentActivityExpandable(error))
        assertNull(agentDiagnosticCopyText(error))
    }

    /** In the shared turn renderer the label and the diagnostic each show once, and Copy takes only the text. */
    @Test fun failedTurnLineOpensAndCopiesTheWholeDiagnostic() {
        val text = "$LONG_LINE\nNo earlier context was kept."
        val failed = turn(text).copy(cuts = listOf(AgentItemCut("text", 90_000)))
        show { AgentTurnLine(failed, actions(), startedByName = "Alice") }
        composeRule.onNodeWithText("Didn't finish · $LONG_LINE").assertExists()
        composeRule.onNode(collapsed).performClick()
        composeRule.onNode(expanded).assertExists()
        composeRule.onNodeWithText("Didn't finish").assertExists()
        composeRule.onAllNodesWithText(LONG_LINE, substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("shortened", substring = true).assertCountEquals(1)
        composeRule.onNodeWithText("Copy details").performClick()
        assertEquals(text, clip())
    }

    @Test fun failedTurnWithoutDiagnosticShowsNoDisclosure() {
        show { AgentTurnLine(turn(""), actions()) }
        composeRule.onNodeWithText("Didn't finish").assertExists()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(0)
        composeRule.onNodeWithText("Copy details").assertDoesNotExist()
    }

    /** A long warning paragraph clipped at phone width gains the disclosure and copies in full. */
    @Test fun clippedWarningLineOpensAndCopies() {
        show {
            AgentActivityLine(notice(AgentNoticeKind.Warning, LONG_LINE))
            AgentActivityLine(notice(AgentNoticeKind.Warning, "Rate near limit").copy(rowId = "short"))
        }
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
        composeRule.onNode(collapsed).performClick()
        composeRule.onNodeWithText("Copy details").performClick()
        assertEquals(LONG_LINE, clip())
    }

    private fun show(content: @Composable () -> Unit) {
        composeRule.setContent { ShotsTheme { Column(Modifier.width(360.dp)) { content() } } }
    }

    private fun clip(): String? {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        return clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private val collapsed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")
    private val expanded = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")

    private fun actions() = AgentItemActions("Codex", enabled = false, onSend = {})

    private fun turn(text: String) =
        item(AgentItemBody.Turn(9_000L, startedBy = "user"), AgentItemState.Failed, text = text, title = "Turn")

    private fun notice(
        kind: AgentNoticeKind,
        text: String,
    ) = item(AgentItemBody.Notice(kind, null, null), text = text)

    private fun error(
        text: String,
        body: AgentItemBody.Error,
    ) = item(body, AgentItemState.Failed, text = text, title = "Failed")

    private fun item(
        body: AgentItemBody,
        state: AgentItemState = AgentItemState.Done,
        text: String = "",
        title: String = "",
    ) = AgentItem(
        rowId = "r",
        agentPubkeyHex = "aa",
        version = 1,
        state = state,
        title = title,
        text = text,
        itemId = "i",
        session = "s",
        turn = "t",
        body = body,
    )

    private companion object {
        const val LONG_LINE = "Session recovery failed: the saved session could not be resumed after the host restarted"
    }
}
