package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.InviteAcceptance
import dev.ipf.whitenoise.android.state.ProfileGroupInvitePhase
import dev.ipf.whitenoise.android.state.ProfileGroupInviteProgress
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteSnapshot
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupInvites
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ProfileGroupInviteStatusInteractionTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A live invite shows distinct role and acceptance details, then names individual failures and offers recovery. */
    @Test
    fun showsProgressAndPartialFailureWithRetryAndDismiss() {
        val snapshot = mutableStateOf(RUNNING_INVITE)
        var cancellations = 0
        var retries = 0
        var dismissals = 0
        composeRule.setThemed {
            Surface {
                ProfileGroupInviteStatus(
                    snapshot = snapshot.value,
                    onCancel = { cancellations += 1 },
                    onRetry = { retries += 1 },
                    onDismiss = { dismissals += 1 },
                )
            }
        }
        composeRule.onNodeWithText("Adding Alex").assertIsDisplayed()
        composeRule.onNodeWithText("Project team").assertIsDisplayed()
        composeRule.onNodeWithText("1/3").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertDoesNotExist()
        composeRule.onNodeWithTag(PROFILE_GROUP_INVITE_STATUS_TEST_TAG).performClick()
        composeRule.onNodeWithText("Invitations for Alex").assertIsDisplayed()
        composeRule.onNodeWithText("Family").assertIsDisplayed()
        composeRule.onNodeWithText("Sending invitation · Admin").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, cancellations) }

        composeRule.runOnIdle { snapshot.value = finishedInvite() }
        composeRule.onNodeWithText("Project team").assertIsDisplayed()
        composeRule.onNodeWithText("Invitation failed").assertIsDisplayed()
        composeRule.onNodeWithText("Update needed").assertIsDisplayed()
        composeRule.onNodeWithText("Copy error report").assertIsDisplayed()
        composeRule.onNodeWithText("Skipped (Wait)").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertDoesNotExist()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithText("1 group invitation failed").assertIsDisplayed()
        composeRule.onNodeWithText("Project team · 1 skipped").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, retries)
            assertEquals(1, dismissals)
        }
    }

    /** Cancelling after an earlier failure keeps the error summary and failed group visible beside Retry. */
    @Test
    fun cancelledWithEarlierFailurePrioritizesFailureSummaryBesideRetry() {
        val error = ErrorPresentation(AppText.Plain("Update needed"), "Example diagnostic")
        val snapshot =
            ProfileGroupInviteSnapshot(
                id = 3,
                account = "account",
                recipientName = "Alex",
                groups =
                    listOf(
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("project", "Project team", makeAdmin = true),
                            ProfileGroupInviteResult.Failed(error),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("friends", "Friends"),
                            ProfileGroupInviteResult.Cancelled,
                        ),
                    ),
                phase = ProfileGroupInvitePhase.Cancelled,
            )
        var retries = 0
        composeRule.setThemed {
            Surface {
                ProfileGroupInviteStatus(
                    snapshot = snapshot,
                    onCancel = {},
                    onRetry = { retries += 1 },
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText("1 group invitation failed").assertIsDisplayed()
        composeRule.onNodeWithText("Project team").assertIsDisplayed()
        composeRule.onNodeWithText("Stopped adding to groups").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** Cleanly finishing hides Retry, keeps Dismiss, and shows the acceptance summary without error copy. */
    @Test
    fun cleanFinishShowsSummaryWithDismissAndNoRetry() {
        val snapshot =
            ProfileGroupInviteSnapshot(
                id = 2,
                account = "account",
                recipientName = "Maya",
                groups =
                    listOf(
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("family", "Family", makeAdmin = true),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("friends", "Friends"),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.QUEUED),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("neighbors", "Neighbors"),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.UNCONFIRMED),
                        ),
                    ),
                phase = ProfileGroupInvitePhase.Finished,
            )
        var dismissals = 0
        composeRule.setThemed {
            Surface {
                ProfileGroupInviteStatus(
                    snapshot = snapshot,
                    onCancel = {},
                    onRetry = {},
                    onDismiss = { dismissals += 1 },
                )
            }
        }
        composeRule.onNodeWithText("Invitations submitted for selected groups").assertIsDisplayed()
        composeRule
            .onNodeWithText("Some invitations are queued.", substring = true, useUnmergedTree = true)
            .assertIsDisplayed()
        val noteLayout = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText("Some invitations aren’t confirmed yet.", substring = true, useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(noteLayout) }
        val layout = noteLayout.single()
        assertTrue("Both delivery notes should be visible", layout.lineCount >= 2)
        val lastLine = layout.lineCount - 1
        assertFalse(layout.isLineEllipsized(lastLine))
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(lastLine, visibleEnd = true))
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        composeRule.onNodeWithTag(PROFILE_GROUP_INVITE_STATUS_TEST_TAG).performClick()
        composeRule.onNodeWithText("Invitation queued").assertIsDisplayed()
        composeRule.onNodeWithText("Invitation not confirmed yet").assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    /** Losing account ownership hides the host strip immediately. */
    @Test
    fun hostHidesImmediatelyWhenOwnershipChanges() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owner = ProfileGroupInvites(scope)
        val owned = mutableStateOf(true)
        val gate = CompletableDeferred<ProfileGroupInviteResult>()
        owner.start(
            account = "account",
            recipientIdHex = "maya",
            recipientName = "Maya",
            targets = listOf(ProfileGroupInviteTarget("family", "Family")),
            stillOwned = { owned.value },
        ) { _, _ -> gate.await() }
        try {
            composeRule.setThemed {
                Surface {
                    ProfileGroupInviteStatusHost(owner)
                }
            }
            composeRule.onNodeWithText("Adding Maya").assertIsDisplayed()
            composeRule.runOnIdle { owned.value = false }
            composeRule.onNodeWithTag(PROFILE_GROUP_INVITE_STATUS_TEST_TAG).assertDoesNotExist()
        } finally {
            gate.complete(ProfileGroupInviteResult.Cancelled)
        }
    }

    /** Builds a terminal snapshot with one accepted admin, one failed destination, and one waited destination. */
    private fun finishedInvite(): ProfileGroupInviteSnapshot {
        val error = ErrorPresentation(AppText.Plain("Update needed"), "Example diagnostic")
        val groups =
            listOf(
                RUNNING_INVITE.groups[0],
                RUNNING_INVITE.groups[1].copy(result = ProfileGroupInviteResult.Failed(error)),
                RUNNING_INVITE.groups[2].copy(result = ProfileGroupInviteResult.Waited),
            )
        return RUNNING_INVITE.copy(groups = groups, phase = ProfileGroupInvitePhase.Finished)
    }

    private companion object {
        val RUNNING_INVITE =
            ProfileGroupInviteSnapshot(
                id = 1,
                account = "account",
                recipientName = "Alex",
                groups =
                    listOf(
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("family", "Family", makeAdmin = true),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("project", "Project team"),
                            ProfileGroupInviteResult.Adding,
                        ),
                        ProfileGroupInviteProgress(ProfileGroupInviteTarget("friends", "Friends")),
                    ),
            )
    }
}
