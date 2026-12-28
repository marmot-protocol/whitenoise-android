package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupInvitePlanCard
import dev.ipf.whitenoise.android.state.GroupInvitePlanFailureLine
import dev.ipf.whitenoise.android.state.GroupInvitePlanPhase
import dev.ipf.whitenoise.android.state.GroupInvitePlansPresentation
import dev.ipf.whitenoise.android.ui.group.GroupInvitePlanCardList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Durable invite-plan cards in Group Info → Members: batch progress, pause reasons, and typed per-person failures. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupInvitePlanScreenshotTest : ShotsComposeTest() {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Captures an active batched plan with determinate progress and one failure beside a queued follow-up plan. */
    @Test fun activeAndQueuedPlansLight() = capture("group_invite_plan_active_light", activeAndQueuedPresentation())

    /** Captures both paused hold states (undelivered group change and catching up) on an AMOLED dark surface. */
    @Test fun heldPlansAmoled() = capture("group_invite_plan_held_amoled", heldPresentation(), amoled = true)

    /** Captures finished partial-failure and group-wide failure cards with Dismiss and Copy instructions actions. */
    @Test fun failurePlansLight() = capture("group_invite_plan_failures_light", failuresPresentation())

    /** Captures active and finished failure cards at 200% font scale in RTL to verify wrapping and mirroring. */
    @Test
    @Config(qualifiers = "en-w360dp-h1400dp-mdpi")
    fun invitePlansLargeRtl() = capture("group_invite_plan_large_rtl", largeRtlPresentation(), largeRtl = true)

    /** Dismiss and Copy instructions work without exposing plan IDs, cancel/retry buttons, or "sent" wording. */
    @Test fun failureCardActionsCopyGuidanceAndDismissWithoutFabricatedControls() {
        val dismissed = mutableListOf<Pair<String, Long>>()
        val copied = mutableListOf<String>()
        val presentation = failuresPresentation()
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupInvitePlanCardList(
                    presentation = presentation,
                    onDismiss = { id, updated -> dismissed += id to updated },
                    onCopy = { copied += it },
                )
            }
        }
        composeRule.onNodeWithTag("group-invite-plan.dismiss.0").performClick()
        composeRule.onNodeWithTag("group-invite-plan.copy-inbox.0").performClick()
        assertEquals(listOf(PLAN_ID_SECRET to 0L), dismissed)
        assertEquals(listOf(app.getString(R.string.group_invite_inbox_instructions_no_inbox_terminal)), copied)
        composeRule.onNodeWithText(PLAN_ID_SECRET, substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Cancel", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("Retry", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("sent", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    /** A failed invitee whose label could not be resolved renders the localized fallback name instead of dropping. */
    @Test fun blankLabelFailureRendersLocalizedFallbackName() {
        val presentation =
            GroupInvitePlansPresentation(
                cards =
                    listOf(
                        GroupInvitePlanCard(
                            planId = "plan-blank",
                            phase = GroupInvitePlanPhase.FAILED,
                            totalCount = 1,
                            addedCount = 0,
                            remainingCount = 0,
                            failedCount = 1,
                            failures =
                                listOf(
                                    GroupInvitePlanFailureLine(
                                        memberIdHex = "aa01",
                                        label = "",
                                        reasonRes = R.string.group_invite_plan_failed_no_relay,
                                        copiesInboxInstructions = false,
                                    ),
                                ),
                        ),
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupInvitePlanCardList(presentation = presentation, onDismiss = { _, _ -> }, onCopy = {})
            }
        }
        val expected =
            app.getString(R.string.group_invite_plan_failed_no_relay, app.getString(R.string.someone))
        composeRule.onNodeWithText(expected).assertExists()
    }

    /** Copy instructions still appears when a MissingInboxRoute failure was truncated past the 5 visible lines. */
    @Test fun copyInstructionsAppearsWhenMissingInboxFailureIsBeyondVisibleCap() {
        val copied = mutableListOf<String>()
        val presentation =
            GroupInvitePlansPresentation(
                cards =
                    listOf(
                        GroupInvitePlanCard(
                            planId = "plan-hidden-inbox",
                            phase = GroupInvitePlanPhase.FAILED,
                            totalCount = 6,
                            addedCount = 0,
                            remainingCount = 0,
                            failedCount = 6,
                            failures =
                                listOf(
                                    GroupInvitePlanFailureLine(
                                        memberIdHex = "aa01",
                                        label = "Grace Hopper",
                                        reasonRes = R.string.group_invite_plan_failed_no_relay,
                                        copiesInboxInstructions = false,
                                    ),
                                ),
                            hiddenFailureCount = 1,
                            hasMissingInboxRoute = true,
                        ),
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupInvitePlanCardList(presentation = presentation, onDismiss = { _, _ -> }, onCopy = { copied += it })
            }
        }
        composeRule.onNodeWithTag("group-invite-plan.copy-inbox.0").performClick()
        assertEquals(listOf(app.getString(R.string.group_invite_inbox_instructions_no_inbox_terminal)), copied)
    }

    /** Renders [presentation] inside a fixed-width surface and captures its Roborazzi baseline. */
    private fun capture(
        name: String,
        presentation: GroupInvitePlansPresentation,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                rtl = largeRtl,
            ) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    GroupInvitePlanCardList(
                        presentation = presentation,
                        onDismiss = { _, _ -> },
                        onCopy = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun activeAndQueuedPresentation() =
        GroupInvitePlansPresentation(
            cards =
                listOf(
                    GroupInvitePlanCard(
                        planId = PLAN_ID_SECRET,
                        phase = GroupInvitePlanPhase.ADDING,
                        totalCount = 12,
                        addedCount = 3,
                        remainingCount = 8,
                        failedCount = 1,
                        failures =
                            listOf(
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "aa01",
                                    label = "Grace Hopper",
                                    reasonRes = R.string.group_invite_plan_failed_welcome_too_large,
                                    copiesInboxInstructions = false,
                                ),
                            ),
                    ),
                    GroupInvitePlanCard(
                        planId = "plan-queued",
                        phase = GroupInvitePlanPhase.QUEUED,
                        totalCount = 4,
                        addedCount = 0,
                        remainingCount = 4,
                        failedCount = 0,
                    ),
                ),
        )

    private fun heldPresentation() =
        GroupInvitePlansPresentation(
            cards =
                listOf(
                    GroupInvitePlanCard(
                        planId = "plan-undelivered",
                        phase = GroupInvitePlanPhase.PAUSED_UNDELIVERED,
                        totalCount = 8,
                        addedCount = 2,
                        remainingCount = 6,
                        failedCount = 0,
                    ),
                    GroupInvitePlanCard(
                        planId = "plan-catching-up",
                        phase = GroupInvitePlanPhase.PAUSED_CATCHING_UP,
                        totalCount = 5,
                        addedCount = 1,
                        remainingCount = 4,
                        failedCount = 0,
                    ),
                ),
        )

    private fun failuresPresentation() =
        GroupInvitePlansPresentation(
            cards =
                listOf(
                    GroupInvitePlanCard(
                        planId = PLAN_ID_SECRET,
                        phase = GroupInvitePlanPhase.PARTIAL_FAILURE,
                        totalCount = 12,
                        addedCount = 5,
                        remainingCount = 0,
                        failedCount = 7,
                        failures =
                            listOf(
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "aa01",
                                    label = "Grace Hopper",
                                    reasonRes = R.string.group_invite_plan_failed_welcome_too_large,
                                    copiesInboxInstructions = false,
                                ),
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "bb02",
                                    label = "Ada Lovelace",
                                    reasonRes = R.string.group_member_skipped_no_inbox,
                                    copiesInboxInstructions = true,
                                ),
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "cc03",
                                    label = "Alan Turing",
                                    reasonRes = R.string.group_invite_plan_failed_upload,
                                    copiesInboxInstructions = false,
                                ),
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "dd04",
                                    label = "Margaret Hamilton",
                                    reasonRes = R.string.group_member_skipped_update_needed,
                                    copiesInboxInstructions = false,
                                ),
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "ee05",
                                    label = "Katherine Johnson",
                                    reasonRes = R.string.group_invite_plan_failed_no_relay,
                                    copiesInboxInstructions = false,
                                ),
                            ),
                        hiddenFailureCount = 2,
                    ),
                    GroupInvitePlanCard(
                        planId = "plan-not-admin",
                        phase = GroupInvitePlanPhase.FAILED,
                        totalCount = 3,
                        addedCount = 0,
                        remainingCount = 0,
                        failedCount = 3,
                        groupWideFailureRes = R.string.group_invite_plan_group_not_admin,
                    ),
                ),
        )

    private fun largeRtlPresentation() =
        GroupInvitePlansPresentation(
            cards =
                listOf(
                    GroupInvitePlanCard(
                        planId = "plan-rtl-active",
                        phase = GroupInvitePlanPhase.PAUSED_UNDELIVERED,
                        totalCount = 6,
                        addedCount = 2,
                        remainingCount = 4,
                        failedCount = 0,
                    ),
                    GroupInvitePlanCard(
                        planId = "plan-rtl-failed",
                        phase = GroupInvitePlanPhase.PARTIAL_FAILURE,
                        totalCount = 4,
                        addedCount = 2,
                        remainingCount = 0,
                        failedCount = 2,
                        failures =
                            listOf(
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "aa01",
                                    label = "Ada Lovelace",
                                    reasonRes = R.string.group_member_skipped_no_inbox,
                                    copiesInboxInstructions = true,
                                ),
                                GroupInvitePlanFailureLine(
                                    memberIdHex = "bb02",
                                    label = "Grace Hopper",
                                    reasonRes = R.string.group_invite_plan_failed_welcome_too_large,
                                    copiesInboxInstructions = false,
                                ),
                            ),
                    ),
                ),
        )

    private companion object {
        const val TAG = "group-invite-plan-cards"
        const val PLAN_ID_SECRET = "secret-plan-id-9f8e7d"
    }
}
