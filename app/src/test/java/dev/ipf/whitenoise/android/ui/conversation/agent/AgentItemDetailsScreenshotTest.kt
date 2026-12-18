package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties.StateDescription
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemCut
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The agent item details Android used to drop: turn usage and starter, error retries, cut notes and notice reasons. */
@Config(qualifiers = "w360dp-h1800dp-mdpi")
class AgentItemDetailsScreenshotTest : ShotsComposeV2Test() {
    /** A finished turn names who started it and its token use; a failed one keeps its error line. */
    @Test fun turnsLight() {
        show(dark = false) {
            AgentTurnLine(turn(started = "user", input = 12_345, output = 340), actions(), startedByName = "Alice")
            AgentTurnLine(turn(started = "agent", input = 987, output = null), actions())
            AgentTurnLine(turn(started = "control", input = null, output = 1_500_000), actions())
            AgentTurnLine(turn(started = "user", input = null, output = null), actions())
        }
        composeRule.onNodeWithText("Started by Alice · 12K in · 340 out").assertExists()
        composeRule.onNodeWithText("Started by the agent · 987 in").assertExists()
        composeRule.onNodeWithText("Started by a control · 1.5M out").assertExists()
        composeRule.onNodeWithText("Started by a member").assertExists()
        capture("agent_item_details_turns_light")
    }

    /** The turn details keep their order in the dark theme. */
    @Test fun turnsDark() {
        show(dark = true) {
            AgentTurnLine(turn(started = "user", input = 12_345, output = 340), actions(), startedByName = "Alice")
        }
        capture("agent_item_details_turns_dark")
    }

    /** A turn row keeps its cut note, and an error that only names its request still opens. */
    @Test fun turnCutNoteAndRequestOnlyError() {
        show(dark = false) {
            AgentTurnLine(
                turn(started = "user", input = null, output = null).copy(cuts = listOf(AgentItemCut("item", 70_000))),
                actions(),
            )
        }
        composeRule.onNodeWithText("Item too large to show", substring = true).assertExists()
        assertTrue(agentActivityExpandable(error("Failed", AgentItemBody.Error(null, "req-1", willRetry = null))))
        assertFalse(agentActivityExpandable(error("Failed", AgentItemBody.Error(null, " ", willRetry = null))))
    }

    /**
     * A failed turn with a diagnostic previews it beside a disclosure, as does a warning whose paragraph is clipped; a
     * failed turn with no diagnostic has none.
     */
    @Test fun failedDiagnosticsCollapsedLight() {
        show(dark = false) { failedDiagnostics() }
        composeRule.onNodeWithText("Didn't finish · Session recovery failed", substring = true).assertExists()
        composeRule.onAllNodes(hasStateDescription("Collapsed")).assertCountEquals(2)
        composeRule.onNodeWithText("Copy details").assertDoesNotExist()
        capture("agent_item_details_failures_collapsed_light")
    }

    /** Opened, each diagnostic reads in full once with its line break and Copy details; line previews step aside. */
    @Test fun failedDiagnosticsExpandedLight() = failedDiagnosticsExpanded("agent_item_details_failures_expanded_light")

    /** The opened diagnostics keep reading in right-to-left, AMOLED and large text. */
    @Test fun failedDiagnosticsExpandedAmoledRtlLarge() =
        failedDiagnosticsExpanded("agent_item_details_failures_expanded_amoled_rtl_large", dark = true, rtlLarge = true)

    /** Opens both disclosures, checks each offers Copy details and captures [name]. */
    private fun failedDiagnosticsExpanded(
        name: String,
        dark: Boolean = false,
        rtlLarge: Boolean = false,
    ) {
        show(dark, rtlLarge) { failedDiagnostics() }
        composeRule.onAllNodes(hasStateDescription("Collapsed")).onFirst().performClick()
        composeRule.onAllNodes(hasStateDescription("Collapsed")).onFirst().performClick()
        composeRule.onAllNodes(hasStateDescription("Expanded")).assertCountEquals(2)
        composeRule.onAllNodesWithText("Copy details").assertCountEquals(2)
        capture(name)
    }

    /** A failed turn with a two-line diagnostic, a long warning and a failed turn with no diagnostic. */
    @Composable
    private fun failedDiagnostics() {
        val failed =
            turn(started = "user", input = null, output = null)
                .copy(state = AgentItemState.Failed, text = LONG_FAILURE)
        AgentTurnLine(failed, actions())
        AgentActivityLine(notice(AgentNoticeKind.Warning, "Warning").copy(text = LONG_WARNING))
        AgentTurnLine(failed.copy(rowId = "empty", text = ""), actions())
    }

    /** Matches the disclosure row announcing [state], Expanded or Collapsed. */
    private fun hasStateDescription(state: String) = SemanticsMatcher.expectValue(StateDescription, state)

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    /** Retrying and final errors, a model change with its reason, and cut notes, opened. */
    @Test fun errorsAndNotesLight() = errorsAndNotes("agent_item_details_errors_light", dark = false)

    /** The same details in the dark theme. */
    @Test fun errorsAndNotesDark() = errorsAndNotes("agent_item_details_errors_dark", dark = true)

    /** The details keep reading in right-to-left with a large font. */
    @Test fun errorsAndNotesAmoledRtlLarge() {
        errorsAndNotes("agent_item_details_errors_amoled_rtl_large", dark = true, rtlLarge = true)
    }

    private fun errorsAndNotes(
        name: String,
        dark: Boolean,
        rtlLarge: Boolean = false,
    ) {
        show(dark, rtlLarge) {
            AgentActivityLine(error("Rate limited", AgentItemBody.Error(429L, "req-1", willRetry = true)))
            AgentActivityLine(error("Could not reach the model", AgentItemBody.Error(500L, null, willRetry = false)))
            AgentActivityLine(
                notice(AgentNoticeKind.ModelChanged, "Model switched", reason = "fallback", cuts = emptyList()),
            )
            AgentActivityLine(
                notice(
                    AgentNoticeKind.Warning,
                    "Plan",
                    cuts =
                        listOf(
                            AgentItemCut("text", 90_000),
                            AgentItemCut("entries", 40),
                            AgentItemCut("item", 70_000),
                            AgentItemCut("input", 65_000, leftOut = true),
                        ),
                ),
            )
        }
        composeRule.onNodeWithText("Rate limited").performClick()
        composeRule.onNodeWithText("Could not reach the model").performClick()
        composeRule.onNodeWithText("Model switched").performClick()
        composeRule.onNodeWithText("Plan").performClick()
        composeRule.onNodeWithText("Retrying…").assertExists()
        composeRule.onNodeWithText("Failed, no more retries").assertExists()
        composeRule.onNodeWithText("Reason: fallback").assertExists()
        composeRule.onNodeWithText("Plan steps trimmed (40 in total)").assertExists()
        capture(name)
    }

    /** Every refusal reason, and the two warning stand-ins, read in plain words. */
    @Test fun noticeReasonsLight() = reasons("agent_item_details_reasons_light", dark = false)

    /** The same reasons in the dark theme. */
    @Test fun noticeReasonsDark() = reasons("agent_item_details_reasons_dark", dark = true)

    private fun reasons(
        name: String,
        dark: Boolean,
    ) {
        show(dark) {
            REFUSAL_REASONS.forEach { AgentActivityLine(notice(AgentNoticeKind.Refused, "Refused", reason = it)) }
            listOf("too_large", "not_delivered").forEach {
                AgentActivityLine(notice(AgentNoticeKind.Warning, "Warning", reason = it))
            }
        }
        composeRule.onNodeWithText("That item is no longer there").assertExists()
        composeRule.onNodeWithText("The agent took the request but nothing changed").assertExists()
        composeRule.onNodeWithText("Not delivered: an update may not have reached the chat").assertExists()
        capture(name)
    }

    /** The working agents' list names the worker and keeps turn details out of its row. */
    @Test fun workingListNamesAgentAndHidesTurnMeta() {
        val running = turn(started = "user", input = 12_345, output = 340).copy(state = AgentItemState.Running)
        show(dark = false) { AgentWorkingList(listOf(AgentWorkingTurn(running, "Codex", actions()))) }
        composeRule.onNodeWithText("Codex").assertExists()
        composeRule.onNodeWithText("Started by", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("12K in", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("340 out", substring = true).assertDoesNotExist()
    }

    /** An approval whose command was cut says so on the card, not only in the opened activity line. */
    @Test fun approvalCardNamesACutCommand() {
        val body = AgentItemBody.Approval(emptyList(), null)
        val approval = item(body, AgentItemState.Waiting, "Run command", cuts = listOf(AgentItemCut("command", 90_000)))
        show(dark = false) { AgentApprovalCard(approval, actions()) }
        composeRule.onNodeWithText("Command: shortened to fit the size limit").assertExists()
    }

    private fun show(
        dark: Boolean,
        rtlLarge: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val direction = if (rtlLarge) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = dark,
                amoled = rtlLarge,
                fontScale = if (rtlLarge) LARGE_FONT else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(360.dp).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
                        content()
                    }
                }
            }
        }
    }

    private fun actions() = AgentItemActions("Codex", enabled = false, onSend = {})

    private fun item(
        body: AgentItemBody,
        state: AgentItemState = AgentItemState.Done,
        title: String = "",
        cuts: List<AgentItemCut> = emptyList(),
    ) = AgentItem(
        rowId = title.ifEmpty { body.toString() },
        agentPubkeyHex = "aa",
        version = 1,
        state = state,
        title = title,
        text = "",
        itemId = "i",
        session = "s",
        turn = "t",
        body = body,
        cuts = cuts,
    )

    private fun turn(
        started: String,
        input: Long?,
        output: Long?,
    ) = item(AgentItemBody.Turn(9_000L, started, input, output), title = "Turn")

    private fun error(
        title: String,
        body: AgentItemBody.Error,
    ) = item(body, AgentItemState.Failed, title)

    private fun notice(
        kind: AgentNoticeKind,
        title: String,
        reason: String? = null,
        cuts: List<AgentItemCut> = emptyList(),
    ) = item(AgentItemBody.Notice(kind, null, reason), title = title, cuts = cuts)

    private companion object {
        const val TAG = "agent-item-details"
        const val LARGE_FONT = 1.3f
        const val LONG_FAILURE =
            "Session recovery failed: the saved session could not be resumed after the host restarted, " +
                "so the agent started a new one.\nNo earlier context was kept."
        const val LONG_WARNING =
            "The workspace is close to its disk quota, so large command output may be cut before it reaches the chat."
        val REFUSAL_REASONS =
            listOf(
                "not_allowed",
                "busy",
                "unknown_item",
                "not_waiting",
                "already_answered",
                "nothing_to_do",
                "not_supported",
                "invalid",
                "failed",
                "no_effect",
                "too_large",
                "not_delivered",
                "something_new",
            )
    }
}
