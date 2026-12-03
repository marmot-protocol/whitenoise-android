package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The agent item details Android used to drop: turn usage and starter, error retries, cut notes and notice reasons. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1800dp-mdpi")
class AgentItemDetailsScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A finished turn names who started it and its token use; a failed one keeps its error line. */
    @Test
    fun turnsLight() {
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
    @Test
    fun turnsDark() {
        show(dark = true) {
            AgentTurnLine(turn(started = "user", input = 12_345, output = 340), actions(), startedByName = "Alice")
        }
        capture("agent_item_details_turns_dark")
    }

    /** A turn row keeps its cut note, and an error that only names its request still opens. */
    @Test
    fun turnCutNoteAndRequestOnlyError() {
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

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    /** Retrying and final errors, a model change with its reason, and cut notes, opened. */
    @Test
    fun errorsAndNotesLight() = errorsAndNotes("agent_item_details_errors_light", dark = false)

    /** The same details in the dark theme. */
    @Test
    fun errorsAndNotesDark() = errorsAndNotes("agent_item_details_errors_dark", dark = true)

    /** The details keep reading in right-to-left with a large font. */
    @Test
    fun errorsAndNotesAmoledRtlLarge() {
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
    @Test
    fun noticeReasonsLight() = reasons("agent_item_details_reasons_light", dark = false)

    /** The same reasons in the dark theme. */
    @Test
    fun noticeReasonsDark() = reasons("agent_item_details_reasons_dark", dark = true)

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

    /** The running bar above the composer shows only the working state, never who started the turn or its tokens. */
    @Test
    fun runningBarHidesTurnMeta() {
        val running = turn(started = "user", input = 12_345, output = 340).copy(state = AgentItemState.Running)
        show(dark = false) { AgentRunningBarContent(null, listOf(AgentWorkingTurn(running, "Codex", actions()))) }
        composeRule.onNodeWithText("Working", substring = true).assertExists()
        composeRule.onNodeWithText("Started by", substring = true).assertDoesNotExist()
    }

    /** An approval whose command was cut says so on the card, not only in the opened activity line. */
    @Test
    fun approvalCardNamesACutCommand() {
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
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = rtlLarge, fontScale = if (rtlLarge) LARGE_FONT else 1f) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.width(360.dp).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
                            content()
                        }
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
