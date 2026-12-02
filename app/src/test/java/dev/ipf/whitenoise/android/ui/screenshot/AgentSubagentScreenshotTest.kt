package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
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
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_SUBAGENTS_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_SUBAGENT_NOTE_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentActivityLine
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBarContent
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSubagentThreadNote
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/** Subagent parity: the running bar row, a task row's Stop and quiet note, and the thread note. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AgentSubagentScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sent = mutableListOf<AgentRequest>()
    private var opened = 0

    /** The quiet note prints a local clock time, so the baselines fix the zone. */
    @Before
    fun fixTimeZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    /** Two subagents run and one request waits; the row opens the thread that holds it. */
    @Test
    fun barNeedsYouLight() {
        show("agent_subagents_bar_light.png") { bar(SubagentBarState(2, 1, "t1", null, null)) }
        composeRule.onNodeWithText(context.getString(R.string.agent_needs_you_review)).performClick()
        assertEquals(1, opened)
    }

    /** The bar in the dark theme. */
    @Test
    fun barNeedsYouDark() =
        show("agent_subagents_bar_dark.png", dark = true) { bar(SubagentBarState(3, 2, "t1", null, null)) }

    /** One running quiet subagent names itself and says when news last came, on AMOLED, RTL, large font. */
    @Test
    fun barQuietAmoledLargeRtl() =
        show("agent_subagents_bar_quiet_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            bar(SubagentBarState(1, 0, "t1", "Update the tests", QUIET_AT))
        }

    /** A running subagent task row offers Stop and sends an interrupt for the row. */
    @Test
    fun taskRowStopLight() {
        show("agent_subagent_task_stop_light.png") { row(AgentItemState.Running, updatedAt = RECENT) }
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stop)).performClick()
        assertEquals(1, sent.size)
    }

    /** The Stop on a task row reads Stopping while the request is pending. */
    @Test
    fun taskRowStoppingDark() =
        show("agent_subagent_task_stopping_dark.png", dark = true) {
            row(AgentItemState.Running, updatedAt = RECENT, status = AgentRequestStatus.Sending)
        }

    /** A running row with no edit for 30 minutes says "no news since". */
    @Test
    fun taskRowQuietLight() {
        show("agent_subagent_task_quiet_light.png") { row(AgentItemState.Running, updatedAt = 1uL, stop = false) }
        composeRule.onNodeWithTag("agent.subagent.quiet").assertIsDisplayed()
    }

    /** A finished subagent row offers no Stop. */
    @Test
    fun taskRowDoneNoStop() {
        show("agent_subagent_task_done_light.png") { row(AgentItemState.Done, updatedAt = RECENT) }
        composeRule.onNodeWithText(context.getString(R.string.agent_turn_stop)).assertDoesNotExist()
    }

    /** The thread note, in light and on AMOLED right to left at double font. */
    @Test
    fun threadNoteLight() = show("agent_subagent_thread_note_light.png") { AgentSubagentThreadNote() }

    @Test
    fun threadNoteAmoledLargeRtl() =
        show("agent_subagent_thread_note_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            AgentSubagentThreadNote()
        }

    @Composable
    private fun bar(state: SubagentBarState) =
        AgentRunningBarContent(needsYou = null, working = emptyList(), subagents = state, onOpenSubagent = { opened++ })

    @Composable
    private fun row(
        state: AgentItemState,
        updatedAt: ULong,
        status: AgentRequestStatus = AgentRequestStatus.Idle,
        stop: Boolean = true,
    ) {
        Column {
            AgentActivityLine(
                item =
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
                        updatedAt = updatedAt,
                    ),
                actions = AgentItemActions("Codex", enabled = stop, status = status, onSend = { sent += it }),
            )
        }
    }

    private fun show(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(modifier = Modifier.width(360.dp).testTag(TAG)) { content() }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val TAG = "agent-subagent"
        const val QUIET_AT = 1_700_000_000uL

        /** A time far in the future, so the row never reads quiet whatever the clock says. */
        val RECENT = 99_999_999_999uL
    }
}
