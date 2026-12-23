package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.MutableState
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupMemberAdministrationGateTest {
    private val invitee = "cc".repeat(32)

    @Test
    fun loadingRosterRejectsInviteAndClearsStaleMutationErrorBeforeCallingRuntime() =
        runBlocking {
            val controller = ConversationController(appState(), group())
            assertEquals(GroupRosterLoadState.LOADING, controller.memberRosterState)
            replaceLastMutationError(controller, "Previous unrelated failure")
            assertFalse(controller.inviteMembers(listOf("bob")))
            assertNull(controller.lastMutationError)
        }

    /** A warm-seeded Add member stays rejected before the runtime until the roster is READY. */
    @Test
    fun seededAdminInviteStillWaitsForTheAuthoritativeRosterBeforeReachingRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot =
                        GroupMemberSnapshot(listOf(member("alice", account = "alice", local = true), member("bob"))),
                )
            assertTrue("the warm seed must prove membership", controller.seededSelfMember)
            assertTrue(controller.isSelfAdmin)
            assertEquals(GroupRosterLoadState.LOADING, controller.memberRosterState)
            assertFalse(controller.inviteMembers(listOf("carol")))
            assertEquals("no runtime call may happen before the roster is authoritative", 0, runtimeAccess.callCount)
            rosterTracker(controller).transition(GroupRosterRefreshEvent.SUCCEEDED)
            assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
            controller.inviteMembers(listOf("carol"))
            assertTrue("the same invite must reach the runtime once the roster is READY", runtimeAccess.callCount > 0)
        }

    @Test
    fun rosterLosingAuthorityWhileInviteWaitsForCommitLockSkipsRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState)
            val tracker = rosterTracker(controller)
            assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                async {
                    appState.withGroupCommitLock("alice", "group") {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockHeld.await()
            val invite =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.inviteMembers(listOf("carol"))
                }
            // UNDISPATCHED runs the synchronous preconditions; still active proves it reached the held commit lock.
            assertTrue(invite.isActive)
            assertEquals(
                OptimisticGroupRosterMutation.Invite(listOf("carol")),
                controller.pendingMembershipActivity?.mutation,
            )
            tracker.transition(GroupRosterRefreshEvent.INCONSISTENT)
            releaseLock.complete(Unit)
            assertFalse(invite.await())
            assertNull(controller.pendingMembershipActivity)
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertRosterChangedFailure(appState, controller, R.string.toast_couldnt_add_members)
        }

    @Test
    fun rosterLosingAuthorityWhileRemoveWaitsForCommitLockSkipsRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState)
            val tracker = rosterTracker(controller)
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val remove =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.removeMember(member("bob"))
                }
            assertTrue(remove.isActive)
            assertEquals(OptimisticGroupRosterMutation.Remove("bob"), controller.pendingMembershipActivity?.mutation)
            tracker.transition(GroupRosterRefreshEvent.INCONSISTENT)
            releaseLock.complete(Unit)
            assertFalse(remove.await())
            assertNull(controller.pendingMembershipActivity)
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertRosterChangedFailure(appState, controller, R.string.toast_couldnt_remove_member)
        }

    /** Holds the first removal and verifies the immediate roster, ordered batch and invite settlement. */
    @Test
    fun confirmedRemovalsAndInviteProjectWhileTheFirstRemovalIsHeldInNative() =
        runBlocking {
            val pendingRemovalId = "bb".repeat(32)
            val nativeEntered = CompletableDeferred<List<String>>()
            val releaseFirst = CompletableDeferred<Unit>()
            val nativeCalls = CopyOnWriteArrayList<List<String>>()
            val invited = CopyOnWriteArrayList<List<String>>()
            val initialRoster = listOf("alice", pendingRemovalId, "carol", "dan")
            val runtime =
                heldRemovalRuntime(initialRoster, invited) { targets ->
                    nativeCalls += targets
                    if (nativeEntered.complete(targets)) releaseFirst.await()
                }
            val controller = readyController(appState(initialMarmotRuntime = runtime))
            replaceMembers(
                controller,
                listOf(member("alice", account = "alice", local = true)) + initialRoster.drop(1).map { member(it) },
            )
            val first = async { controller.removeMember(member(pendingRemovalId)) }
            try {
                assertEquals(listOf(pendingRemovalId), withTimeout(5_000) { nativeEntered.await() })
                assertEquals(listOf("alice", "carol", "dan"), controller.presentedMembers.map { it.memberIdHex })
                assertFalse(
                    withTimeout(5_000) {
                        controller.inviteMembers(listOf(pendingRemovalId), onAdmitted = { error("Removal is pending") })
                    },
                )
                val second = async(start = CoroutineStart.UNDISPATCHED) { controller.removeMember(member("carol")) }
                val third = async(start = CoroutineStart.UNDISPATCHED) { controller.removeMember(member("dan")) }
                val invite = async(start = CoroutineStart.UNDISPATCHED) { controller.inviteMembers(listOf(invitee)) }
                assertEquals(listOf(listOf(pendingRemovalId)), nativeCalls.toList())
                assertTrue(invited.isEmpty())
                val rowsWhileHeld =
                    controller.presentedMembers.map { it.memberIdHex } to controller.pendingInviteMemberRefs
                releaseFirst.complete(Unit)
                withTimeout(5_000) {
                    assertTrue("the first confirmed removal reached and returned from native", first.await())
                    assertTrue(second.await())
                    assertTrue(third.await())
                    assertTrue(invite.await())
                }
                assertEquals(
                    "confirmed changes must be visible while the first native call is held",
                    listOf("alice") to listOf(invitee),
                    rowsWhileHeld,
                )
                assertEquals(listOf(listOf(pendingRemovalId), listOf("carol", "dan")), nativeCalls.toList())
                assertEquals(listOf(listOf(invitee)), invited.toList())
                assertEquals(listOf("alice", invitee), controller.members.map { it.memberIdHex })
                assertTrue(controller.pendingInviteMemberRefs.isEmpty())
            } finally {
                releaseFirst.complete(Unit)
                controller.onCleared()
            }
        }

    /** Pauses the first removal and uses synthetic authoritative snapshots for later turns. */
    private fun heldRemovalRuntime(
        initialRoster: List<String>,
        invited: MutableList<List<String>>,
        beforeReply: suspend (List<String>) -> Unit,
    ): AppMarmotRuntime {
        val delegated = invitationFailureRuntime(IllegalStateException("synthetic"), mutableListOf()).marmot
        var roster = initialRoster

        fun result() =
            testGroupMutationResult(roster, listOf("alice"), "alice", "alice").also {
                it.details.group = group()
                it.details.mlsState = it.details.mlsState.copy(groupIdHex = "group")
            }
        val native =
            object : MarmotInterface by delegated {
                override suspend fun removeMembersDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                ): GroupMutationResultFfi {
                    check(accountRef == "alice" && groupIdHex == "group")
                    beforeReply(memberRefs.toList())
                    roster = roster.filterNot { it in memberRefs }
                    return result()
                }

                override suspend fun groupConversationSnapshot(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupConversationSnapshotFfi {
                    check(accountRef == "alice" && groupIdHex == "group")
                    val state = result()
                    return GroupConversationSnapshotFfi(state.details, state.managementState)
                }

                override suspend fun inviteMembersWithPlan(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                    initialAdminRefs: List<String>,
                ): InviteMembersWithPlanResultFfi {
                    check(accountRef == "alice" && groupIdHex == "group" && initialAdminRefs.isEmpty())
                    invited += memberRefs
                    roster += memberRefs
                    return result().asTestPlanInviteResult(memberRefs)
                }
            }
        return AppMarmotRuntime("held-remove-test", native)
    }

    @Test
    fun targetDisappearingWhilePromotionWaitsForCommitLockSkipsRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState)
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val promote =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.setMemberAdmin(member("bob"), admin = true)
                }
            assertTrue(promote.isActive)
            replaceMembers(controller, listOf(member("alice", account = "alice", local = true)))
            releaseLock.complete(Unit)
            assertFalse(promote.await())
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertRosterChangedFailure(appState, controller, R.string.toast_couldnt_update_admin)
        }

    @Test
    fun rosterLosingAuthorityWhileDemotionWaitsForCommitLockSkipsRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState, admins = listOf("alice", "bob"))
            val tracker = rosterTracker(controller)
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val demote =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.setMemberAdmin(member("bob"), admin = false)
                }
            assertTrue(demote.isActive)
            tracker.transition(GroupRosterRefreshEvent.INCONSISTENT)
            releaseLock.complete(Unit)
            assertFalse(demote.await())
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertRosterChangedFailure(appState, controller, R.string.toast_couldnt_update_admin)
        }

    @Test
    fun becomingSoleAdminWhileSelfDemotionWaitsForCommitLockShowsRetryOutsideLock() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState, admins = listOf("alice", "bob"))
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val demote =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.stepDownAsAdmin()
                }
            assertTrue(demote.isActive)
            replaceGroup(controller, controller.group.copy(admins = listOf("alice")))
            releaseLock.complete(Unit)
            assertFalse(demote.await())
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertNull(controller.lastMutationError)
            assertEquals(
                ToastMessage(
                    title = AppText.Resource(R.string.toast_keep_one_admin),
                    detail = AppText.Resource(R.string.toast_promote_before_removing_admin),
                ),
                appState.toast,
            )
        }

    @Test
    fun targetDisappearingWhileTransferWaitsForCommitLockSkipsBothCommits() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState)
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val transfer =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.transferAdmin(member("bob"))
                }
            assertTrue(transfer.isActive)
            replaceMembers(controller, listOf(member("alice", account = "alice", local = true)))
            releaseLock.complete(Unit)
            assertFalse(transfer.await())
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertNull(controller.lastMutationError)
        }

    /** Both roles preserve the typed failure of each destination without looking up an uncached name. */
    @Test
    fun backgroundProfileInvitesKeepTypedRecipientGuidanceForBothRoles() =
        runBlocking {
            val groups =
                listOf(
                    ProfileGroupInviteTarget("one", "First group"),
                    ProfileGroupInviteTarget("two", "Second group", makeAdmin = true),
                )
            for ((failure, resource) in inviteFailures()) {
                val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
                val state = appState(initialMarmotRuntime = invitationFailureRuntime(failure, calls))
                if (resource != R.string.error_try_again) state.setContactNickname(invitee, "Carol")
                assertTrue(state.startProfileGroupInvites(invitee, "Carol", groups))
                val owner = state.profileGroupInvites
                withTimeout(5_000) {
                    while (owner.state.value?.isTerminal != true) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(10)
                    }
                }
                assertEquals(
                    listOf("inviteMembersDetailed", "inviteMembersDetailedWithInitialAdmins"),
                    calls.filter { it.startsWith("inviteMembers") },
                )
                val progress = checkNotNull(owner.state.value)
                assertEquals(groups, progress.groups.map { it.target })
                val errors = progress.groups.map { (it.result as ProfileGroupInviteResult.Failed).error }
                assertEquals(List(2) { expectedInviteDetail(state, resource) }, errors.map { it.message })
                assertTrue(errors.all { "PROFILE_GROUP_INVITE" in it.report })
                assertFalse(calls.any { it.contains("profile", ignoreCase = true) })
                if (resource == R.string.error_try_again) assertFalse("npub" in calls)
                assertNull(state.toast)
            }
        }

    @Test
    fun conversationInvitesUseTypedRecipientAndNeutralGenericFailure() =
        runBlocking {
            for ((failure, resource) in inviteFailures()) {
                val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
                val state = appState(initialMarmotRuntime = invitationFailureRuntime(failure, calls))
                // Generic failures must not request profiles or encode an uncached recipient name.
                if (resource != R.string.error_try_again) state.setContactNickname(invitee, "Carol")
                val controller = readyController(state)
                assertFalse(controller.inviteMembers(listOf(invitee)))
                assertEquals(
                    listOf("inviteMembersWithPlan"),
                    calls.filter { it.startsWith("inviteMembers") },
                )
                // Unknown native replies get one read-only reconciliation, never another invitation.
                val expectedReads = if (resource == R.string.error_try_again) 1 else 0
                assertEquals(expectedReads, calls.count { it == "groupConversationSnapshot" })
                assertFalse(calls.any { it.contains("profile", ignoreCase = true) })
                if (resource == R.string.error_try_again) assertFalse("npub" in calls)
                assertEquals(expectedInviteDetail(state, resource), controller.lastMutationError?.message)
                assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), state.toast?.title)
                assertEquals(expectedInviteDetail(state, resource), state.toast?.detail)
            }
        }

    /** Adding someone who is already in the group names them, in the language the message is shown in. */
    @Test
    fun duplicateMemberInviteNamesThePerson() =
        runBlocking {
            val failure = IllegalStateException("CreateCommitError(ProposalValidationError(DuplicateSignatureKey))")
            val state = appState(initialMarmotRuntime = invitationFailureRuntime(failure, mutableListOf()))
            state.setContactNickname(invitee, "Carol")

            assertFalse(readyController(state).inviteMembers(listOf(invitee)))

            assertEquals(
                AppText.Resource(R.string.toast_couldnt_add_member_duplicate_detail, listOf("Carol")),
                state.toast?.detail,
            )
        }

    /** One canonicalization failure retains its typed cause instead of emitting a second unknown failure. */
    @Test
    fun recipientResolutionEmitsExactlyOneTypedFailure() =
        runBlocking {
            val state = appState(accountIdHexResolver = { throw MarmotKitException.InvalidIdentity("synthetic") })
            val controller = readyController(state)
            org.robolectric.shadows.ShadowLog
                .clear()
            try {
                assertFalse(controller.inviteMembers(listOf("carol")))
                val failures =
                    org.robolectric.shadows.ShadowLog
                        .getLogsForTag("GroupCreation")
                        .map { it.msg }
                        .filter { "phase=recipients" in it && "outcome=failure" in it }
                assertEquals(1, failures.size)
                assertTrue("failure=invalid_identity" in failures.single())
            } finally {
                controller.onCleared()
            }
        }

    /** Admin canonicalization failure clears the optimistic invite before any native membership call. */
    @Test
    fun initialAdminResolutionFailureClearsPendingInviteWithoutCallingRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val resolutions = mutableListOf<String>()
            lateinit var controller: ConversationController
            val state =
                appState(
                    runtimeAccess = runtimeAccess,
                    accountIdHexResolver = { ref ->
                        resolutions += ref
                        if (ref == "admin-alias") {
                            assertTrue(
                                controller.pendingMembershipActivity?.mutation is OptimisticGroupRosterMutation.Invite,
                            )
                            throw MarmotKitException.InvalidIdentity("synthetic")
                        }
                        invitee
                    },
                )
            controller = readyController(state)
            org.robolectric.shadows.ShadowLog
                .clear()
            try {
                assertFalse(controller.inviteMembers(listOf("carol"), initialAdminRefs = listOf("admin-alias")))
                assertEquals(listOf("carol", "admin-alias"), resolutions)
                assertEquals(0, runtimeAccess.callCount)
                assertNull(controller.pendingMembershipActivity)
                val events =
                    org.robolectric.shadows.ShadowLog
                        .getLogsForTag("GroupCreation")
                        .map { it.msg }
                        .filter { "phase=recipients" in it }
                val failures = events.filter { "outcome=failure" in it }
                assertEquals(1, failures.size)
                assertTrue("failure=invalid_identity" in failures.single())
                assertTrue(events.none { "outcome=success" in it })
            } finally {
                controller.onCleared()
            }
        }

    /** Recipient cancellation propagates with one cancelled diagnostic and no generic mutation failure. */
    @Test
    fun recipientResolutionCancellationDoesNotEmitASecondFailure() =
        runBlocking {
            val state = appState(accountIdHexResolver = { throw kotlinx.coroutines.CancellationException("synthetic") })
            val controller = readyController(state)
            org.robolectric.shadows.ShadowLog
                .clear()
            var cancelled = false
            try {
                try {
                    controller.inviteMembers(listOf("carol"))
                } catch (_: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                }
                assertTrue(cancelled)
                val events =
                    org.robolectric.shadows.ShadowLog
                        .getLogsForTag("GroupCreation")
                        .map { it.msg }
                        .filter { "phase=recipients" in it }
                assertEquals(1, events.count { "outcome=cancelled" in it })
                assertTrue(events.none { "outcome=failure" in it })
                assertNull(controller.lastMutationError)
            } finally {
                controller.onCleared()
            }
        }

    /** A retired controller keeps its diagnostic without overwriting another account's current notice. */
    @Test
    fun retiredConversationFailurePreservesCurrentAccountsNotice() {
        val state = appState()
        val retired = ConversationController(state, group(), accountRefOverride = "previous-account")
        state.present(R.string.toast_group_roster_changed)
        val currentNotice = state.toast
        retired.recordMutationFailure(
            R.string.toast_couldnt_add_members,
            "GROUP_INVITE_MEMBER",
            MarmotKitException.Runtime("private"),
        )
        assertEquals(AppText.Resource(R.string.error_try_again), retired.lastMutationError?.message)
        assertEquals(currentNotice, state.toast)
    }

    @Test
    fun conversationInvalidKeyDoesNotBlameOneMemberInAMultipleMemberInvite() =
        runBlocking {
            val state = appState(marmotAccessObserver = { throw MarmotKitException.InvalidKeyPackageEvent("private") })
            state.setContactNickname(invitee, "Carol")
            val controller = readyController(state)
            assertFalse(controller.inviteMembers(listOf(invitee, "dd".repeat(32))))
            assertEquals(AppText.Resource(R.string.error_invalid_key_package), controller.lastMutationError?.message)
            assertEquals(AppText.Resource(R.string.error_invalid_key_package), state.toast?.detail)
        }

    /** Each typed invite refusal paired with the per-recipient copy it must produce. */
    private fun inviteFailures(): List<Pair<Throwable, Int>> =
        listOf(
            MarmotKitException.MissingKeyPackage(invitee, MissingKeyPackageReasonFfi.NOT_FOUND) to
                R.string.error_missing_key_package_for,
            MarmotKitException.MissingMemberInboxRoute(invitee) to R.string.error_missing_member_inbox_for,
            MarmotKitException.InvalidKeyPackageEvent("private") to R.string.error_invalid_key_package_for,
            MarmotKitException.Publish("private") to R.string.error_try_again,
            MarmotKitException.Runtime("private") to R.string.error_try_again,
            IllegalStateException("private") to R.string.error_try_again,
        )

    private fun expectedInviteDetail(
        state: WhiteNoiseAppState,
        resource: Int,
    ): AppText {
        val arguments = if (resource == R.string.error_try_again) emptyList() else listOf(state.displayName(invitee))
        return AppText.Resource(resource, arguments)
    }

    @Test
    fun avatarAttemptBecomingStaleWhileWaitingForCommitLockSkipsRuntime() =
        runBlocking {
            val runtimeAccess = RuntimeAccessRecorder()
            val appState = appState(runtimeAccess)
            val controller = readyController(appState)
            var current = true
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder = holdGroupCommitLock(appState, lockHeld, releaseLock)
            lockHeld.await()
            val update =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.updateGroupAvatarUrl(
                        ScopedGroupImageMutation("https://blossom.example/avatar") { current },
                    )
                }
            assertTrue(update.isActive)
            current = false
            releaseLock.complete(Unit)
            assertFalse(update.await())
            holder.await()
            assertEquals(0, runtimeAccess.callCount)
            assertNull(controller.group.avatarUrl)
            assertNull(controller.lastMutationError)
            assertNull(appState.toast)
        }

    private fun rosterTracker(controller: ConversationController): GroupRosterLoadTracker {
        val field = ConversationController::class.java.getDeclaredField("memberRosterLoadTracker")
        field.isAccessible = true
        return field.get(controller) as GroupRosterLoadTracker
    }

    private fun assertRosterChangedFailure(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        title: Int,
    ) {
        assertEquals(
            AppText.Resource(R.string.toast_group_roster_changed),
            controller.lastMutationError?.message,
        )
        assertEquals(
            ToastMessage(
                title = AppText.Resource(title),
                detail = AppText.Resource(R.string.toast_group_roster_changed),
            ),
            appState.toast,
        )
    }

    private fun readyController(
        appState: WhiteNoiseAppState,
        admins: List<String> = listOf("alice"),
    ): ConversationController {
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group(admins),
                initialMemberSnapshot =
                    GroupMemberSnapshot(listOf(member("alice", account = "alice", local = true), member("bob"))),
            )
        rosterTracker(controller).transition(GroupRosterRefreshEvent.SUCCEEDED)
        return controller
    }

    private fun kotlinx.coroutines.CoroutineScope.holdGroupCommitLock(
        appState: WhiteNoiseAppState,
        lockHeld: CompletableDeferred<Unit>,
        releaseLock: CompletableDeferred<Unit>,
    ) = async {
        appState.withGroupCommitLock("alice", "group") {
            lockHeld.complete(Unit)
            releaseLock.await()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun replaceMembers(
        controller: ConversationController,
        members: List<AppGroupMemberRecordFfi>,
    ) {
        val field = ConversationController::class.java.getDeclaredField("members\$delegate")
        field.isAccessible = true
        (field.get(controller) as MutableState<List<AppGroupMemberRecordFfi>>).value = members
    }

    @Suppress("UNCHECKED_CAST")
    private fun replaceGroup(
        controller: ConversationController,
        group: AppGroupRecordFfi,
    ) {
        val field = ConversationController::class.java.getDeclaredField("group\$delegate")
        field.isAccessible = true
        (field.get(controller) as MutableState<AppGroupRecordFfi>).value = group
    }

    /** Seeds a prior error through the production mutation-presentation boundary. */
    private fun replaceLastMutationError(
        controller: ConversationController,
        error: String,
    ) {
        controller.recordMutationFailure(
            R.string.toast_couldnt_add_members,
            "TEST",
            IllegalStateException("fixture failure"),
            detail = AppText.Plain(error),
        )
    }

    /** Builds an app state for alice with optional runtime-access recording and native runtime. */
    private fun appState(
        runtimeAccess: RuntimeAccessRecorder? = null,
        accountIdHexResolver: suspend (String) -> String? = { it },
        marmotAccessObserver: (() -> Unit)? = runtimeAccess?.let { it::record },
        initialMarmotRuntime: AppMarmotRuntime? = null,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(StateBMemoryDrafts()),
        accountIdHexResolver = accountIdHexResolver,
        accounts =
            listOf(stateBAccount("alice", "alice")),
        activeAccountRef = "alice",
        marmotAccessObserver = marmotAccessObserver,
        initialMarmotRuntime = initialMarmotRuntime,
    )

    private fun group(admins: List<String> = listOf("alice")) =
        stateBGroupRecord().copy(
            groupIdHex = "group",
            endpoint = "endpoint",
            name = "Test Group",
            admins = admins,
            nostrGroupIdHex = "nostr",
        )

    private fun member(
        memberIdHex: String,
        account: String? = null,
        local: Boolean = false,
    ) = AppGroupMemberRecordFfi(memberIdHex = memberIdHex, account = account, local = local)
}

private class RuntimeAccessRecorder {
    var callCount = 0
        private set

    fun record() {
        callCount += 1
    }
}

/** Pure identity decoding stays separate from the mutation/read boundaries asserted above. */
private fun invitationFailureRuntime(
    failure: Throwable,
    calls: MutableList<String>,
): AppMarmotRuntime {
    val metadata =
        java.lang.reflect.Proxy.newProxyInstance(
            dev.ipf.marmotkit.MarmotInterface::class.java.classLoader,
            arrayOf(dev.ipf.marmotkit.MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val name = method.name.substringBefore('-')
            when (name) {
                "equals" -> proxy === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "InvitationFailureMetadata"
                "accountIdHex" -> arguments?.first().toString()
                "recordHostTiming" -> dev.ipf.marmotkit.ProductRecordResultFfi.IGNORED_DISABLED
                else -> {
                    calls += name
                    error("Unexpected test runtime call: $name")
                }
            }
        } as dev.ipf.marmotkit.MarmotInterface
    // Undeclared checked exceptions thrown from a proxy would wrap MarmotKitException and erase typing.
    val native =
        object : dev.ipf.marmotkit.MarmotInterface by metadata {
            override suspend fun inviteMembersDetailed(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
            ): dev.ipf.marmotkit.GroupInviteResultFfi {
                calls += "inviteMembersDetailed"
                throw failure
            }

            override suspend fun inviteMembersDetailedWithInitialAdmins(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
                initialAdminRefs: List<String>,
            ): dev.ipf.marmotkit.GroupInviteResultFfi {
                calls += "inviteMembersDetailedWithInitialAdmins"
                throw failure
            }

            override suspend fun inviteMembersWithPlan(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
                initialAdminRefs: List<String>,
            ): dev.ipf.marmotkit.InviteMembersWithPlanResultFfi {
                calls += "inviteMembersWithPlan"
                throw failure
            }

            override suspend fun invitePlans(
                accountRef: String,
                groupIdHex: String?,
            ): List<dev.ipf.marmotkit.AppInvitePlanFfi> = emptyList()

            override suspend fun groupConversationSnapshot(
                accountRef: String,
                groupIdHex: String,
            ): dev.ipf.marmotkit.GroupConversationSnapshotFfi {
                calls += "groupConversationSnapshot"
                throw failure
            }
        }
    return AppMarmotRuntime("test", native)
}
