package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupConversationSnapshotApplicationTest {
    @Test
    fun oneSnapshotPublishesBothTheRosterAndItsManagementCapabilities() =
        runTest {
            val expected = snapshot("Updated", admin = false)
            var calls = 0
            val controller =
                controller {
                    calls++
                    expected
                }
            controller.clearedAfter {
                assertTrue(controller.refreshManagementState())
                assertEquals(1, calls)
                assertEquals("Updated", controller.group.name)
                assertEquals(emptyList<String>(), controller.group.admins)
                assertEquals(expected.managementState, controller.managementState)
                assertTrue(controller.membersVerified)
            }
        }

    /** A committed cancellation retries only the roster read after a transient refresh failure. */
    @Test
    fun blockedLeaveCancellationRestoresMembershipOnlyAfterReadback() =
        runTest {
            val joined = snapshot("Stayed", admin = true)
            val blocked = joined.withBlockedLeave()
            var reads = 0
            val controller =
                controller(initialGroup = blocked.details.group) {
                    when (reads++) {
                        0 -> blocked
                        1 -> error("Roster temporarily unavailable")
                        else -> joined
                    }
                }
            val nativeCalls = mutableListOf<Pair<Any?, Any?>>()
            controller.installCancelLeaveStub { account, group -> nativeCalls += account to group }
            controller.clearedAfter {
                val transcripts = controller.appState.receivedVoiceTranscripts
                val groupId = blocked.details.group.groupIdHex
                val originalEpoch = transcripts.groupEpoch(ACCOUNT, groupId)
                assertTrue(controller.refreshManagementState())
                assertTrue(controller.canCancelBlockedLeave)
                assertFalse(controller.canSendMessages)
                assertFalse(controller.cancelBlockedLeave())
                assertTrue(controller.canCancelBlockedLeave)
                assertFalse(controller.canSendMessages)
                assertTrue(controller.cancelBlockedLeave())
                assertEquals(listOf(ACCOUNT to ConversationTimelineTestIds.GROUP_ID), nativeCalls)
                assertEquals(SelfMembershipFfi.MEMBER, controller.group.selfMembership)
                assertTrue(controller.isSelfMember)
                assertTrue(controller.canSendMessages)
                assertFalse(controller.showsBlockedLeave)
                assertEquals(originalEpoch, transcripts.groupEpoch(ACCOUNT, groupId))
            }
        }

    /** A provisional LEFT keeps cached transcripts until the group record settles the departure. */
    @Test
    fun settledGroupDepartureRevokesTheTranscriptScopeOnce() {
        val joined = snapshot("Room", admin = true)
        val pending = joined.withBlockedLeave().details.group
        val settled = pending.copy(leaveRequestPending = false, leaveBlocked = false)
        val controller = controller(initialGroup = joined.details.group) { joined }
        controller.clearedAfter {
            val transcripts = controller.appState.receivedVoiceTranscripts
            val originalEpoch = transcripts.groupEpoch(ACCOUNT, pending.groupIdHex)
            controller.applyGroupStateForTest(pending)
            assertEquals(originalEpoch, transcripts.groupEpoch(ACCOUNT, pending.groupIdHex))
            controller.applyGroupStateForTest(settled)
            controller.applyGroupStateForTest(settled)
            assertEquals(originalEpoch + 1, transcripts.groupEpoch(ACCOUNT, pending.groupIdHex))
        }
    }

    /** A committed cancellation can lose its response. A window from before it still says leaving. */
    @Test
    fun blockedLeaveReadsMembershipAfterNativeCancellationError() =
        runTest {
            for (heldWindow in listOf(null, BlockedLeaveEngine(blocked = true).frame)) {
                val joined = snapshot("Stayed", admin = true)
                val blocked = joined.withBlockedLeave()
                var current = blocked
                val controller = controller(initialGroup = blocked.details.group) { current }
                controller.installCancelLeaveStub { _, _ ->
                    current = joined
                    error("Native response lost after cancellation")
                }
                controller.clearedAfter {
                    heldWindow?.let(controller.window::install)
                    assertTrue(controller.refreshManagementState())
                    assertTrue(controller.cancelBlockedLeave())
                    assertEquals(SelfMembershipFfi.MEMBER, controller.group.selfMembership)
                    assertTrue(controller.canSendMessages)
                    assertNull(controller.lastMutationError)
                }
            }
        }

    /** A reopened controller can reconcile a cancellation submitted from the old conversation. */
    @Test
    fun reopenedBlockedLeaveResolvesAfterJoinedStateUpdate() =
        runTest {
            val joined = snapshot("Stayed", admin = true)
            val controller = controller(initialGroup = joined.withBlockedLeave().details.group) { joined }
            controller.clearedAfter {
                val transcripts = controller.appState.receivedVoiceTranscripts
                val groupId = joined.details.group.groupIdHex
                val originalEpoch = transcripts.groupEpoch(ACCOUNT, groupId)
                controller.applyGroupStateForTest(joined.details.group)
                assertFalse(controller.canSendMessages)
                assertEquals(originalEpoch, transcripts.groupEpoch(ACCOUNT, groupId))
                controller.refreshMembersAfterGroupState()
                assertEquals(SelfMembershipFfi.MEMBER, controller.group.selfMembership)
                assertTrue(controller.canSendMessages)
            }
        }

    /** An observer can retry a failed readback even after MDK clears the blocked flag. */
    @Test
    fun clearedBlockKeepsReadbackAvailableAfterTransientFailure() =
        runTest {
            val joined = snapshot("Stayed", admin = true)
            var reads = 0
            val controller =
                controller(initialGroup = joined.withBlockedLeave().details.group) {
                    if (reads++ == 0) error("Roster temporarily unavailable")
                    joined
                }
            controller.clearedAfter {
                controller.applyGroupStateForTest(joined.details.group)
                assertFalse(controller.refreshManagementState())
                assertTrue(controller.showsBlockedLeave)
                assertTrue(controller.blockedLeaveNeedsReadback)
                assertTrue(controller.canCancelBlockedLeave)
                assertTrue(controller.cancelBlockedLeave())
                assertTrue(controller.canSendMessages)
            }
        }

    @Test
    fun perLeafDetailsAreValidatedBeforeIdentityDeduplication() =
        runTest {
            val expected = snapshot("Multi-device", admin = true)
            val self = expected.details.members.single()
            val peer = peerOf(self)
            expected.details.members = listOf(self, self, peer, peer, peer)
            expected.details.mlsState.memberCount = 5u
            val controller = controller { expected }
            controller.clearedAfter {
                controller.refreshManagementState()
                assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
                assertEquals(2, controller.members.size)
                assertEquals(expected.managementState, controller.managementState)
            }
        }

    @Test
    fun earlierSnapshotCannotOverwriteTheNewerRosterOrCapabilities() =
        runTest {
            val old = CompletableDeferred<GroupConversationSnapshotFfi>()
            var calls = 0
            val expected = snapshot("Newer", admin = false)
            val controller = controller { if (calls++ == 0) old.await() else expected }
            controller.clearedAfter {
                val first = async(start = CoroutineStart.UNDISPATCHED) { controller.refreshManagementState() }
                controller.refreshManagementState()
                old.complete(snapshot("Old", admin = true))
                first.await()
                assertEquals("Newer", controller.group.name)
                assertEquals(expected.managementState, controller.managementState)
            }
        }

    @Test
    fun disposedControllerCannotPublishALateSuccessfulSnapshot() =
        runTest {
            val reply = CompletableDeferred<GroupConversationSnapshotFfi>()
            val controller = controller { reply.await() }
            val first = async(start = CoroutineStart.UNDISPATCHED) { controller.refreshManagementState() }
            controller.onCleared()
            reply.complete(snapshot("Late", admin = false))
            first.await()
            assertEquals("Timeline group", controller.group.name)
            assertNull(controller.managementState)
        }

    @Test
    fun committedProfileChangeSupersedesAnEarlierDetailsRead() =
        runTest {
            val reply = CompletableDeferred<GroupConversationSnapshotFfi>()
            val controller = controller { reply.await() }
            controller.clearedAfter {
                val first = async(start = CoroutineStart.UNDISPATCHED) { controller.refreshManagementState() }
                assertTrue(controller.updateGroupProfile("Just committed", "Updated description"))
                reply.complete(snapshot("Old name", admin = false))
                assertFalse(first.await())
                assertEquals("Just committed", controller.group.name)
                assertEquals("Updated description", controller.group.description)
                assertNull(controller.managementState)
            }
        }

    @Test
    fun invalidJoinedRosterDoesNotPublishManagementAsThoughTheDetailsWereValid() =
        runTest {
            val invalid = snapshot("Invalid", admin = false)
            invalid.details.members = emptyList()
            val controller = controller { invalid }
            controller.clearedAfter {
                controller.refreshManagementState()
                assertEquals("Timeline group", controller.group.name)
                assertNull(controller.managementState)
                assertEquals(GroupRosterLoadState.INCONSISTENT, controller.memberRosterState)
            }
        }

    @Test
    fun aSnapshotForAnotherGroupOrAccountCannotReplaceThisConversationsState() =
        runTest {
            for (wrongGroup in listOf(false, true)) {
                val foreign = snapshot("Foreign", admin = true)
                if (wrongGroup) {
                    foreign.details.group.groupIdHex = "ee".repeat(32)
                } else {
                    foreign.managementState.myAccountIdHex = "ff".repeat(32)
                }
                val controller = controller { foreign }
                controller.clearedAfter {
                    controller.refreshManagementState()
                    assertEquals("Timeline group", controller.group.name)
                    assertNull(controller.managementState)
                }
            }
        }

    @Test
    fun aLateMemberProjectionCannotRestoreCapabilitiesAfterATerminalSelfLeave() =
        runTest {
            val left = conversationTimelineTestGroup().copy(selfMembership = SelfMembershipFfi.LEFT)
            val controller = controller(initialGroup = left) { snapshot("Old member frontier", admin = true) }
            controller.clearedAfter {
                controller.refreshManagementState()
                assertEquals(SelfMembershipFfi.LEFT, controller.group.selfMembership)
                assertTrue(controller.members.isEmpty())
                assertNull(controller.managementState)
            }
        }

    @Test
    fun profileRemovalRechecksRevokedAuthorityInsideTheCommitLock() =
        runTest {
            var calls = 0
            val initial = snapshot("Before", admin = true)
            val peer = peerOf(initial.details.members.single())
            initial.details.members = initial.details.members + peer
            initial.details.mlsState.memberCount = 2u
            val revoked = snapshot("Revoked", admin = false)
            revoked.details.members = revoked.details.members + peer
            revoked.details.mlsState.memberCount = 2u
            val controller = controller { if (calls++ == 0) initial else revoked }
            controller.clearedAfter {
                controller.refreshManagementState()
                assertTrue(controller.isSelfAdmin)
                assertFalse(
                    controller.removeMember(
                        controller.members.single { it.memberIdHex == peer.memberIdHex },
                        refreshAuthorityBeforeCommit = true,
                    ),
                )
                assertEquals(2, calls)
                assertFalse(controller.isSelfAdmin)
                assertNotNull(controller.lastMutationError)
            }
        }

    @Test
    fun failedAuthoritativeRefreshCannotReuseEarlierRemovalPermission() =
        runTest {
            var calls = 0
            val initial = snapshot("Before", admin = true)
            val peer = peerOf(initial.details.members.single())
            initial.details.members = initial.details.members + peer
            initial.details.mlsState.memberCount = 2u
            val controller =
                controller {
                    if (calls++ == 0) initial else throw IllegalStateException("network unavailable")
                }
            controller.clearedAfter {
                controller.refreshManagementState()
                assertFalse(
                    controller.removeMember(
                        controller.members.single { it.memberIdHex == peer.memberIdHex },
                        refreshAuthorityBeforeCommit = true,
                    ),
                )
                assertEquals(2, calls)
                assertNotNull(controller.lastMutationError)
                assertTrue(controller.members.any { it.memberIdHex == peer.memberIdHex })
            }
        }

    /** Competing accepted snapshots must not credit this removal's own reads when each of those is overtaken. */
    @Test
    fun supersededRemovalReadCannotBorrowAnotherSnapshotsAuthorityEpoch() =
        runTest {
            var removing = false
            var overtaking = false
            var ownReads = 0
            val initial = snapshot("Before", admin = true)
            val peer = peerOf(initial.details.members.single())
            initial.details.members = initial.details.members + peer
            initial.details.mlsState.memberCount = 2u
            val newer = snapshot("Newer", admin = true)
            newer.details.members = initial.details.members
            newer.details.mlsState.memberCount = 2u
            lateinit var controller: ConversationController
            controller =
                controller {
                    if (removing) {
                        ownReads += 1
                        removing = false
                        overtaking = true
                        assertTrue(controller.refreshManagementState())
                        overtaking = false
                        removing = true
                        initial
                    } else {
                        if (overtaking) newer else initial
                    }
                }
            controller.clearedAfter {
                assertTrue(controller.refreshManagementState())
                removing = true
                assertFalse(
                    controller.removeMember(
                        controller.members.single { it.memberIdHex == peer.memberIdHex },
                        refreshAuthorityBeforeCommit = true,
                    ),
                )
                assertEquals(MAX_ROSTER_AUTHORITY_READS, ownReads)
                assertEquals("Newer", controller.group.name)
                assertTrue(controller.members.any { it.memberIdHex == peer.memberIdHex })
                assertEquals(AppText.Resource(R.string.error_try_again), controller.lastMutationError?.message)
            }
        }

    /** A native role failure stays visible when a successful readback confirms the role did not change. */
    @Test
    fun promotionFailureRetainsNativeDiagnosticWhenReadbackIsUnchanged() =
        runTest {
            val initial = snapshot("Before", admin = true)
            val peer = peerOf(initial.details.members.single())
            initial.details.members = initial.details.members + peer
            initial.details.mlsState.memberCount = 2u
            val promotions = AtomicInteger()
            val marmot =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, _ ->
                    when (method.name.substringBefore('-')) {
                        "promoteAdminDetailed" -> {
                            promotions.incrementAndGet()
                            error("synthetic native rejection")
                        }
                        "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                        else -> error("Unexpected native method ${method.name}")
                    }
                } as MarmotInterface
            var reads = 0
            val controller =
                controller(runtime = AppMarmotRuntime("test", marmot)) {
                    reads++
                    initial
                }
            controller.clearedAfter {
                assertTrue(controller.refreshManagementState())
                val currentPeer = controller.members.single { it.memberIdHex == peer.memberIdHex }
                assertFalse(controller.setMemberAdmin(currentPeer, admin = true))
                assertEquals(1, promotions.get())
                assertEquals(2, reads)
                assertEquals(AppText.Resource(R.string.error_try_again), controller.lastMutationError?.message)
                val report = checkNotNull(controller.lastMutationError).report
                assertTrue(report.contains("operation=GROUP_MEMBER_ADMIN_UPDATE"))
                assertFalse(controller.group.admins.contains(peer.memberIdHex))
            }
        }

    /** A replaced runtime ends the removal. A new generation of the same runtime does not, and only restarts it. */
    @Test
    fun retiredProfileRemovalCannotPresentAStaleRosterFailureToTheNewRuntime() =
        runTest {
            var calls = 0
            val initial = snapshot("Before", admin = true)
            val peer = peerOf(initial.details.members.single())
            initial.details.members = initial.details.members + peer
            initial.details.mlsState.memberCount = 2u
            lateinit var controller: ConversationController
            controller =
                controller {
                    if (calls++ > 0) {
                        val marmot = invitationFailureRuntime(IllegalStateException("retired"), mutableListOf()).marmot
                        controller.appState.wipeRuntimeState(restored = ACCOUNT)
                        controller.appState.replaceRuntime(AppMarmotRuntime("replacement", marmot))
                    }
                    initial
                }
            controller.clearedAfter {
                controller.refreshManagementState()
                val previousToast = controller.appState.toast
                assertFalse(
                    controller.removeMember(
                        controller.members.single { it.memberIdHex == peer.memberIdHex },
                        refreshAuthorityBeforeCommit = true,
                    ),
                )
                assertEquals(2, calls)
                assertEquals(previousToast, controller.appState.toast)
                assertNull(controller.lastMutationError)
            }
        }

    /** Models a native leave request whose projected LEFT is still provisional. */
    private fun GroupConversationSnapshotFfi.withBlockedLeave() =
        copy(
            details =
                details.copy(
                    group =
                        details.group.copy(
                            selfMembership = SelfMembershipFfi.LEFT,
                            leaveRequestPending = true,
                            leaveRequestedAtMs = 1uL,
                            leaveBlocked = true,
                        ),
                ),
            managementState =
                managementState.copy(
                    leaveRequestPending = true,
                    leaveRequestedAtMs = 1uL,
                    leaveBlocked = true,
                    canCancelLeave = true,
                ),
        )

    /** Installs the native cancellation stub alongside the injected snapshot reader. */
    private fun ConversationController.installCancelLeaveStub(cancel: (Any?, Any?) -> Unit) {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                check(method.name == "cancelLeave")
                val arguments = checkNotNull(args)
                cancel(arguments[0], arguments[1])
            } as MarmotInterface
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(appState, AppMarmotRuntime(rootPath = "test", marmot = marmot))
    }

    /** Builds a conversation controller whose group snapshot reads come from the given reader. */
    private fun controller(
        initialGroup: AppGroupRecordFfi = conversationTimelineTestGroup(),
        runtime: AppMarmotRuntime? = null,
        read: suspend () -> GroupConversationSnapshotFfi,
    ): ConversationController {
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { SELF },
                accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = runtime,
            )
        return ConversationController(
            appState = state,
            initialGroup = initialGroup,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupSnapshotReader = { account, group ->
                assertEquals(ACCOUNT, account)
                assertEquals(ConversationTimelineTestIds.GROUP_ID, group)
                read()
            },
            groupProfileUpdater = { _, _, _, _ -> },
        )
    }

    private fun peerOf(self: GroupMemberDetailsFfi) =
        self.copy(
            memberIdHex = "cc".repeat(32),
            account = null,
            local = false,
            isAdmin = false,
            isSelf = false,
        )

    /** Runs [block], then clears this controller however the block exits. */
    private inline fun <T> ConversationController.clearedAfter(block: () -> T): T =
        try {
            block()
        } finally {
            onCleared()
        }

    private fun snapshot(
        name: String,
        admin: Boolean,
    ) = groupConversationSnapshotFixture(name, admin)

    private companion object {
        const val ACCOUNT = "alice"
        val SELF = ConversationTimelineTestIds.ACCOUNT_ID
    }
}
