package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.SubagentBarState
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentActivityLine
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBarContent
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSubagentHeading
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSubagentThreadNote
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Subagent parity: the running bar row, a task row's Stop and the thread note. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AgentSubagentScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sent = mutableListOf<AgentRequest>()
    private var opened = 0

    /** Two subagents run and one request waits; the row opens the thread that holds it. */
    @Test fun barNeedsYouLight() {
        show("agent_subagents_bar_light.png") { bar(SubagentBarState(2, 1, "t1", null)) }
        composeRule.onNodeWithText(context.getString(R.string.agent_needs_you_review)).performClick()
        assertEquals(1, opened)
    }

    /** One running subagent names itself, on AMOLED, RTL, large font. */
    @Test fun barSingleAmoledLargeRtl() =
        show("agent_subagents_bar_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            bar(SubagentBarState(1, 0, "t1", "Update the tests"))
        }

    /** A running subagent task row offers Stop and sends an interrupt for the row. */
    @Test fun taskRowStopLight() {
        show("agent_subagent_task_stop_light.png") { row(AgentItemState.Running) }
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stop)).performClick()
        assertEquals(1, sent.size)
    }

    /** The Stop on a task row reads Stopping while the request is pending. */
    @Test fun taskRowStopping() {
        show(null) { row(AgentItemState.Running, status = AgentRequestStatus.Sending) }
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stopping)).assertIsDisplayed()
    }

    /** The activity row explains why an unanswered Stop can be retried. */
    @Test fun unansweredTaskStopLight() {
        show("agent_subagent_task_stop_unanswered_light.png") { row(AgentItemState.Running, noResponse = true) }
        assertManualRetry()
    }

    /** The same task in its thread keeps the title and the retry note readable together. */
    @Test fun unansweredThreadStopAmoledLargeRtl() {
        show("agent_subagent_thread_stop_unanswered_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            row(AgentItemState.Running, noResponse = true, header = true)
        }
        assertManualRetry()
    }

    /** A timeout explains the next tap without sending a second interrupt on its own. */
    private fun assertManualRetry() {
        composeRule.onNodeWithText(context.getString(R.string.agent_request_unanswered)).assertIsDisplayed()
        assertEquals(0, sent.size)
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stop)).assertIsEnabled().performClick()
        assertEquals(1, sent.size)
    }

    /** A finished subagent row offers no Stop. */
    @Test fun taskRowDoneNoStop() {
        show(null) { row(AgentItemState.Done, noResponse = true) }
        composeRule.onNodeWithText(context.getString(R.string.agent_request_unanswered)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stop)).assertDoesNotExist()
    }

    @Test fun threadNoteLight() = show("agent_subagent_thread_note_light.png") { AgentSubagentThreadNote() }

    @Composable
    private fun bar(state: SubagentBarState) {
        AgentRunningBarContent(needsYou = null, working = emptyList(), subagents = state, onOpenSubagent = { opened++ })
    }

    @Composable
    private fun row(
        state: AgentItemState,
        status: AgentRequestStatus = AgentRequestStatus.Idle,
        stop: Boolean = true,
        noResponse: Boolean = false,
        header: Boolean = false,
    ) {
        val task =
            AgentItem(
                rowId = "t1",
                agentPubkeyHex = "c0de",
                version = 1,
                state = state,
                title = "",
                text = "",
                itemId = "t1",
                session = "s",
                turn = null,
                body = AgentItemBody.Task("Update the tests", "subagent"),
            )
        val actions =
            AgentItemActions("Codex", enabled = stop, status = status, noResponse = noResponse, onSend = { sent += it })
        Column {
            if (header) AgentSubagentHeading(task, actions) else AgentActivityLine(task, actions = actions)
        }
    }

    private fun show(
        name: String?,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) { content() }
            }
        }
        composeRule.waitForIdle()
        if (name != null) composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val TAG = "agent-subagent"
    }
}
