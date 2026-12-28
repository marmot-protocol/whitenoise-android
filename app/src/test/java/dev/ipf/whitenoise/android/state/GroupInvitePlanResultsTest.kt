package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanSourceFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.AppInviteTreeModeFfi
import dev.ipf.marmotkit.EventSizeClassFfi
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for durable invite-plan acceptance, failure merging, and typed failure mapping. */
class GroupInvitePlanResultsTest {
    /** Any persisted durable plan is accepted by MDK even when no single commit summary was returned. */
    @Test
    fun requireAcceptedPlanInviteNeverThrowsWhenPlanIsPersisted() {
        for (status in AppInvitePlanStatusFfi.entries) {
            val reply = InviteMembersWithPlanResultFfi(InviteMembersResultFfi(null, emptyList()), plan(status))
            assertSame(reply, reply.requireAcceptedPlanInvite())
        }
    }

    /** Only a reply with neither a plan nor a commit summary throws the selection failure. */
    @Test
    fun requireAcceptedPlanInviteThrowsSelectionFailureWithoutPlanOrSummary() {
        val reply =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    summary = null,
                    memberOutcomes =
                        listOf(
                            MemberResolutionOutcomeFfi(
                                ALICE,
                                MemberResolutionStatusFfi.MISSING_INBOX_ROUTE,
                                0u,
                            ),
                        ),
                ),
                plan = null,
            )
        val failure = runCatching { reply.requireAcceptedPlanInvite() }.exceptionOrNull()
        assertTrue(failure is MarmotKitException.MissingMemberInboxRoute)

        val multiReply =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    summary = null,
                    memberOutcomes =
                        listOf(
                            MemberResolutionOutcomeFfi(ALICE, MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u),
                            MemberResolutionOutcomeFfi(BOB, MemberResolutionStatusFfi.MISSING_KEY_PACKAGE, 0u),
                        ),
                ),
                plan = null,
            )
        val multiFailure = runCatching { multiReply.requireAcceptedPlanInvite() }.exceptionOrNull()
        assertTrue(multiFailure is NoGroupMembersSelectedException)
    }

    /** Acceptance preserves MDK's summary disposition (including COMPLETION_UNKNOWN) and queues summaryless plans. */
    @Test
    fun inviteAcceptanceFollowsPlanStatusAndSummaryDisposition() {
        val queuedWithZeroPublished =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    SendSummaryFfi(
                        0u,
                        emptyList(),
                        SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        SendMaintenanceDispositionFfi.READY,
                    ),
                    emptyList(),
                ),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertEquals(InviteAcceptance.QUEUED, queuedWithZeroPublished.inviteAcceptance())

        val queuedWithoutSummary =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(null, emptyList()),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertEquals(InviteAcceptance.QUEUED, queuedWithoutSummary.inviteAcceptance())

        val heldUncertain =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    SendSummaryFfi(
                        0u,
                        emptyList(),
                        SendAcceptDispositionFfi.COMPLETION_UNKNOWN,
                        SendMaintenanceDispositionFfi.READY,
                    ),
                    emptyList(),
                ),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertEquals(InviteAcceptance.UNCONFIRMED, heldUncertain.inviteAcceptance())

        val activePublished =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    SendSummaryFfi(
                        1u,
                        emptyList(),
                        SendAcceptDispositionFfi.PUBLISHED,
                        SendMaintenanceDispositionFfi.READY,
                    ),
                    emptyList(),
                ),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertEquals(InviteAcceptance.SENDING, activePublished.inviteAcceptance())
    }

    /** Roster refresh and success flags follow published batch count and terminal plan status. */
    @Test
    fun changedRosterAndSucceededFollowPlanStatusAndPublishedCount() {
        val queuedZeroPublished =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    SendSummaryFfi(
                        0u,
                        emptyList(),
                        SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        SendMaintenanceDispositionFfi.READY,
                    ),
                    emptyList(),
                ),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertFalse(queuedZeroPublished.changedRoster)
        assertTrue(queuedZeroPublished.succeeded)

        val activePublished =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(
                    SendSummaryFfi(
                        1u,
                        emptyList(),
                        SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        SendMaintenanceDispositionFfi.READY,
                    ),
                    emptyList(),
                ),
                plan(AppInvitePlanStatusFfi.ACTIVE),
            )
        assertTrue(activePublished.changedRoster)
        assertTrue(activePublished.succeeded)

        val completedWithoutSummary =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(null, emptyList()),
                plan(AppInvitePlanStatusFfi.COMPLETED),
            )
        assertTrue(completedWithoutSummary.changedRoster)
        assertTrue(completedWithoutSummary.succeeded)

        val failedPlan =
            InviteMembersWithPlanResultFfi(
                InviteMembersResultFfi(null, emptyList()),
                plan(AppInvitePlanStatusFfi.FAILED),
            )
        assertTrue(failedPlan.changedRoster)
        assertFalse(failedPlan.succeeded)
    }

    /** Cohort deduplication prevents spurious npub suffixes when one invitee appears in both plan and outcomes. */
    @Test
    fun inviteeLabelsDeduplicatesCohortByAccountIdAcrossPlanAndOutcomes() {
        val names = mapOf(ALICE to "Alex", BOB to "Alex", CAROL to "Sam")
        val shortKeys = mapOf(ALICE to "npub1aaa", BOB to "npub1bbb", CAROL to "npub1ccc")
        val samePersonRepeated = listOf(ALICE, ALICE.uppercase(), CAROL)
        assertEquals(
            listOf("Alex"),
            inviteeLabels(
                failed = listOf(ALICE),
                cohort = samePersonRepeated,
                shortKey = { shortKeys[planMemberKey(it)].orEmpty() },
                displayName = { names[planMemberKey(it)].orEmpty() },
            ),
        )
        val twoDistinctPeople = listOf(ALICE, ALICE.uppercase(), BOB)
        assertEquals(
            listOf("Alex (npub1aaa)", "Alex (npub1bbb)"),
            inviteeLabels(
                failed = listOf(ALICE, BOB),
                cohort = twoDistinctPeople,
                shortKey = { shortKeys[planMemberKey(it)].orEmpty() },
                displayName = { names[planMemberKey(it)].orEmpty() },
            ),
        )
    }

    /** Plan execution failures and pre-plan skips merge case-insensitively without dropping either source. */
    @Test
    fun mergedInvitePlanFailuresCombinesPlanFailuresAndPrePlanSkipsWithoutDuplicates() {
        val plan =
            plan(
                status = AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES,
                members =
                    listOf(
                        member(
                            1u,
                            BOB.uppercase(),
                            AppInvitePlanMemberStatusFfi.Failed(
                                AppInvitePlanMemberFailureFfi.EventTooLarge(
                                    OversizedArtifactFfi.WELCOME,
                                    EventSizeClassFfi.UNDER64_KIB,
                                ),
                            ),
                        ),
                        member(
                            0u,
                            ALICE,
                            AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.MissingInboxRoute),
                        ),
                    ),
            )
        val outcomes =
            listOf(
                MemberResolutionOutcomeFfi(ALICE.uppercase(), MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u),
                MemberResolutionOutcomeFfi(BOB, MemberResolutionStatusFfi.SELECTED, 1u),
                MemberResolutionOutcomeFfi(CAROL, MemberResolutionStatusFfi.INCOMPLETE, 0u),
                MemberResolutionOutcomeFfi(DAVE, MemberResolutionStatusFfi.SELECTED, 1u),
            )
        val merged = mergedInvitePlanFailures(plan, outcomes)
        assertEquals(listOf(ALICE, BOB.uppercase(), CAROL), merged.map { it.invitee.accountIdHex })
        assertEquals(
            listOf(
                R.string.group_member_skipped_no_inbox,
                R.string.group_invite_plan_failed_welcome_too_large,
                R.string.group_member_skipped_lookup_incomplete,
            ),
            merged.map { it.invitee.reasonRes },
        )
        assertEquals(listOf(true, false, false), merged.map { it.missingInboxRoute })
    }

    /** Every typed MDK member failure maps to its exact resource, group-wide flag, and inbox-instructions flag. */
    @Test
    fun everyMdkMemberFailureVariantMapsToExpectedReasonAndFlags() {
        val cases =
            listOf(
                AppInvitePlanMemberFailureFfi.MissingKeyPackage to
                    Triple(R.string.group_member_skipped_not_ready, null, false),
                AppInvitePlanMemberFailureFfi.ObsoleteKeyPackage to
                    Triple(R.string.group_member_skipped_update_needed, null, false),
                AppInvitePlanMemberFailureFfi.InvalidKeyPackage to
                    Triple(R.string.group_member_skipped_not_ready, null, false),
                AppInvitePlanMemberFailureFfi.IncompatibleKeyPackage to
                    Triple(R.string.group_member_skipped_update_needed, null, false),
                AppInvitePlanMemberFailureFfi.MissingInboxRoute to
                    Triple(R.string.group_member_skipped_no_inbox, null, true),
                AppInvitePlanMemberFailureFfi.DirectoryLookupIncomplete to
                    Triple(R.string.group_member_skipped_lookup_incomplete, null, false),
                AppInvitePlanMemberFailureFfi.EventTooLarge(
                    OversizedArtifactFfi.WELCOME,
                    EventSizeClassFfi.FROM64_TO128_KIB,
                ) to Triple(R.string.group_invite_plan_failed_welcome_too_large, null, false),
                AppInvitePlanMemberFailureFfi.EventTooLarge(
                    OversizedArtifactFfi.COMMIT,
                    EventSizeClassFfi.FROM128_TO256_KIB,
                ) to Triple(R.string.group_invite_plan_failed_event_too_large, null, false),
                AppInvitePlanMemberFailureFfi.NotGroupAdmin to
                    Triple(
                        R.string.group_invite_plan_failed_not_admin,
                        R.string.group_invite_plan_group_not_admin,
                        false,
                    ),
                AppInvitePlanMemberFailureFfi.GroupTerminal to
                    Triple(
                        R.string.group_invite_plan_failed_group_unavailable,
                        R.string.group_invite_plan_group_unavailable,
                        false,
                    ),
                AppInvitePlanMemberFailureFfi.GroupUnavailable to
                    Triple(
                        R.string.group_invite_plan_failed_group_unavailable,
                        R.string.group_invite_plan_group_unavailable,
                        false,
                    ),
                AppInvitePlanMemberFailureFfi.NoUsableRelay to
                    Triple(R.string.group_invite_plan_failed_no_relay, null, false),
                AppInvitePlanMemberFailureFfi.MissingRequiredCapabilities to
                    Triple(R.string.group_member_skipped_update_needed, null, false),
                AppInvitePlanMemberFailureFfi.BlobUploadFailed to
                    Triple(R.string.group_invite_plan_failed_upload, null, false),
                AppInvitePlanMemberFailureFfi.StageFailed to
                    Triple(R.string.group_invite_plan_failed_prepare, null, false),
            )
        for ((failure, expected) in cases) {
            val mapped = failure.toPlanFailure(ALICE)
            assertEquals("reasonRes for $failure", expected.first, mapped.invitee.reasonRes)
            assertEquals("groupWideRes for $failure", expected.second, mapped.groupWideRes)
            assertEquals("missingInboxRoute for $failure", expected.third, mapped.missingInboxRoute)
        }
    }

    /** Shared group-wide collapse applies only when every failure shares the same group-level reason. */
    @Test
    fun sharedGroupWideResCollapsesOnlyUniformGroupFailures() {
        assertNull(emptyList<InvitePlanFailure>().sharedGroupWideRes())
        val notAdmin =
            listOf(
                AppInvitePlanMemberFailureFfi.NotGroupAdmin.toPlanFailure(ALICE),
                AppInvitePlanMemberFailureFfi.NotGroupAdmin.toPlanFailure(BOB),
            )
        assertEquals(R.string.group_invite_plan_group_not_admin, notAdmin.sharedGroupWideRes())

        val unavailable =
            listOf(
                AppInvitePlanMemberFailureFfi.GroupTerminal.toPlanFailure(ALICE),
                AppInvitePlanMemberFailureFfi.GroupUnavailable.toPlanFailure(BOB),
            )
        assertEquals(R.string.group_invite_plan_group_unavailable, unavailable.sharedGroupWideRes())

        val mixed =
            listOf(
                AppInvitePlanMemberFailureFfi.NotGroupAdmin.toPlanFailure(ALICE),
                AppInvitePlanMemberFailureFfi.NoUsableRelay.toPlanFailure(BOB),
            )
        assertNull(mixed.sharedGroupWideRes())

        val distinctGroupWide =
            listOf(
                AppInvitePlanMemberFailureFfi.NotGroupAdmin.toPlanFailure(ALICE),
                AppInvitePlanMemberFailureFfi.GroupTerminal.toPlanFailure(BOB),
            )
        assertNull(distinctGroupWide.sharedGroupWideRes())
    }

    private fun plan(
        status: AppInvitePlanStatusFfi,
        members: List<AppInvitePlanMemberFfi> = emptyList(),
    ) = AppInvitePlanFfi(
        planId = "plan-1",
        groupIdHex = GROUP,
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

    private fun member(
        position: UInt,
        hex: String,
        status: AppInvitePlanMemberStatusFfi,
    ) = AppInvitePlanMemberFfi(
        position = position,
        accountIdHex = hex,
        initialAdmin = false,
        treeMode = AppInviteTreeModeFfi.INLINE,
        status = status,
        updatedAtMs = 1_700_000_001_000uL,
    )

    private companion object {
        const val GROUP = "0a1b"
        const val ALICE = "aa01"
        const val BOB = "bb02"
        const val CAROL = "cc03"
        const val DAVE = "dd04"
    }
}
