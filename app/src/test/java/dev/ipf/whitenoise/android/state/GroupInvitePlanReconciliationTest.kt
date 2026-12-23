package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableState
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Reconciliation and account-fencing tests for durable invite plans on uncertain native replies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupInvitePlanReconciliationTest {
    /** Runs [block] against this fixture and clears its controller afterwards. */
    private inline fun GroupInvitePlanTestFixture.exercise(block: (GroupInvitePlanTestFixture) -> Unit) {
        try {
            block(this)
        } finally {
            controller.onCleared()
        }
    }

    /** Uncertain reply reconciliation counts matching-role active-plan invitees and refreshes the shared holder. */
    @Test
    fun uncertainReplyReconciliationTreatsActivePlanInviteesAsAccepted() =
        runTest {
            val activePlan =
                GroupInvitePlanControllerTest.testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                PEER,
                                initialAdmin = true,
                                AppInvitePlanMemberStatusFfi.Confirmed("c1"),
                            ),
                            GroupInvitePlanControllerTest.planMember(
                                1u,
                                OTHER,
                                initialAdmin = true,
                                AppInvitePlanMemberStatusFfi.Pending,
                            ),
                        ),
                )
            var currentPlans: List<AppInvitePlanFfi> = emptyList()
            GroupInvitePlanTestFixture(
                loseReply = true,
                selectedOverride = { listOf(PEER) },
                onInviteAttempt = { currentPlans = listOf(activePlan) },
                plansReader = { currentPlans },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(
                    fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(PEER, OTHER)),
                )
                assertNull(fixture.state.currentPartialNotice())
                assertEquals(
                    AppText.Resource(R.string.toast_invitation_unconfirmed),
                    fixture.state.transientNotice?.title,
                )
                val activeIds =
                    fixture.controller.invitePlans
                        ?.presentation
                        ?.activeInviteeIds
                assertEquals(setOf(OTHER), activeIds)
                assertReconciliationOutcomes(listOf("start", "success"))
            }
        }

    /** An earlier ordinary-member active plan cannot satisfy reconciliation for an uncertain initial-admin invite. */
    @Test
    fun uncertainAdminInviteDoesNotAcceptEarlierOrdinaryQueuedPlan() =
        runTest {
            val ordinaryPlan =
                GroupInvitePlanControllerTest.testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Pending,
                            ),
                        ),
                )
            var currentPlans: List<AppInvitePlanFfi> = emptyList()
            GroupInvitePlanTestFixture(
                loseReply = true,
                selectedOverride = { emptyList() },
                onInviteAttempt = { currentPlans = listOf(ordinaryPlan) },
                plansReader = { currentPlans },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(OTHER), initialAdminRefs = listOf(OTHER)))
                assertReconciliationOutcomes(listOf("start", "failure"))
            }
        }

    /** An earlier initial-admin active plan cannot satisfy reconciliation for an uncertain ordinary-member invite. */
    @Test
    fun uncertainOrdinaryInviteDoesNotAcceptEarlierInitialAdminQueuedPlan() =
        runTest {
            val adminPlan =
                GroupInvitePlanControllerTest.testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                OTHER,
                                initialAdmin = true,
                                AppInvitePlanMemberStatusFfi.Pending,
                            ),
                        ),
                )
            var currentPlans: List<AppInvitePlanFfi> = emptyList()
            GroupInvitePlanTestFixture(
                loseReply = true,
                selectedOverride = { emptyList() },
                onInviteAttempt = { currentPlans = listOf(adminPlan) },
                plansReader = { currentPlans },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(OTHER)))
                assertReconciliationOutcomes(listOf("start", "failure"))
            }
        }

    /** A pre-existing active plan with the same role cannot satisfy reconciliation for a failed new attempt. */
    @Test
    fun uncertainInviteDoesNotAcceptPreExistingQueuedPlanWithSameRole() =
        runTest {
            val preExistingPlan =
                GroupInvitePlanControllerTest.testPlan(
                    id = "plan-old",
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Pending,
                            ),
                        ),
                )
            GroupInvitePlanTestFixture(
                loseReply = true,
                selectedOverride = { emptyList() },
                plansReader = { listOf(preExistingPlan) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(OTHER)))
                assertReconciliationOutcomes(listOf("start", "failure"))
            }
        }

    /** When a plan settles a member between the initial roster read and the plan read, reconciliation re-checks. */
    @Test
    fun uncertainReplyReconciliationRechecksRosterWhenPlanSettledBetweenReads() =
        runTest {
            val settledPlan =
                GroupInvitePlanControllerTest.testPlan(
                    status = AppInvitePlanStatusFfi.COMPLETED,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                PEER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Confirmed("c1"),
                            ),
                            GroupInvitePlanControllerTest.planMember(
                                1u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Confirmed("c2"),
                            ),
                        ),
                )
            var currentPlans: List<AppInvitePlanFfi> = emptyList()
            lateinit var fixture: GroupInvitePlanTestFixture
            fixture =
                GroupInvitePlanTestFixture(
                    loseReply = true,
                    selectedOverride = { listOf(PEER) },
                    onInviteAttempt = { currentPlans = listOf(settledPlan) },
                    plansReader = {
                        if (currentPlans.isNotEmpty()) {
                            // Batch 2 lands on the authoritative roster between initial roster read and plan read.
                            fixture.publishRoster(listOf(SELF, PEER, OTHER), listOf(SELF))
                        }
                        currentPlans
                    },
                )
            fixture.exercise {
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                assertEquals(3, fixture.snapshotReads)
                assertNull(fixture.state.currentPartialNotice())
                assertEquals(
                    AppText.Resource(R.string.toast_invitation_unconfirmed),
                    fixture.state.transientNotice?.title,
                )
                assertReconciliationOutcomes(listOf("start", "success"))
            }
        }

    /** Switching active accounts before an invite finishes suppresses stale notices and keeps per-account nicknames. */
    @Test
    fun accountSwitchBeforeInviteResultSuppressesStaleTransientNotice() =
        runTest {
            val plan =
                GroupInvitePlanControllerTest.testPlan(
                    status = AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES,
                    members =
                        listOf(
                            GroupInvitePlanControllerTest.planMember(
                                0u,
                                PEER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Confirmed("c1"),
                            ),
                            GroupInvitePlanControllerTest.planMember(
                                1u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NoUsableRelay),
                            ),
                        ),
                )
            lateinit var fixture: GroupInvitePlanTestFixture
            fixture =
                GroupInvitePlanTestFixture(
                    planFactory = { _, _ -> plan },
                    selectedOverride = { listOf(PEER) },
                    onInviteAttempt = { switchActiveAccount(fixture.state, "bob") },
                    plansReader = { listOf(plan) },
                )
            fixture.exercise {
                fixture.state.saveContactPrivateDetails(ACCOUNT, OTHER, "AliceCarol", "", ContactPictureChange.Keep) {
                    true
                }
                fixture.state.saveContactPrivateDetails("bob", OTHER, "BobCarol", "", ContactPictureChange.Keep) {
                    true
                }
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                assertNull(fixture.state.transientNotice)
                assertNull(fixture.state.currentPartialNotice())
                // Even if activeAccountRef is bob, inviteeLabelLookup for alice resolves alice's nickname.
                val lookup =
                    inviteeLabelLookup(
                        fixture.state,
                        failed = listOf(OTHER),
                        cohort = listOf(OTHER),
                        accountRef = ACCOUNT,
                    )
                assertEquals("AliceCarol", lookup.displayName(OTHER))
            }
        }

    /** Switches [state]'s active account via its Compose state delegate to simulate an in-flight account switch. */
    @Suppress("UNCHECKED_CAST")
    private fun switchActiveAccount(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("activeAccountRef\$delegate")
        field.isAccessible = true
        (field.get(state) as MutableState<String?>).value = account
    }

    /** Verifies recorded GroupCreation reconciliation log outcomes in order. */
    private fun assertReconciliationOutcomes(outcomes: List<String>) {
        val events = ShadowLog.getLogsForTag("GroupCreation").filter { it.msg.contains("phase=reconciliation") }
        assertEquals(outcomes.size, events.size)
        outcomes.zip(events).forEach { (outcome, event) -> assertTrue(event.msg.contains("outcome=$outcome")) }
    }

    private companion object {
        const val ACCOUNT = GroupInvitePlanControllerTest.ACCOUNT
        val SELF = GroupInvitePlanControllerTest.SELF
        val PEER = GroupInvitePlanControllerTest.PEER
        val OTHER = GroupInvitePlanControllerTest.OTHER
    }
}
