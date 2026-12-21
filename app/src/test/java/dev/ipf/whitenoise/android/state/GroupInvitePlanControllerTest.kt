package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanSourceFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.AppInviteTreeModeFfi
import dev.ipf.marmotkit.EventSizeClassFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.InviteMembersResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.OversizedArtifactFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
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

/** Controller tests for durable invite-plan execution, queueing, notices, and uncertain-reply reconciliation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupInvitePlanControllerTest {
    /** Runs [block] against this fixture and clears its controller afterwards. */
    private inline fun Fixture.exercise(block: (Fixture) -> Unit) {
        try {
            block(this)
        } finally {
            controller.onCleared()
        }
    }

    /** A mixed-limit plan surfaces execution failures omitted from memberOutcomes while applying confirmed roles. */
    @Test
    fun durablePlanPartialFailureSurfacesExecutionFailureWithConfirmedAdmin() =
        runTest {
            val plan =
                testPlan(
                    status = AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES,
                    members =
                        listOf(
                            planMember(0u, PEER, initialAdmin = true, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                            planMember(
                                1u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Failed(
                                    AppInvitePlanMemberFailureFfi.EventTooLarge(
                                        OversizedArtifactFfi.WELCOME,
                                        EventSizeClassFfi.UNDER64_KIB,
                                    ),
                                ),
                            ),
                        ),
                )
            Fixture(
                planFactory = { _, _ -> plan },
                selectedOverride = { listOf(PEER) },
                outcomesOverride = { members ->
                    members.map { MemberResolutionOutcomeFfi(it, MemberResolutionStatusFfi.SELECTED, 1u) }
                },
            ).exercise { fixture ->
                fixture.state.setContactNickname(OTHER, "Carol")
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(PEER)))
                assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                assertEquals(listOf(SELF, PEER), fixture.controller.group.admins)
                val notice = fixture.state.currentPartialNotice()
                assertEquals(AppText.Resource(R.string.toast_some_members_not_added), notice?.title)
                assertEquals(
                    AppText.Resource(R.string.group_invite_plan_failed_welcome_too_large, listOf("Carol")),
                    notice?.detail,
                )
            }
        }

    /** An active multi-batch plan with MDK's ACCEPTED_PENDING disposition reports batched progress and refreshes. */
    @Test
    fun activeMultiBatchPlanRefreshesRosterAndReportsBatchedProgress() =
        runTest {
            val plan =
                testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            planMember(0u, PEER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                            planMember(1u, OTHER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Pending),
                        ),
                )
            Fixture(
                disposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                published = 1u,
                planFactory = { _, _ -> plan },
                selectedOverride = { listOf(PEER) },
                plansReader = { listOf(plan) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                assertEquals(2, fixture.snapshotReads)
                assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                assertInviteNotice(
                    fixture,
                    R.string.toast_invitation_batch_in_progress,
                    TransientNoticeKind.Information,
                )
                val activeIds =
                    fixture.controller.invitePlans
                        ?.presentation
                        ?.activeInviteeIds
                assertEquals(setOf(OTHER), activeIds)
            }
        }

    /** A re-entrant queued plan with zero commits skips an extra roster read and reports queued status. */
    @Test
    fun reentrantQueuedPlanWithZeroPublishedSkipsRosterRefreshAndReportsQueued() =
        runTest {
            val plan =
                testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members = listOf(planMember(0u, PEER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Pending)),
                )
            Fixture(
                disposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                published = 0u,
                planFactory = { _, _ -> plan },
                selectedOverride = { emptyList() },
                plansReader = { listOf(plan) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertEquals(1, fixture.snapshotReads)
                assertTrue(fixture.controller.inviteMembers(listOf(PEER)))
                assertEquals(1, fixture.snapshotReads)
                assertInviteNotice(fixture, R.string.toast_invitation_queued, TransientNoticeKind.Information)
                val activeIds =
                    fixture.controller.invitePlans
                        ?.presentation
                        ?.activeInviteeIds
                assertEquals(setOf(PEER), activeIds)
            }
        }

    /** A zero-commit COMPLETED plan where everyone was already a member succeeds quietly without throwing. */
    @Test
    fun zeroCommitCompletedAlreadyMemberPlanSucceedsWithoutThrowing() =
        runTest {
            val plan =
                testPlan(
                    status = AppInvitePlanStatusFfi.COMPLETED,
                    members =
                        listOf(planMember(0u, PEER, initialAdmin = false, AppInvitePlanMemberStatusFfi.AlreadyMember)),
                )
            Fixture(
                omitSummary = true,
                planFactory = { _, _ -> plan },
                selectedOverride = { emptyList() },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER)))
                assertInviteNotice(fixture, R.string.toast_members_already_in_group, TransientNoticeKind.Information)
                assertNull(fixture.controller.lastMutationError)
            }
        }

    /** Uncertain reply reconciliation counts matching-role active-plan invitees and refreshes the shared holder. */
    @Test
    fun uncertainReplyReconciliationTreatsActivePlanInviteesAsAccepted() =
        runTest {
            val activePlan =
                testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            planMember(0u, PEER, initialAdmin = true, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                            planMember(1u, OTHER, initialAdmin = true, AppInvitePlanMemberStatusFfi.Pending),
                        ),
                )
            Fixture(
                loseReply = true,
                selectedOverride = { listOf(PEER) },
                plansReader = { listOf(activePlan) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(
                    fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(PEER, OTHER)),
                )
                assertNull(fixture.state.currentPartialNotice())
                assertInviteNotice(fixture, R.string.toast_invitation_unconfirmed, TransientNoticeKind.Information)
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
                testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members = listOf(planMember(0u, OTHER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Pending)),
                )
            Fixture(
                loseReply = true,
                selectedOverride = { emptyList() },
                plansReader = { listOf(ordinaryPlan) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(OTHER), initialAdminRefs = listOf(OTHER)))
                assertReconciliationOutcomes(listOf("start", "failure"))
            }
        }

    /** An immediately failed persisted plan returns false so failed recipients stay staged for retry. */
    @Test
    fun immediatelyFailedPersistedPlanReturnsFalseAndReportsFailure() =
        runTest {
            val failedPlan =
                testPlan(
                    status = AppInvitePlanStatusFfi.FAILED,
                    members =
                        listOf(
                            planMember(
                                0u,
                                PEER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NotGroupAdmin),
                            ),
                        ),
                )
            Fixture(
                omitSummary = true,
                planFactory = { _, _ -> failedPlan },
                selectedOverride = { emptyList() },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(PEER)))
                val notice = fixture.state.currentPartialNotice()
                assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), notice?.title)
                assertEquals(AppText.Resource(R.string.group_invite_plan_group_not_admin), notice?.detail)
            }
        }

    /** Multiple mixed failures in a durable plan emit one concise count line instead of a stacked multi-line toast. */
    @Test
    fun durablePlanMultipleFailuresReportsConciseCountNotice() =
        runTest {
            val third = "ee".repeat(32)
            val plan =
                testPlan(
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        listOf(
                            planMember(0u, third, initialAdmin = false, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                            planMember(
                                1u,
                                PEER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NoUsableRelay),
                            ),
                            planMember(
                                2u,
                                OTHER,
                                initialAdmin = false,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.BlobUploadFailed),
                            ),
                        ),
                )
            Fixture(
                disposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                published = 1u,
                planFactory = { _, _ -> plan },
                selectedOverride = { listOf(third) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(third, PEER, OTHER)))
                val notice = fixture.state.currentPartialNotice()
                assertEquals(AppText.Resource(R.string.toast_some_members_not_added), notice?.title)
                assertEquals(AppText.Resource(R.string.group_members_not_added_count, listOf(2)), notice?.detail)
            }
        }

    /** A failed post-commit management refresh never turns an already-accepted plan invitation into a failure. */
    @Test
    fun postCommitSnapshotFailureStillReportsAcceptedPlanInvite() =
        runTest {
            var reads = 0
            Fixture(
                failSecondSnapshotRead = true,
                onSnapshotRead = { reads++ },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER)))
                assertEquals(2, reads)
                assertNull(fixture.controller.lastMutationError)
                assertInviteNotice(fixture, R.string.toast_invitation_sending, TransientNoticeKind.Confirmation)
            }
        }

    /** Verifies the active transient notice title and kind. */
    private fun assertInviteNotice(
        fixture: Fixture,
        titleRes: Int,
        kind: TransientNoticeKind,
    ) {
        val notice = fixture.state.transientNotice
        assertEquals(AppText.Resource(titleRes), notice?.title)
        assertEquals(kind, notice?.kind)
    }

    /** Verifies recorded GroupCreation reconciliation log outcomes in order. */
    private fun assertReconciliationOutcomes(outcomes: List<String>) {
        val events = ShadowLog.getLogsForTag("GroupCreation").filter { it.msg.contains("phase=reconciliation") }
        assertEquals(outcomes.size, events.size)
        outcomes.zip(events).forEach { (outcome, event) -> assertTrue(event.msg.contains("outcome=$outcome")) }
    }

    private class Fixture(
        private val loseReply: Boolean = false,
        private val disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
        private val published: UInt = 1u,
        private val omitSummary: Boolean = false,
        private val planFactory: (List<String>, List<String>) -> AppInvitePlanFfi? = { _, _ -> null },
        private val selectedOverride: ((List<String>) -> List<String>)? = null,
        private val outcomesOverride: ((List<String>) -> List<MemberResolutionOutcomeFfi>)? = null,
        private val plansReader: suspend () -> List<AppInvitePlanFfi> = { emptyList() },
        private val failSecondSnapshotRead: Boolean = false,
        private val onSnapshotRead: () -> Unit = {},
    ) {
        init {
            ShadowLog.clear()
        }

        var snapshotReads = 0
        private var current = snapshot(listOf(SELF), listOf(SELF))
        val state: WhiteNoiseAppState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { ref -> if (ref == ACCOUNT) SELF else ref },
                accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
                activeAccountRef = ACCOUNT,
                npubPresentationReader = DefaultTestNpubPresentationReader,
            )
        val controller: ConversationController =
            ConversationController(
                appState = state,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupSnapshotReader = { _, _ ->
                    snapshotReads++
                    onSnapshotRead()
                    if (failSecondSnapshotRead && snapshotReads >= 2) error("local snapshot read failed")
                    current
                },
                initialAdminInviteWriter = { _, _, members, admins ->
                    val selected = selectedOverride?.invoke(members) ?: members
                    current = snapshot(listOf(SELF) + selected, listOf(SELF) + admins.filter(selected::contains))
                    if (loseReply) error("native response lost after commit")
                    nativeInviteResult(members, selected)
                },
                invitePlansReader = { _, _ -> plansReader() },
            )

        /** Builds the native plan-invite report for the requested subset. */
        private fun nativeInviteResult(
            members: List<String>,
            selected: List<String>,
        ): InviteMembersWithPlanResultFfi {
            val plan = planFactory(members, selected)
            val summary =
                if (omitSummary) {
                    null
                } else {
                    SendSummaryFfi(
                        published,
                        emptyList(),
                        disposition,
                        SendMaintenanceDispositionFfi.READY,
                    ).takeIf { selected.isNotEmpty() || plan != null }
                }
            val planMemberIds =
                plan
                    ?.members
                    ?.mapTo(HashSet()) { it.accountIdHex }
                    .orEmpty()
            val outcomes =
                outcomesOverride?.invoke(members)
                    ?: members.map { member ->
                        if (member in selected || member in planMemberIds) {
                            MemberResolutionOutcomeFfi(member, MemberResolutionStatusFfi.SELECTED, 1u)
                        } else {
                            MemberResolutionOutcomeFfi(member, MemberResolutionStatusFfi.MISSING_KEY_PACKAGE, 0u)
                        }
                    }
            return InviteMembersWithPlanResultFfi(InviteMembersResultFfi(summary, outcomes), plan)
        }
    }

    private companion object {
        const val ACCOUNT = "alice"
        val SELF = ConversationTimelineTestIds.ACCOUNT_ID
        val PEER = "cc".repeat(32)
        val OTHER = "dd".repeat(32)

        /** Builds a minimal durable invite plan fixture. */
        fun testPlan(
            status: AppInvitePlanStatusFfi,
            members: List<AppInvitePlanMemberFfi>,
        ) = AppInvitePlanFfi(
            planId = "plan-1",
            groupIdHex = ConversationTimelineTestIds.GROUP_ID,
            source = AppInvitePlanSourceFfi.INVITE,
            status = status,
            heldReason = null,
            createdAtMs = 1_700_000_000_000uL,
            updatedAtMs = 1_700_000_001_000uL,
            nextAttemptAtMs = 0uL,
            retryAttempts = 0u,
            directoryIncompleteAttempts = 0u,
            nextBatchSeq = 1uL,
            inFlight = null,
            pendingBatches = emptyList(),
            terminalFailureKind = null,
            members = members,
        )

        /** Builds one plan member fixture. */
        fun planMember(
            position: UInt,
            accountIdHex: String,
            initialAdmin: Boolean,
            status: AppInvitePlanMemberStatusFfi,
        ) = AppInvitePlanMemberFfi(
            position = position,
            accountIdHex = accountIdHex,
            initialAdmin = initialAdmin,
            treeMode = AppInviteTreeModeFfi.INLINE,
            status = status,
            updatedAtMs = 1_700_000_001_000uL,
        )

        /** Builds a conversation snapshot with the given members and admins. */
        fun snapshot(
            ids: List<String>,
            admins: List<String>,
        ): GroupConversationSnapshotFfi {
            val group = conversationTimelineTestGroup().copy(admins = admins)
            val details =
                GroupDetailsFfi(
                    group,
                    ids.map { id ->
                        GroupMemberDetailsFfi(
                            id,
                            ACCOUNT.takeIf { id == SELF },
                            id == SELF,
                            id in admins,
                            id == SELF,
                            "npub-$id",
                            null,
                        )
                    },
                    AppGroupMlsStateFfi(
                        group.groupIdHex,
                        group.protocolProfile,
                        GroupLifecycleStateFfi.STABLE,
                        0uL,
                        ids.size.toUInt(),
                        false,
                        emptyList(),
                        false,
                        false,
                        disbandingBlockers = emptyList(),
                        disbandRequest = null,
                    ),
                )
            val management =
                GroupManagementStateFfi(
                    myAccountIdHex = SELF,
                    isSelfAdmin = SELF in admins,
                    isLastAdmin = admins == listOf(SELF),
                    canInvite = SELF in admins,
                    canLeave = SELF !in admins,
                    requiresSelfDemoteBeforeLeave = SELF in admins,
                    leaveRequestPending = false,
                    leaveRequestedAtMs = null,
                    leaveBlocked = false,
                    canCancelLeave = false,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    disbandingEnabled = false,
                    disbanding = false,
                    canEnableDisbanding = false,
                    canDisband = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    memberActions = emptyList(),
                )
            return GroupConversationSnapshotFfi(details, management)
        }
    }
}
