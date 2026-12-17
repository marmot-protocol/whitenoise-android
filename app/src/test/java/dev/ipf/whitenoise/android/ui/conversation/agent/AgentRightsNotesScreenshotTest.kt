package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentApprovalChoice
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The display-only rights notes: an approval's waiting note and the agent menu's label and prompt note. */
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class AgentRightsNotesScreenshotTest : ShotsComposeV2Test() {
    /** Retryable approval with a short explanation in light mode. */
    @Test fun approvalTimeoutLight() = recordTimeout(dark = false, LayoutDirection.Ltr, 1f, "light")

    /** The same unanswered approval on AMOLED. */
    @Test fun approvalTimeoutDark() = recordTimeout(dark = true, LayoutDirection.Ltr, 1f, "dark")

    /** The note wraps without pushing the choices off the card. */
    @Test fun approvalTimeoutRtlLarge() = recordTimeout(dark = false, LayoutDirection.Rtl, 1.3f, "rtl_large")

    /** Exercise the same actions used by the live approval after its deadline passes. */
    private fun recordTimeout(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        name: String,
    ) {
        setThemed(dark, direction, fontScale) {
            AgentApprovalCard(
                item = approval(),
                actions = AgentItemActions("Codex", enabled = true, noResponse = true),
                modifier = Modifier.padding(12.dp).testTag(TAG),
            )
        }
        composeRule.onNodeWithText("No response yet. Try again.").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_request_timeout_$name.png")
    }

    /** Losing permission to send removes the retry hint along with the action. */
    @Test fun readOnlyChatDoesNotOfferRetry() {
        val actions = AgentItemActions("Codex", enabled = false, noResponse = true)
        setThemed(false, LayoutDirection.Ltr, 1f) {
            AgentApprovalCard(approval(), actions)
            AgentTurnLine(approval().copy(body = AgentItemBody.Turn(durationMs = null)), actions)
        }
        composeRule.onNodeWithText("Run the build").assertExists()
        composeRule.onNodeWithText("No response yet. Try again.").assertDoesNotExist()
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
    }

    /** The approval keeps its choices and says whom it waits for. */
    @Test fun approvalWaitingLight() = recordApproval(dark = false, LayoutDirection.Ltr, 1f, "light")

    /** The same card in the AMOLED theme. */
    @Test fun approvalWaitingDark() = recordApproval(dark = true, LayoutDirection.Ltr, 1f, "dark")

    /** The note wraps in right-to-left at a large font. */
    @Test fun approvalWaitingRtlLarge() = recordApproval(dark = false, LayoutDirection.Rtl, 1.3f, "rtl_large")

    /** An approval no member may answer says so. */
    @Test fun approvalNobodyLight() {
        setThemed(dark = false, LayoutDirection.Ltr, 1f) {
            AgentApprovalCard(
                item = approval(),
                actions = AgentItemActions("Codex", enabled = true, approvalHolders = emptyList()),
                modifier = Modifier.padding(12.dp).testTag(TAG),
            )
        }
        composeRule.onNodeWithText("No one here can approve").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_approval_waiting_for_nobody.png")
    }

    /** The menu header shows the owner's label and the prompt note. */
    @Test fun menuHeaderLight() = recordMenu(dark = false, LayoutDirection.Ltr, 1f, "light")

    @Test fun menuHeaderDark() = recordMenu(dark = true, LayoutDirection.Ltr, 1f, "dark")

    /** The menu header in right-to-left at a large font. */
    @Test fun menuHeaderRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, 1.3f, "rtl_large")

    /** When nobody may prompt the agent, both single-agent and multi-agent headers say so; Everyone stays quiet. */
    @Test fun menuPromptNobodyShowsInSingleAndMultiAgentHeadersWhileEveryoneStaysQuiet() {
        val nobodyEntry =
            AgentSelectorEntry(
                pubkeyHex = "a1".repeat(32),
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.OpenAi,
                settings = emptyList(),
                session = "session-1",
                promptHolders = emptyList(),
            )
        val openEntry = nobodyEntry.copy(pubkeyHex = "b2".repeat(32), name = "Claude", promptHolders = null)
        setThemed(dark = false, LayoutDirection.Ltr, 1f) {
            Column(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorHeader(nobodyEntry)
                AgentSelectorBackHeader(nobodyEntry, showModelInSubtitle = false, totalRows = 1, onBack = {})
                AgentSelectorHeader(openEntry)
                AgentSelectorBackHeader(openEntry, showModelInSubtitle = false, totalRows = 1, onBack = {})
            }
        }
        assertEquals(2, composeRule.onAllNodesWithText("No one here can prompt Codex").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("No one here can prompt Claude").assertDoesNotExist()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_prompt_nobody_light.png")
    }

    /** The same nobody-may-prompt header in AMOLED dark and RTL large font. */
    @Test fun menuPromptNobodyDark() = recordPromptNobody(dark = true, LayoutDirection.Ltr, 1f, "dark")

    @Test fun menuPromptNobodyRtlLarge() = recordPromptNobody(dark = false, LayoutDirection.Rtl, 1.3f, "rtl_large")

    private fun recordPromptNobody(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        name: String,
    ) {
        val entry =
            AgentSelectorEntry(
                pubkeyHex = "a1".repeat(32),
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.OpenAi,
                settings = emptyList(),
                session = "session-1",
                promptHolders = emptyList(),
            )
        setThemed(dark, direction, fontScale) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(listOf(entry), { _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithText("No one here can prompt Codex").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_prompt_nobody_$name.png")
    }

    private fun recordApproval(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        name: String,
    ) {
        setThemed(dark, direction, fontScale) {
            AgentApprovalCard(
                item = approval(),
                actions = AgentItemActions("Codex", enabled = true, approvalHolders = listOf("Alice", "Bob")),
                modifier = Modifier.padding(12.dp).testTag(TAG),
            )
        }
        composeRule.onNodeWithText("Waiting for Alice and Bob").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_approval_waiting_for_$name.png")
    }

    private fun recordMenu(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        name: String,
    ) {
        val entry =
            AgentSelectorEntry(
                pubkeyHex = "a1".repeat(32),
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.OpenAi,
                settings = emptyList(),
                session = "session-1",
                label = "laptop",
                promptHolders = listOf("Alice", "Bob"),
            )
        setThemed(dark, direction, fontScale) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(listOf(entry), { _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithText("laptop").assertExists()
        composeRule.onNodeWithText("Only Alice and Bob can prompt Codex").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_rights_notes_$name.png")
    }

    private fun approval() =
        AgentItem(
            rowId = "approval-1",
            agentPubkeyHex = "a1".repeat(32),
            version = 1,
            state = AgentItemState.Waiting,
            title = "Run the build",
            text = "./gradlew assembleDebug",
            itemId = "approval-1",
            session = "session-1",
            turn = null,
            body =
                AgentItemBody.Approval(
                    choices =
                        listOf(
                            AgentApprovalChoice("allow", "Allow", true),
                            AgentApprovalChoice("deny", "Deny", false),
                        ),
                    answeredChoiceId = null,
                ),
        )

    private fun setThemed(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = direction == LayoutDirection.Rtl) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(360.dp)) { content() }
                }
            }
        }
    }

    private companion object {
        const val TAG = "rights-notes"
    }
}
