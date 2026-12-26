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
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.InviteMembersResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.OversizedArtifactFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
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

/** Controller tests for durable invite-plan execution, queueing, and concise notices. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupInvitePlanControllerTest {
    /** Runs [block] against this fixture and clears its controller afterwards. */
    private inline fun GroupInvitePlanTestFixture.exercise(block: (GroupInvitePlanTestFixture) -> Unit) {
        try {
            block(this)
        } finally {
            controller.onCleared()
        }
    }

    /** Cancels a single target while the lock is held and checks the native command retains the other target. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancelDuringCommitLockWaitKeepsOnlyTheOtherReviewedRecipient() =
        runTest {
            val attempted = CompletableDeferred<Pair<List<String>, List<String>>>()
            val finishNative = CompletableDeferred<Unit>()
            GroupInvitePlanTestFixture(
                beforeInvite = { members, admins, _ ->
                    attempted.complete(members to admins)
                    finishNative.await()
                },
            ).exercise { fixture ->
                val releaseLock = CompletableDeferred<Unit>()
                val lockHeld = CompletableDeferred<Unit>()
                val holder =
                    launch {
                        fixture.state.withGroupCommitLock(ACCOUNT, ConversationTimelineTestIds.GROUP_ID) {
                            lockHeld.complete(Unit)
                            releaseLock.await()
                        }
                    }
                try {
                    lockHeld.await()
                    assertTrue(fixture.controller.refreshManagementState())
                    val submission =
                        async {
                            fixture.controller.inviteMembers(listOf(PEER, OTHER), addAsAdmin = true, onAdmitted = {})
                        }
                    runCurrent()
                    assertEquals(listOf(PEER, OTHER), fixture.controller.pendingInviteMemberRefs)
                    assertFalse(attempted.isCompleted)
                    assertTrue(fixture.controller.cancelPendingInvite(PEER))
                    assertEquals(listOf(OTHER), fixture.controller.pendingInviteMemberRefs)
                    releaseLock.complete(Unit)
                    assertEquals(listOf(OTHER) to listOf(OTHER), attempted.await())
                    assertFalse(fixture.controller.cancelPendingInvite(OTHER))
                    finishNative.complete(Unit)
                    assertTrue(submission.await())
                    assertEquals(listOf(SELF, OTHER), fixture.controller.members.map { it.memberIdHex })
                } finally {
                    releaseLock.complete(Unit)
                    finishNative.complete(Unit)
                    holder.join()
                }
            }
        }

    /** A switch that fails leaves the waiting invitation in its place, ahead of one confirmed afterwards. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun aFailedAccountSwitchKeepsTheWaitingInviteAheadOfALaterOne() =
        runTest {
            val attempts = mutableListOf<List<String>>()
            GroupInvitePlanTestFixture(beforeInvite = { members, _, _ -> attempts.add(members) }).exercise { fixture ->
                assertTrue(fixture.controller.refreshManagementState())
                val releaseLock = CompletableDeferred<Unit>()
                val lockHeld = CompletableDeferred<Unit>()
                launch {
                    fixture.state.withGroupCommitLock(ACCOUNT, ConversationTimelineTestIds.GROUP_ID) {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
                try {
                    lockHeld.await()
                    val waiting = async { fixture.controller.inviteMembers(listOf(PEER), onAdmitted = {}) }
                    runCurrent()
                    assertEquals(listOf(PEER), fixture.controller.pendingInviteMemberRefs)
                    val failedSwitch = fixture.state.accountSwitchHandoff.beginRequest("bob")
                    fixture.state.accountSwitchHandoff.finishRequest(failedSwitch)
                    assertEquals(ACCOUNT, fixture.state.activeAccountRef)
                    assertEquals(listOf(PEER), fixture.controller.pendingInviteMemberRefs)
                    val later = async { fixture.controller.inviteMembers(listOf(OTHER), onAdmitted = {}) }
                    runCurrent()
                    assertEquals(listOf(PEER, OTHER), fixture.controller.pendingInviteMemberRefs)
                    releaseLock.complete(Unit)
                    assertTrue(waiting.await())
                    assertTrue(later.await())
                    assertEquals(listOf(listOf(PEER), listOf(OTHER)), attempts)
                } finally {
                    releaseLock.complete(Unit)
                }
            }
        }

    /** Keeps eligible recipients and their reviewed roles after fresh membership already covers one peer. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun refreshedRosterSkipsExistingRecipientAndStillHandsOffTheRestWithTheirReviewedRole() =
        runTest {
            val first = "ee".repeat(32)
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val attempts = mutableListOf<Pair<List<String>, List<String>>>()
            GroupInvitePlanTestFixture(
                beforeInvite = { members, admins, _ ->
                    attempts.add(members to admins)
                    if (members == listOf(first)) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                },
            ).exercise { fixture ->
                assertTrue(fixture.controller.refreshManagementState())
                val earlier = async { fixture.controller.inviteMembers(listOf(first)) }
                try {
                    firstEntered.await()
                    val later =
                        async {
                            fixture.controller.inviteMembers(listOf(PEER, OTHER), addAsAdmin = true, onAdmitted = {})
                        }
                    runCurrent()
                    assertEquals(listOf(first, PEER, OTHER), fixture.controller.pendingInviteMemberRefs)
                    fixture.publishRoster(listOf(SELF, PEER), listOf(SELF))
                    releaseFirst.complete(Unit)
                    assertTrue(earlier.await())
                    assertTrue(later.await())
                    assertEquals(listOf(listOf(first) to emptyList(), listOf(OTHER) to listOf(OTHER)), attempts)
                    assertEquals(listOf(SELF, PEER, first, OTHER), fixture.controller.members.map { it.memberIdHex })
                    assertEquals(listOf(SELF, OTHER), fixture.controller.group.admins)
                } finally {
                    releaseFirst.complete(Unit)
                }
            }
        }

    /** Verifies a changed roster leaves the consent unapplied and reports a stale action to the original owner. */
    @Test
    fun aLateRosterRefusalExplainsTheFailureAndCannotSpendConsentOnASubset() =
        runTest {
            var beforeRetry: suspend (GroupPlanInviteAdmission) -> Unit = {}
            var attempts = 0
            GroupInvitePlanTestFixture(
                beforeInvite = { members, admins, admission ->
                    attempts++
                    assertEquals(listOf(PEER, OTHER), members)
                    assertEquals(listOf(OTHER), admins)
                    beforeRetry(admission)
                },
            ).exercise { fixture ->
                assertTrue(fixture.controller.refreshManagementState())
                beforeRetry = { throw GroupChangeDeclinedException(MarmotKitException.GroupCatchingUp("fixture")) }
                assertFalse(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(OTHER)))
                assertNull(fixture.controller.lastMutationError)
                beforeRetry = { admission ->
                    fixture.publishRoster(listOf(SELF, PEER), listOf(SELF))
                    admission.recheckBeforeAcknowledgement()
                    error("Changed targets reached acknowledgement")
                }
                assertFalse(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(OTHER)))
                assertEquals(2, attempts)
                assertEquals(
                    AppText.Resource(R.string.toast_group_roster_changed),
                    fixture.controller.lastMutationError?.message,
                )
                assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                assertTrue(fixture.controller.pendingInviteMemberRefs.isEmpty())
            }
        }

    /** A group that cannot be read again after the device question asks the user to try again. */
    @Test
    fun anUnreadableGroupAfterTheQuestionAsksToTryAgain() =
        runTest {
            var readable = true
            GroupInvitePlanTestFixture(
                onSnapshotRead = { check(readable) { "local snapshot read failed" } },
                beforeInvite = { _, _, admission ->
                    readable = false
                    admission.recheckBeforeAcknowledgement()
                    error("An unread group reached acknowledgement")
                },
            ).exercise { fixture ->
                assertTrue(fixture.controller.refreshManagementState())
                assertFalse(fixture.controller.inviteMembers(listOf(PEER)))
                assertEquals(
                    AppText.Resource(R.string.error_try_again),
                    fixture.controller.lastMutationError?.message,
                )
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
            GroupInvitePlanTestFixture(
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
            GroupInvitePlanTestFixture(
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

    /** A chat send waits for the roster refresh, then enters its publisher while the plan card is still loading. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun chatSendEntersPublisherWhileInvitePlanRefreshWaits() =
        runTest {
            val rosterRefreshStarted = CompletableDeferred<Unit>()
            val releaseRosterRefresh = CompletableDeferred<Unit>()
            val planRefreshStarted = CompletableDeferred<Unit>()
            val releasePlanRefresh = CompletableDeferred<Unit>()
            val sendEnteredPublisher = CompletableDeferred<Unit>()
            inviteFixtureWithPendingBatch(
                onRosterRefresh = {
                    rosterRefreshStarted.complete(Unit)
                    releaseRosterRefresh.await()
                },
                onPlanRefresh = {
                    planRefreshStarted.complete(Unit)
                    releasePlanRefresh.await()
                },
                onSend = { sendEnteredPublisher.complete(Unit) },
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                val invitation = async { fixture.controller.inviteMembers(listOf(PEER, OTHER)) }
                try {
                    rosterRefreshStarted.await()
                    val send = launch { fixture.controller.send("hello") }
                    runCurrent()
                    assertFalse("Send must wait for the roster refresh", sendEnteredPublisher.isCompleted)
                    releaseRosterRefresh.complete(Unit)
                    planRefreshStarted.await()
                    runCurrent()
                    assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                    assertTrue(fixture.controller.invitationInFlight)
                    assertFalse(fixture.controller.inviteMembers(listOf(OTHER)))
                    assertTrue(
                        "Send must reach its publisher while the plan read is held",
                        sendEnteredPublisher.isCompleted,
                    )
                    assertFalse(invitation.isCompleted)
                    releasePlanRefresh.complete(Unit)
                    assertTrue(invitation.await())
                    val activeIds =
                        fixture.controller.invitePlans
                            ?.presentation
                            ?.activeInviteeIds
                    assertEquals(setOf(OTHER), activeIds)
                    send.join()
                } finally {
                    releaseRosterRefresh.complete(Unit)
                    releasePlanRefresh.complete(Unit)
                }
            }
        }

    /** A partial invite whose roster and plan refreshes can be controlled independently after the first commit. */
    private fun inviteFixtureWithPendingBatch(
        onRosterRefresh: suspend () -> Unit,
        onPlanRefresh: suspend () -> Unit,
        onSend: () -> Unit,
    ): GroupInvitePlanTestFixture {
        val plan =
            testPlan(
                status = AppInvitePlanStatusFfi.ACTIVE,
                members =
                    listOf(
                        planMember(0u, PEER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                        planMember(1u, OTHER, initialAdmin = false, AppInvitePlanMemberStatusFfi.Pending),
                    ),
            )
        var inviteCommitted = false
        return GroupInvitePlanTestFixture(
            planFactory = { _, _ -> plan.also { inviteCommitted = true } },
            selectedOverride = { listOf(PEER) },
            onSnapshotRead = { if (inviteCommitted) onRosterRefresh() },
            plansReader = {
                if (inviteCommitted) {
                    onPlanRefresh()
                    listOf(plan)
                } else {
                    emptyList()
                }
            },
            textPublisher = { _, _, _, _ ->
                onSend()
                pendingLocalSend()
            },
        )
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
            GroupInvitePlanTestFixture(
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
            GroupInvitePlanTestFixture(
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
            GroupInvitePlanTestFixture(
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
            GroupInvitePlanTestFixture(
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
            GroupInvitePlanTestFixture(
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
        fixture: GroupInvitePlanTestFixture,
        titleRes: Int,
        kind: TransientNoticeKind,
    ) {
        val notice = fixture.state.transientNotice
        assertEquals(AppText.Resource(titleRes), notice?.title)
        assertEquals(kind, notice?.kind)
    }

    internal companion object {
        const val ACCOUNT = "alice"
        val SELF = ConversationTimelineTestIds.ACCOUNT_ID
        val PEER = "cc".repeat(32)
        val OTHER = "dd".repeat(32)

        /** Builds a minimal durable invite plan fixture. */
        fun testPlan(
            id: String = "plan-1",
            status: AppInvitePlanStatusFfi,
            members: List<AppInvitePlanMemberFfi>,
        ) = AppInvitePlanFfi(
            planId = id,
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
                        encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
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

/** Shared controller fixture for durable invite-plan execution and reconciliation tests. */
internal class GroupInvitePlanTestFixture(
    private val loseReply: Boolean = false,
    private val disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
    private val published: UInt = 1u,
    private val omitSummary: Boolean = false,
    private val planFactory: (List<String>, List<String>) -> AppInvitePlanFfi? = { _, _ -> null },
    private val selectedOverride: ((List<String>) -> List<String>)? = null,
    private val outcomesOverride: ((List<String>) -> List<MemberResolutionOutcomeFfi>)? = null,
    private val onInviteAttempt: () -> Unit = {},
    private val beforeInvite: suspend (List<String>, List<String>, GroupPlanInviteAdmission) -> Unit = { _, _, _ -> },
    private val plansReader: suspend () -> List<AppInvitePlanFfi> = { emptyList() },
    private val failSecondSnapshotRead: Boolean = false,
    private val onSnapshotRead: suspend () -> Unit = {},
    textPublisher: (suspend (String?, String, String, String) -> SendSummaryFfi)? = null,
) {
    init {
        ShadowLog.clear()
    }

    var snapshotReads = 0
    private var current =
        GroupInvitePlanControllerTest.snapshot(
            listOf(GroupInvitePlanControllerTest.SELF),
            listOf(GroupInvitePlanControllerTest.SELF),
        )

    /** Updates the authoritative snapshot returned by subsequent management reads. */
    fun publishRoster(
        ids: List<String>,
        admins: List<String>,
    ) {
        current = GroupInvitePlanControllerTest.snapshot(ids, admins)
    }

    val state: WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ref ->
                if (ref == GroupInvitePlanControllerTest.ACCOUNT) GroupInvitePlanControllerTest.SELF else ref
            },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        GroupInvitePlanControllerTest.ACCOUNT,
                        GroupInvitePlanControllerTest.SELF,
                        true,
                        false,
                        false,
                        true,
                        false,
                    ),
                    AccountSummaryFfi("bob", "bb".repeat(32), false, false, false, true, false),
                ),
            activeAccountRef = GroupInvitePlanControllerTest.ACCOUNT,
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
            initialAdminInviteWriter = { _, _, members, admins, admission ->
                onInviteAttempt()
                beforeInvite(members, admins, admission)
                val selected = selectedOverride?.invoke(members) ?: members
                current =
                    GroupInvitePlanControllerTest.snapshot(
                        (current.details.members.map { it.memberIdHex } + selected).distinct(),
                        (current.details.group.admins + admins.filter(selected::contains)).distinct(),
                    )
                if (loseReply) error("native response lost after commit")
                nativeInviteResult(members, selected)
            },
            invitePlansReader = { _, _ -> plansReader() },
            textPublisher = textPublisher,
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
