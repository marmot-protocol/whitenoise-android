package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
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

    /** Keeps Retry and the reported model readable in AMOLED at large RTL font sizes. */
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

    /** The recovery names the model visibly and to TalkBack, as a button whose one tap only accepts that model. */
    @Test
    fun useNamesTheModelAndOnlyAcceptsIt() {
        var used = false
        showUnconfirmedRecovery("fast-model", onUseCurrent = { used = true }) { ShotsTheme(content = it) }
        composeRule
            .onNode(hasText("Use fast-model") and hasClickAction())
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithText("Use fast-model").performClick()
        composeRule.runOnIdle { assertTrue(used) }
    }

    /** A long model id in the Use button stays inside the notice at the largest RTL font scale in AMOLED. */
    @Test
    fun useKeepsALongModelInsideTheNoticeAtLargeRightToLeftText() {
        val model = "claude-sonnet-4-5-20250929"
        showUnconfirmedRecovery(model) {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true, content = it)
        }
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        val notice = composeRule.onNodeWithTag(AGENT_MODEL_NOTICE_TAG).getUnclippedBoundsInRoot()
        val use = composeRule.onNodeWithText("Use $model").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("the Use label stays inside the notice", use.left >= notice.left && use.right <= notice.right)
        composeRule
            .onNodeWithTag(AGENT_MODEL_NOTICE_TAG)
            .captureRoboImage("src/test/snapshots/agent_model_recovery_use_long_amoled_rtl_large.png")
    }

    /** A blank reported model names nothing to use, so only Retry and Dismiss remain. */
    @Test
    fun aBlankReportedModelOffersNoUseAction() {
        showUnconfirmedRecovery(" ", onDismiss = {}) { ShotsTheme(content = it) }
        composeRule.onNode(hasText("Use", substring = true)).assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed()
    }

    /** Shows an unconfirmed choice whose agent reports [currentModel], with Retry and the Use recovery. */
    private fun showUnconfirmedRecovery(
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
