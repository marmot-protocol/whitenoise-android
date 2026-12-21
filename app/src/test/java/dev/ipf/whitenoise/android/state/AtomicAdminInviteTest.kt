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
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.marmotkit.OversizedArtifactFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AtomicAdminInviteTest {
    /** Runs [block] against this fixture and clears its controller afterwards. */
    private inline fun Fixture.exercise(block: (Fixture) -> Unit) {
        try {
            block(this)
        } finally {
            controller.onCleared()
        }
    }

    @Test
    fun mixedRolesAreCapturedInOneNativeInvitationWithoutFollowupPromotion() =
        runTest {
            Fixture().exercise { fixture ->
                fixture.controller.refreshManagementState()
                val resolved = mutableListOf<String>()
                fixture.onRecipientResolution = { resolved += it }
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(PEER)))
                assertEquals(listOf(PEER, OTHER), resolved)
                assertEquals(listOf(listOf(PEER, OTHER) to listOf(PEER)), fixture.invocations)
                assertTrue(PEER in fixture.controller.group.admins)
                assertFalse(OTHER in fixture.controller.group.admins)
                assertEquals(3, fixture.controller.members.size)
                assertDiagnosticTerminal("success")
            }
        }

    /** Only selected members enter the native roster when an invite partially succeeds. */
    @Test
    fun partialInviteAppliesOnlyTheMembersMdkSelected() =
        runTest {
            Fixture(unavailable = setOf(OTHER)).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(OTHER)))
                assertEquals(1, fixture.invocations.size)
                assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                assertEquals(listOf(SELF), fixture.controller.group.admins)
            }
        }

    /** An unrelated roster update cannot turn a definite all-skipped result into a successful invite. */
    @Test
    fun allSkippedReportDoesNotSettleOrReconcileAnInvite() =
        runTest {
            Fixture(unavailable = setOf(PEER, OTHER)).exercise { fixture ->
                fixture.controller.refreshManagementState()
                fixture.beforeReply = { fixture.publishNewerRoster() }
                assertFalse(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                assertEquals(1, fixture.invocations.size)
                assertEquals(1, fixture.snapshotReads)
                assertEquals(listOf(SELF), fixture.controller.members.map { it.memberIdHex })
                assertReconciliationOutcomes(emptyList())
            }
        }

    @Test
    fun ordinaryInvitationsKeepEveryRecipientANormalMember() =
        runTest {
            Fixture().exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                assertEquals(listOf(listOf(PEER, OTHER) to emptyList<String>()), fixture.invocations)
                assertEquals(listOf(SELF), fixture.controller.group.admins)
            }
        }

    @Test
    fun unselectedAdminTargetFailsBeforeAnyNativeMutation() =
        runTest {
            Fixture().exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(PEER), initialAdminRefs = listOf(OTHER)))
                assertTrue(fixture.invocations.isEmpty())
                assertEquals(1, fixture.controller.members.size)
                assertReconciliationOutcomes(emptyList())
            }
        }

    @Test
    fun lostReplyAfterNativeCommitReconcilesTheActualRolesWithoutAnotherInvitation() =
        runTest {
            Fixture(loseReply = true).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER), initialAdminRefs = listOf(PEER)))
                assertEquals(1, fixture.invocations.size)
                assertEquals(2, fixture.snapshotReads)
                assertEquals(listOf(SELF, PEER), fixture.controller.group.admins)
                assertNull(fixture.controller.lastMutationError)
                assertReconciliationOutcomes(listOf("start", "success"))
            }
        }

    /** A partial commit can be observed without retrying or requiring a grant for someone who was skipped. */
    @Test
    fun lostReplyAfterPartialCommitKeepsTheObservedMembersAndRoles() =
        runTest {
            Fixture(loseReply = true, unavailable = setOf(OTHER)).exercise { fixture ->
                fixture.controller.refreshManagementState()
                val recipients = listOf(PEER, OTHER)
                assertTrue(fixture.controller.inviteMembers(recipients, initialAdminRefs = recipients))
                assertEquals(1, fixture.invocations.size)
                assertEquals(2, fixture.snapshotReads)
                assertEquals(listOf(SELF, PEER), fixture.controller.members.map { it.memberIdHex })
                assertEquals(listOf(SELF, PEER), fixture.controller.group.admins)
                assertEquals(
                    AppText.Resource(R.string.toast_some_members_not_added),
                    fixture.state.currentPartialNotice()?.title,
                )
                // The lost reply never said whether the commit was published, so the result stays unconfirmed.
                assertEquals(
                    AppText.Resource(
                        R.string.invite_result_detail_lines,
                        listOf(
                            AppText.Resource(R.string.group_members_not_added_count, listOf(1)),
                            AppText.Resource(R.string.toast_invitation_unconfirmed),
                        ),
                    ),
                    fixture.state.currentPartialNotice()?.detail,
                )
                assertNull(fixture.controller.lastMutationError)
                assertReconciliationOutcomes(listOf("start", "success"))
            }
        }

    /** A lost reply after a complete commit reports an unconfirmed invitation, never one that is sending (#2452). */
    @Test
    fun lostReplyAfterCompleteCommitIsReportedAsUnconfirmed() =
        runTest {
            Fixture(loseReply = true).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER)))
                assertInviteNotice(fixture, R.string.toast_invitation_unconfirmed, TransientNoticeKind.Information)
            }
        }

    /** MDK's acceptance decides the immediate feedback; only a published commit is reported as sending (#2452). */
    @Test
    fun inviteFeedbackFollowsMdkAcceptanceDisposition() =
        runTest {
            val expected =
                mapOf(
                    SendAcceptDispositionFfi.PUBLISHED to
                        (R.string.toast_invitation_sending to TransientNoticeKind.Confirmation),
                    SendAcceptDispositionFfi.ACCEPTED_PENDING to
                        (R.string.toast_invitation_queued to TransientNoticeKind.Information),
                    SendAcceptDispositionFfi.COMPLETION_UNKNOWN to
                        (R.string.toast_invitation_unconfirmed to TransientNoticeKind.Information),
                )
            for ((disposition, notice) in expected) {
                Fixture(disposition = disposition).exercise { fixture ->
                    fixture.controller.refreshManagementState()
                    assertTrue(fixture.controller.inviteMembers(listOf(PEER)))
                    assertInviteNotice(fixture, notice.first, notice.second)
                }
            }
        }

    /** Cold profile/npub caches still disambiguate duplicate names using the submitted picker keys. */
    @Test
    fun partialInviteDisambiguatesDuplicateNamesWithColdNpubCache() =
        runTest {
            Fixture(
                unavailable = setOf(PEER, OTHER),
                npubReader = { error("submitted picker npub should satisfy cold cache without off-main read") },
            ).exercise { fixture ->
                assertEquals("", fixture.state.npubForDisplay(PEER))
                assertEquals("", fixture.state.displayName(PEER))
                val labels =
                    submittedMemberLabels(
                        listOf(
                            RecipientSearch.Candidate(PEER, "Alex", NPUB_A),
                            RecipientSearch.Candidate(OTHER, "Alex", NPUB_B),
                        ),
                    )
                val shortA = IdentityFormatter.short(NPUB_A, prefix = 10, suffix = 8)
                val shortB = IdentityFormatter.short(NPUB_B, prefix = 10, suffix = 8)
                val outcomes =
                    listOf(
                        MemberResolutionOutcomeFfi(PEER, MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u),
                        MemberResolutionOutcomeFfi(OTHER, MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE, 0u),
                    )
                assertEquals(
                    AppText.Resource(
                        R.string.invite_result_detail_lines,
                        listOf(
                            AppText.Resource(R.string.group_member_skipped_no_inbox, listOf("Alex ($shortA)")),
                            AppText.Resource(R.string.group_member_skipped_update_needed, listOf("Alex ($shortB)")),
                        ),
                    ),
                    outcomes.skippedGroupMembersDetailFor(fixture.state, labels),
                )
            }
        }

    /** Locally named duplicate contacts with blank submitted npubs resolve missing keys off-main. */
    @Test
    fun partialInviteDisambiguatesBlankSubmittedNpubsViaOffMainResolver() =
        runTest {
            val shortA = IdentityFormatter.short(NPUB_A, prefix = 10, suffix = 8)
            val shortB = IdentityFormatter.short(NPUB_B, prefix = 10, suffix = 8)
            val resolved = Collections.synchronizedSet(mutableSetOf<String>())
            val reader: suspend (String) -> String? = { hex ->
                resolved += hex
                when (hex) {
                    PEER -> NPUB_A
                    OTHER -> NPUB_B
                    else -> null
                }
            }
            val blankLabels =
                submittedMemberLabels(
                    listOf(
                        RecipientSearch.Candidate(PEER, "Alex", ""),
                        RecipientSearch.Candidate(OTHER, "Alex", ""),
                    ),
                )
            Fixture(npubReader = reader).exercise { fixture ->
                seedLocalDuplicateAlex(fixture.state)
                val outcomes =
                    listOf(
                        MemberResolutionOutcomeFfi(PEER, MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u),
                        MemberResolutionOutcomeFfi(OTHER, MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE, 0u),
                    )
                assertEquals(
                    AppText.Resource(
                        R.string.invite_result_detail_lines,
                        listOf(
                            AppText.Resource(R.string.group_member_skipped_no_inbox, listOf("Alex ($shortA)")),
                            AppText.Resource(R.string.group_member_skipped_update_needed, listOf("Alex ($shortB)")),
                        ),
                    ),
                    outcomes.skippedGroupMembersDetailFor(fixture.state, blankLabels),
                )
                assertEquals(setOf(PEER, OTHER), resolved.toSet())
            }
            resolved.clear()
            Fixture(unavailable = setOf(PEER, OTHER), npubReader = reader).exercise { fixture ->
                seedLocalDuplicateAlex(fixture.state)
                fixture.controller.refreshManagementState()
                val members = listOf("ee".repeat(32), PEER, OTHER)
                assertTrue(fixture.controller.inviteMembers(members, memberLabels = blankLabels))
                assertEquals(
                    AppText.Resource(
                        R.string.invite_result_detail_lines,
                        listOf(
                            AppText.Resource(R.string.group_member_skipped_not_ready, listOf("Alex ($shortA)")),
                            AppText.Resource(R.string.group_member_skipped_not_ready, listOf("Alex ($shortB)")),
                        ),
                    ),
                    fixture.state.currentPartialNotice()?.detail,
                )
                assertTrue(resolved.containsAll(setOf(PEER, OTHER)))
            }
        }

    private suspend fun seedLocalDuplicateAlex(state: WhiteNoiseAppState) {
        assertTrue(state.saveContactPrivateDetails(ACCOUNT, PEER, "Alex", "", ContactPictureChange.Keep) { true })
        assertTrue(state.saveContactPrivateDetails(ACCOUNT, OTHER, "Alex", "", ContactPictureChange.Keep) { true })
        assertEquals("Alex", state.displayName(PEER))
        assertEquals("Alex", state.displayName(OTHER))
        assertNull(state.profiles.cachedNpub(PEER))
        assertNull(state.profiles.cachedNpub(OTHER))
    }

    /** A partial invite whose commit is only queued keeps both the skipped people and the queued state. */
    @Test
    fun partialQueuedInviteKeepsSkippedPeopleAndQueuedState() =
        runTest {
            Fixture(
                unavailable = setOf(OTHER),
                disposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
            ).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertTrue(fixture.controller.inviteMembers(listOf(PEER, OTHER)))
                val notice = fixture.state.currentPartialNotice()
                assertEquals(AppText.Resource(R.string.toast_some_members_not_added), notice?.title)
                val detail = notice?.detail as? AppText.Resource
                assertEquals(R.string.invite_result_detail_lines, detail?.resId)
                assertEquals(AppText.Resource(R.string.toast_invitation_queued), detail?.args?.last())
            }
        }

    private fun assertInviteNotice(
        fixture: Fixture,
        titleRes: Int,
        kind: TransientNoticeKind,
    ) {
        val notice = fixture.state.transientNotice
        assertEquals(AppText.Resource(titleRes), notice?.title)
        assertEquals(kind, notice?.kind)
    }

    /** A roster published while the invite reply is in flight wins over that reply's membership and admin view. */
    @Test
    fun newerAuthoritativeRosterWinsOverTheInvitationReply() =
        runTest {
            Fixture().exercise { fixture ->
                fixture.controller.refreshManagementState()
                fixture.beforeReply = {
                    fixture.publishNewerRoster()
                    fixture.controller.refreshManagementState()
                }
                assertTrue(fixture.controller.inviteMembers(listOf(PEER), initialAdminRefs = listOf(PEER)))
                assertEquals(1, fixture.invocations.size)
                assertEquals(listOf(SELF, PEER, OTHER), fixture.controller.members.map { it.memberIdHex })
                assertEquals(listOf(SELF, PEER), fixture.controller.group.admins)
                assertNull(fixture.controller.pendingMembershipActivity)
                assertDiagnosticTerminal("success")
            }
        }

    @Test
    fun failedNativeCommitReportsFailureWithoutChangingTheAuthoritativeRoster() =
        runTest {
            Fixture(failBeforeCommit = true).exercise { fixture ->
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(PEER), initialAdminRefs = listOf(PEER)))
                assertEquals(1, fixture.invocations.size)
                assertEquals(listOf(SELF), fixture.controller.members.map { it.memberIdHex })
                assertTrue(fixture.controller.lastMutationError != null)
                assertDiagnosticTerminal("failure")
                assertReconciliationOutcomes(listOf("start", "failure"))
            }
        }

    /**
     * The picker leaves only once recipients have resolved and the invitation holds the commit lock, so a send
     * started after that commits after the invitation and the new members can read it.
     */
    @Test
    fun commitReservationFollowsRecipientResolutionAndPrecedesALaterSend() =
        runTest {
            val fixture = Fixture()
            try {
                fixture.controller.refreshManagementState()
                val events = mutableListOf<String>()
                fixture.onRecipientResolution = { events += "resolve $it" }
                fixture.beforeReply = { events += "native" }
                val send = CompletableDeferred<Job>()
                val invited =
                    fixture.controller.inviteMembers(
                        listOf(PEER),
                        onCommitReserved = {
                            events += "reserved"
                            send.complete(
                                launch {
                                    fixture.state.withGroupCommitLock(ACCOUNT, ConversationTimelineTestIds.GROUP_ID) {
                                        events += "send"
                                    }
                                },
                            )
                        },
                    )
                assertTrue(invited)
                send.await().join()
                assertEquals(listOf("resolve $PEER", "reserved", "native", "send"), events)
            } finally {
                fixture.controller.onCleared()
            }
        }

    @Test
    fun revokedAuthorityDuringRecipientResolutionCannotReachTheNativeCommit() =
        runTest {
            Fixture().exercise { fixture ->
                fixture.controller.refreshManagementState()
                fixture.revokeOnRecipientResolution = true
                assertFalse(fixture.controller.inviteMembers(listOf(PEER), initialAdminRefs = listOf(PEER)))
                assertTrue(fixture.invocations.isEmpty())
                assertFalse(fixture.controller.isSelfAdmin)
            }
        }

    @Test
    fun typedPreCommitRejectionDoesNotStartReconciliation() =
        runTest {
            val fixture =
                Fixture(rejection = MarmotKitException.MissingKeyPackage(PEER, MissingKeyPackageReasonFfi.NOT_FOUND))
            try {
                fixture.controller.refreshManagementState()
                assertFalse(fixture.controller.inviteMembers(listOf(PEER)))
                assertEquals(1, fixture.snapshotReads)
                assertReconciliationOutcomes(emptyList())
            } finally {
                fixture.controller.onCleared()
            }
        }

    @Test
    fun adminResolutionFailureHasOneRecipientOutcomeAndClearsPendingActivity() =
        runTest {
            val failures = listOf(MarmotKitException.InvalidIdentity("synthetic"), CancellationException("synthetic"))
            for (failure in failures) {
                Fixture().exercise { fixture ->
                    fixture.controller.refreshManagementState()
                    var resolutions = 0
                    fixture.onRecipientResolution = { ref ->
                        resolutions++
                        if (ref == OTHER) {
                            assertTrue(fixture.controller.pendingMembershipActivity != null)
                            throw failure
                        }
                    }
                    var cancelled = false
                    try {
                        assertFalse(fixture.controller.inviteMembers(listOf(PEER), initialAdminRefs = listOf(OTHER)))
                    } catch (caught: CancellationException) {
                        assertTrue(caught === failure)
                        cancelled = true
                    }
                    assertEquals(failure is CancellationException, cancelled)
                    assertEquals(2, resolutions)
                    assertTrue(fixture.invocations.isEmpty())
                    assertNull(fixture.controller.pendingMembershipActivity)
                    val outcomes =
                        ShadowLog
                            .getLogsForTag("GroupCreation")
                            .filter { it.msg.contains("phase=recipients") }
                            .map { it.msg.substringAfter("outcome=").substringBefore(" ") }
                    assertEquals(listOf("start", if (cancelled) "cancelled" else "failure"), outcomes)
                    if (cancelled) assertNull(fixture.controller.lastMutationError)
                }
            }
        }

    private fun assertReconciliationOutcomes(outcomes: List<String>) {
        val events = ShadowLog.getLogsForTag("GroupCreation").filter { it.msg.contains("phase=reconciliation") }
        assertEquals(outcomes.size, events.size)
        outcomes.zip(events).forEach { (outcome, event) -> assertTrue(event.msg.contains("outcome=$outcome")) }
    }

    private fun assertDiagnosticTerminal(outcome: String) {
        val terminal =
            ShadowLog.getLogsForTag("GroupCreation").filter {
                it.msg.contains("operation=group_invite") &&
                    it.msg.contains("phase=owner") &&
                    !it.msg.contains("outcome=start")
            }
        assertEquals(1, terminal.size)
        assertTrue(terminal.single().msg.contains("outcome=$outcome"))
        assertFalse(terminal.single().msg.contains(PEER))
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
                    // MDK leaves execution-failed members as SELECTED in memberOutcomes.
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

    /** An active multi-batch plan refreshes the roster for its first batch and reports batched progress. */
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

    /** Uncertain native reply reconciliation counts active-plan Pending/InFlight invitees as accepted, not absent. */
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
                assertReconciliationOutcomes(listOf("start", "success"))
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

    private class Fixture(
        private val loseReply: Boolean = false,
        private val failBeforeCommit: Boolean = false,
        private val rejection: Throwable? = null,
        private val unavailable: Set<String> = emptySet(),
        private val disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
        private val published: UInt = 1u,
        private val omitSummary: Boolean = false,
        private val planFactory: (List<String>, List<String>) -> AppInvitePlanFfi? = { _, _ -> null },
        private val selectedOverride: ((List<String>) -> List<String>)? = null,
        private val outcomesOverride: ((List<String>) -> List<MemberResolutionOutcomeFfi>)? = null,
        private val plansReader: suspend () -> List<AppInvitePlanFfi> = { emptyList() },
        private val failSecondSnapshotRead: Boolean = false,
        private val onSnapshotRead: () -> Unit = {},
        private val npubReader: (suspend (String) -> String?)? = null,
    ) {
        init {
            ShadowLog.clear()
        }

        val invocations = mutableListOf<Pair<List<String>, List<String>>>()
        var snapshotReads = 0
        var revokeOnRecipientResolution = false
        var onRecipientResolution: (String) -> Unit = {}
        var beforeReply: suspend () -> Unit = {}

        /** Replaces the current snapshot with a newer roster that adds the other member and makes the peer an admin. */
        fun publishNewerRoster() {
            current = snapshot(listOf(SELF, PEER, OTHER), listOf(SELF, PEER))
        }

        private var current = snapshot(listOf(SELF), listOf(SELF))
        val state: WhiteNoiseAppState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { ref ->
                    if (ref == PEER || ref == OTHER) onRecipientResolution(ref)
                    if (ref == PEER && revokeOnRecipientResolution) {
                        revokeOnRecipientResolution = false
                        current = snapshot(listOf(SELF), emptyList())
                        controller.refreshManagementState()
                    }
                    if (ref == ACCOUNT) SELF else ref
                },
                accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
                activeAccountRef = ACCOUNT,
                npubPresentationReader = npubReader ?: DefaultTestNpubPresentationReader,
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
                initialAdminInviteWriter = { account, group, members, admins ->
                    assertEquals(ACCOUNT, account)
                    assertEquals(ConversationTimelineTestIds.GROUP_ID, group)
                    invocations += members.toList() to admins.toList()
                    rejection?.let { throw it }
                    if (failBeforeCommit) error("native commit rejected")
                    val selected = selectedOverride?.invoke(members) ?: members.filterNot(unavailable::contains)
                    current = snapshot(listOf(SELF) + selected, listOf(SELF) + admins.filter(selected::contains))
                    if (loseReply) error("native response lost after commit")
                    val result = nativeInviteResult(members, selected)
                    beforeReply()
                    result
                },
                invitePlansReader = { _, _ -> plansReader() },
            )

        /** Builds the native plan-invite report for the requested subset using the fixture's current roster. */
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
        const val NPUB_A = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1111"
        const val NPUB_B = "npub1bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb2222"

        /** Builds a minimal durable invite plan fixture for controller invite tests. */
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

        /** Builds one plan member fixture for controller invite tests. */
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
