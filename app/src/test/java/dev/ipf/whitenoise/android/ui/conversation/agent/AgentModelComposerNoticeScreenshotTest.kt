package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h800dp-mdpi")
class AgentModelComposerNoticeScreenshotTest : ShotsComposeV2Test() {
    /** Shows the pending agent and model in the light composer. */
    @Test
    fun pendingModelInLightTheme() {
        composeRule.setContent {
            ShotsTheme {
                Surface {
                    AgentModelComposerNotice(
                        name = "Atlas",
                        model = "reasoning-standard",
                        status = AgentModelChangeStatus.Pending,
                        freshTurnRequired = false,
                        followUpSelected = false,
                        onToggleFollowUp = null,
                        currentModel = null,
                        onUseCurrent = null,
                        onRetry = null,
                    )
                }
            }
        }
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_waiting_light.png")
    }

    /** Keeps Retry and the reported model readable in AMOLED at large RTL font sizes, and Use only accepts it. */
    @Test
    fun recoveryFitsLargeRightToLeftTextInAmoled() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 1.5f, rtl = true) {
                Surface {
                    AgentModelComposerNotice(
                        name = "Agent on the work computer",
                        model = "reasoning-standard",
                        status = AgentModelChangeStatus.Unconfirmed,
                        freshTurnRequired = false,
                        followUpSelected = false,
                        onToggleFollowUp = null,
                        currentModel = "fast-model",
                        onUseCurrent = {},
                        onRetry = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("Use fast-model").assertIsDisplayed()
        composeRule.onNodeWithText("Send with fast-model").assertDoesNotExist()
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_recovery_amoled_rtl.png")
    }

    /** Shows next-turn confirmation and the separate follow-up action in AMOLED. */
    @Test
    fun activeTurnShowsDistinctionFromTheNextModel() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                Surface {
                    AgentModelComposerNotice(
                        name = "Atlas",
                        model = "reasoning-standard",
                        status = AgentModelChangeStatus.Confirmed,
                        freshTurnRequired = true,
                        followUpSelected = false,
                        onToggleFollowUp = {},
                        currentModel = "reasoning-standard",
                        onUseCurrent = null,
                        onRetry = null,
                    )
                }
            }
        }
        composeRule.onNodeWithText("Follow up in current turn").assertIsDisplayed()
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_current_turn_amoled.png")
    }

    /**
     * A recovery that also sends the held draft says so and names the model, visibly and to TalkBack, and the one tap
     * accepts the model.
     */
    @Test
    fun heldDraftRecoveryNamesSendAndTheModelInLightTheme() {
        var used = false
        showHeldDraftRecovery("fast-model", onUseCurrent = { used = true }) { ShotsTheme(content = it) }
        composeRule.onNodeWithText("Use fast-model").assertDoesNotExist()
        composeRule
            .onNode(hasText("Send with fast-model") and hasClickAction())
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_recovery_sends_light.png")
        composeRule.onNodeWithText("Send with fast-model").performClick()
        composeRule.runOnIdle { assertTrue(used) }
    }

    /** Shows the sending recovery in the dark theme. */
    @Test
    fun heldDraftRecoveryInDarkTheme() {
        showHeldDraftRecovery("fast-model") { ShotsTheme(darkTheme = true, content = it) }
        composeRule.onNodeWithText("Send with fast-model").assertIsDisplayed()
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_recovery_sends_dark.png")
    }

    /** Wraps a long model id in the sending recovery at the largest font scale in right-to-left AMOLED. */
    @Test
    fun heldDraftRecoveryWrapsALongModelAtLargeRightToLeftTextInAmoled() {
        showHeldDraftRecovery("claude-sonnet-4-5-20250929") {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true, content = it)
        }
        composeRule.onNodeWithText("Send with claude-sonnet-4-5-20250929").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_recovery_sends_amoled_rtl_large.png")
    }

    /** A blank reported model names nothing to use or send with, so only Retry and Dismiss remain. */
    @Test
    fun aBlankReportedModelOffersNoUseOrSendAction() {
        showHeldDraftRecovery(" ", onDismiss = {}) { ShotsTheme(content = it) }
        composeRule.onNode(hasText("Send with", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("Use", substring = true)).assertDoesNotExist()
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed()
    }

    /** One recipient's recovery does not send while another recipient of the held draft is still unconfirmed. */
    @Test
    fun recoverySendsOnlyOnceNoOtherRecipientStillBlocksTheHeldDraft() {
        val progress = AgentRequestProgress()
        val first = AgentModelChange(AgentRequestTarget("row-a", "agent-a", true), "session-a", "model-a", "a")
        val second = AgentModelChange(AgentRequestTarget("row-b", "agent-b", true), "session-b", "model-b", "b")
        val unconfirmed = AgentModelChangeStatus.Unconfirmed
        val recipients = listOf(first.copy(status = unconfirmed), second.copy(status = unconfirmed))
        progress.heldSend.captureRefusal("hello", Any()) { true }(AgentModelPromptChoices(setOf("a", "b"), recipients))

        assertFalse(progress.recoverySends(recipients[0], recipients, emptyMap(), allowFollowUp = false))
        assertTrue(progress.recoverySends(recipients[0], recipients.take(1), emptyMap(), allowFollowUp = false))
        assertFalse(
            "a choice no longer among the draft's recipients",
            progress.recoverySends(recipients[1], recipients.take(1), emptyMap(), allowFollowUp = false),
        )
    }

    /** Shows an unconfirmed choice whose recovery would send a held draft with [currentModel]. */
    private fun showHeldDraftRecovery(
        currentModel: String,
        onUseCurrent: () -> Unit = {},
        onDismiss: (() -> Unit)? = null,
        theme: @Composable (@Composable () -> Unit) -> Unit,
    ) {
        composeRule.setContent {
            theme {
                Surface {
                    AgentModelComposerNotice(
                        name = "Atlas",
                        model = "reasoning-standard",
                        status = AgentModelChangeStatus.Unconfirmed,
                        freshTurnRequired = false,
                        followUpSelected = false,
                        onToggleFollowUp = null,
                        currentModel = currentModel,
                        onUseCurrent = onUseCurrent,
                        onRetry = {},
                        onDismiss = onDismiss,
                        sendsHeldDraft = true,
                    )
                }
            }
        }
    }

    /** Gives the user a way out when the session can retry but has no confirmed model. */
    @Test
    fun retryWithoutCurrentModelAlsoOffersDismiss() {
        var dismissed = false
        composeRule.setContent {
            ShotsTheme {
                Surface {
                    AgentModelComposerNotice(
                        name = "Atlas",
                        model = "reasoning-standard",
                        status = AgentModelChangeStatus.Unconfirmed,
                        freshTurnRequired = false,
                        followUpSelected = false,
                        onToggleFollowUp = null,
                        currentModel = null,
                        onUseCurrent = null,
                        onRetry = {},
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.onNodeWithText("Dismiss").performClick()
        composeRule.runOnIdle { assertTrue(dismissed) }
    }
}
