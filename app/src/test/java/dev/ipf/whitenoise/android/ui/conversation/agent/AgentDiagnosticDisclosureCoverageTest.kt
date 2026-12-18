package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemCut
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationMotionEnabled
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
    /** A failed turn whose diagnostic is one long line opens in the shared renderer and copies that line whole. */
    @Test fun failedTurnWithLongOneLineDiagnosticOpensAndCopiesIt() {
        val turn = turn(LONG_LINE)
        assertTrue(agentTurnExpandable(turn))
        assertEquals(LONG_LINE, agentDiagnosticCopyText(turn))
        show { AgentTurnLine(turn, actions()) }
        composeRule.onNode(collapsed).performClick()
        composeRule.onNode(expanded).assertExists()
        composeRule.onNodeWithText("Copy details").performClick()
        assertEquals(LONG_LINE, clip())
    }

    /** Copy keeps a multi-line diagnostic's inner blank lines and indentation and drops only the outer whitespace. */
    @Test fun failedTurnWithMultilineDiagnosticCopiesEveryLine() {
        val turn = turn("\nFirst\n\n  Second\nThird\n")
        assertTrue(agentTurnExpandable(turn))
        assertEquals("First\n\n  Second\nThird", agentDiagnosticCopyText(turn))
    }

    /** A failure whose text is blank has nothing to open or copy. */
    @Test fun failedTurnWithoutDiagnosticHasNoDisclosureOrCopy() {
        val turn = turn("  \n ")
        assertFalse(agentTurnExpandable(turn))
        assertNull(agentDiagnosticCopyText(turn))
    }

    /** Working, finished and stopped turns never gain the disclosure or Copy details, whatever their text. */
    @Test fun unfailedTurnsNeverOpenOrCopy() {
        AgentItemState.entries.filter { it != AgentItemState.Failed }.forEach { state ->
            val turn = turn(LONG_LINE).copy(state = state)
            assertFalse("$state", agentTurnExpandable(turn))
            assertNull("$state", agentDiagnosticCopyText(turn))
        }
    }

    /** A one-line warning opens only once its label clips, and a clipped warning with no text stays closed. */
    @Test fun oneLineWarningOpensOnlyOnceItsLineClips() {
        val long = notice(AgentNoticeKind.Warning, LONG_LINE)
        assertFalse(agentActivityExpandable(long))
        assertTrue(agentActivityExpandable(long, labelClipped = true))
        assertEquals(LONG_LINE, agentDiagnosticCopyText(long))
        // A clipped title with no text has nothing more to show.
        assertFalse(agentActivityExpandable(notice(AgentNoticeKind.Warning, " "), labelClipped = true))
    }

    /** Clipping does not open other notice kinds, which keep their multi-line rule and offer no copy. */
    @Test fun otherNoticesKeepTheirRules() {
        val retry = notice(AgentNoticeKind.Retry, LONG_LINE)
        assertFalse(agentActivityExpandable(retry, labelClipped = true))
        assertNull(agentDiagnosticCopyText(retry))
        assertTrue(agentActivityExpandable(notice(AgentNoticeKind.Retry, "One\nTwo")))
    }

    /**
     * An opened error shows its code, retry state and request once, reads its text once, and Copy details takes only
     * the error text. An untitled one reads Error.
     */
    @Test fun errorWithCodeAndRetryOpensAndCopiesOnlyItsText() {
        val text = "Rate limited\nTry again later"
        val error = error(text, AgentItemBody.Error(429L, "req-1", willRetry = true))
        assertTrue(agentActivityExpandable(error))
        assertEquals(text, agentDiagnosticCopyText(error))
        show {
            AgentActivityLine(error)
            val untitled = error(LONG_LINE, AgentItemBody.Error(500L, null, willRetry = false))
            AgentActivityLine(untitled.copy(rowId = "u", title = ""))
        }
        composeRule.onAllNodes(collapsed).onFirst().performClick()
        composeRule.onAllNodes(collapsed).onFirst().performClick()
        // Open, each error reads its text once in the merged tree TalkBack reads, without a preview above it.
        composeRule.onAllNodesWithText("Rate limited", substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithText(LONG_LINE, substring = true).assertCountEquals(1)
        // The untitled error's line names its kind instead.
        composeRule.onNodeWithText("Error").assertExists()
        composeRule.onNodeWithText("429").assertExists()
        composeRule.onNodeWithText("Retrying…").assertExists()
        composeRule.onNodeWithText("Request req-1").assertExists()
        composeRule.onAllNodesWithText("Copy details").onFirst().performClick()
        assertEquals(text, clip())
    }

    /** An error with only a code still opens to show it but offers nothing to copy. */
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

    /** A failed turn restores its preview only after the full text leaves, even on a quick reversal. */
    @Test fun failedTurnDoesNotRepeatItsFirstLineWhileClosing() {
        checkClosingDiagnostic { AgentTurnLine(turn(it), actions()) }
    }

    /** Activity errors use the same preview timing as failed turns. */
    @Test fun errorDoesNotRepeatItsFirstLineWhileClosing() {
        checkClosingDiagnostic { AgentActivityLine(error(it, AgentItemBody.Error(500L, null, false))) }
    }

    /** The unmerged tree includes the departing text even after its actions are hidden from accessibility. */
    private fun checkClosingDiagnostic(content: @Composable (String) -> Unit) {
        val firstLine = "Trail map unavailable"
        show {
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                content("$firstLine\nTry another route.")
            }
        }
        val occurrences = composeRule.onAllNodesWithText(firstLine, substring = true, useUnmergedTree = true)
        val copy = composeRule.onNodeWithText("Copy details", useUnmergedTree = true)
        composeRule.onNode(collapsed).performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNode(expanded).performClick()
            composeRule.mainClock.advanceTimeBy(64)
            copy.assertExists()
            occurrences.assertCountEquals(1)
            composeRule.onNode(collapsed).performClick()
            composeRule.mainClock.advanceTimeBy(64)
            occurrences.assertCountEquals(1)
            composeRule.onNode(expanded).performClick()
            composeRule.mainClock.advanceTimeBy(640)
            copy.assertDoesNotExist()
            occurrences.assertCountEquals(1)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** A rendered failure with no diagnostic has no click action and no Copy details. */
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
        composeRule.onNode(expanded).assertExists()
        // The open warning reads in full once in the merged tree TalkBack reads, without its clipped preview above it.
        composeRule.onAllNodesWithText(LONG_LINE, substring = true).assertCountEquals(1)
        // The untitled warning's line names its kind instead.
        composeRule.onNodeWithText("Warning").assertExists()
        composeRule.onNodeWithText("Copy details").performClick()
        assertEquals(LONG_LINE, clip())
        composeRule.onNode(expanded).performClick()
        composeRule.onNode(collapsed).assertExists()
    }

    /** A clipped warning with its own title keeps that title when open and reads its text once. */
    @Test fun clippedTitledWarningKeepsItsTitleAndReadsItsTextOnce() {
        show { AgentActivityLine(notice(AgentNoticeKind.Warning, LONG_LINE).copy(title = "Session recovery")) }
        composeRule.onNode(collapsed).performClick()
        composeRule.onAllNodesWithText(LONG_LINE, substring = true).assertCountEquals(1)
        composeRule.onNodeWithText("Session recovery").assertExists()
        composeRule.onNodeWithText("Copy details").performClick()
        assertEquals(LONG_LINE, clip())
    }

    /** Renders [content] in the app theme at phone width. */
    private fun show(content: @Composable () -> Unit) {
        composeRule.setContent { ShotsTheme { Column(Modifier.width(360.dp)) { content() } } }
    }

    /** The text Copy details last put on the clipboard, or null when nothing was copied. */
    private fun clip(): String? {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val copied = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return null
        return copied.getItemAt(0).text?.toString()
    }

    private val collapsed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")
    private val expanded = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")
    private val turnBody = AgentItemBody.Turn(9_000L, startedBy = "user")

    /** Read-only actions, so no Stop button joins the line. */
    private fun actions() = AgentItemActions("Codex", enabled = false, onSend = {})

    /** A failed turn a member started, carrying [text] as its diagnostic. */
    private fun turn(text: String) = item(turnBody, AgentItemState.Failed, text = text, title = "Turn")

    /** A finished notice of [kind] whose text is [text]. */
    private fun notice(
        kind: AgentNoticeKind,
        text: String,
    ) = item(AgentItemBody.Notice(kind, null, null), text = text)

    /** A failed error item with [text] and the given code, retry and request [body]. */
    private fun error(
        text: String,
        body: AgentItemBody.Error,
    ) = item(body, AgentItemState.Failed, text = text, title = "Failed")

    /** An agent item with fixed ids, so each test varies only what it checks. */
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
