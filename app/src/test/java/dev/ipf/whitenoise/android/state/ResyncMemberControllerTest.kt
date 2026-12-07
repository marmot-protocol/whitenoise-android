package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupInviteResultFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Re-sync through the real controller: the native remove and invite are the only substituted calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ResyncMemberControllerTest {
    @Test
    fun resyncRemovesThenInvitesAgainKeepingTheAdminRoleWithOneNotice() =
        runTest {
            val fixture = Fixture(peerIsAdmin = true)
            fixture.use {
                assertTrue(fixture.resync())
                assertEquals(listOf("prewarm", "remove", "invite:[$PEER] admins:[$PEER]"), fixture.calls)
                assertTrue(PEER in fixture.controller.group.admins)
                val notice = fixture.state.transientNotice?.title
                assertEquals(AppText.Resource(R.string.toast_resync_member_sending), notice)
            }
        }

    @Test
    fun fewerDevicesBackSaysHowManyWereAdded() =
        runTest {
            val fixture = Fixture(devicesBefore = 2u, devicesAfter = 1u)
            fixture.use {
                assertTrue(fixture.resync())
                assertEquals("invite:[$PEER] admins:[]", fixture.calls.last())
                val notice = fixture.state.currentPartialNotice()
                assertEquals(AppText.Resource(R.string.toast_resync_member_partial, listOf(1, 2)), notice?.title)
                assertEquals(TransientNoticeKind.Partial, notice?.kind)
            }
        }

    @Test
    fun failedPreflightChangesNothing() =
        runTest {
            val fixture = Fixture(preflightFailure = IllegalStateException("no KeyPackages"))
            fixture.use {
                assertFalse(fixture.resync())
                assertEquals(listOf("prewarm"), fixture.calls)
                assertTrue(fixture.controller.members.any { it.memberIdHex == PEER })
                assertEquals(AppText.Resource(R.string.toast_couldnt_resync_member), fixture.state.toast?.title)
            }
        }

    @Test
    fun failedInvitationAfterTheRemovalSaysTheMemberWasNotAddedBack() =
        runTest {
            for (failure in listOf(IllegalStateException("relay refused"), declinedByWaiting())) {
                val fixture = Fixture(inviteFailure = failure)
                fixture.use {
                    assertFalse(fixture.resync())
                    assertEquals(listOf("prewarm", "remove", "invite:[$PEER] admins:[]"), fixture.calls)
                    assertFalse(fixture.controller.members.any { it.memberIdHex == PEER })
                    assertEquals(
                        AppText.Resource(R.string.toast_resync_member_not_readded),
                        fixture.state.toast?.title,
                    )
                }
            }
        }

    @Test
    fun ownMemberRowIsNeverResynced() =
        runTest {
            val fixture = Fixture()
            fixture.use {
                fixture.controller.refreshManagementState()
                val self = fixture.controller.members.single { it.memberIdHex == SELF }
                val prewarm: suspend (String, String) -> Unit = { _, _ -> fixture.calls += "prewarm" }
                assertFalse(fixture.controller.resyncMember(self, prewarmKeyPackages = prewarm))
                assertTrue(fixture.calls.isEmpty())
            }
        }

    private fun declinedByWaiting() = GroupChangeDeclinedException(MarmotKitException.GroupCatchingUp(GROUP))

    private class Fixture(
        peerIsAdmin: Boolean = false,
        private val devicesBefore: UInt = 1u,
        private val devicesAfter: UInt = devicesBefore,
        private val preflightFailure: Throwable? = null,
        private val inviteFailure: Throwable? = null,
    ) {
        val calls = mutableListOf<String>()
        private var current =
            snapshot(listOf(SELF, PEER), if (peerIsAdmin) listOf(SELF, PEER) else listOf(SELF), devicesBefore)

        val state: WhiteNoiseAppState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { ref -> if (ref == ACCOUNT) SELF else ref },
                accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("resync-test", native()),
            )
        val controller: ConversationController =
            ConversationController(
                appState = state,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupSnapshotReader = { _, _ -> current },
                initialAdminInviteWriter = { _, _, members, admins ->
                    calls += "invite:$members admins:$admins"
                    inviteFailure?.let { throw it }
                    current = snapshot(listOf(SELF) + members, listOf(SELF) + admins, devicesAfter)
                    val summary =
                        SendSummaryFfi(
                            1u,
                            emptyList(),
                            SendAcceptDispositionFfi.PUBLISHED,
                            SendMaintenanceDispositionFfi.READY,
                        )
                    val outcomes =
                        members.map { MemberResolutionOutcomeFfi(it, MemberResolutionStatusFfi.SELECTED, devicesAfter) }
                    val invite = InviteMembersResultFfi(summary, outcomes)
                    GroupInviteResultFfi(invite, current.details, current.managementState)
                },
            )

        suspend fun resync(): Boolean {
            controller.refreshManagementState()
            val peer = controller.members.single { it.memberIdHex == PEER }
            return controller.resyncMember(
                peer,
                prewarmKeyPackages = { _, _ ->
                    calls += "prewarm"
                    preflightFailure?.let { throw it }
                },
                removalPending = { false },
            )
        }

        inline fun use(block: () -> Unit) {
            try {
                block()
            } finally {
                controller.onCleared()
            }
        }

        /** Only the removal reaches the native runtime; the invitation goes through the controller's writer. */
        private fun native(): MarmotInterface {
            val loader = MarmotInterface::class.java.classLoader
            val metadata =
                Proxy.newProxyInstance(loader, arrayOf(MarmotInterface::class.java)) { proxy, method, arguments ->
                    when (val name = method.name.substringBefore('-')) {
                        "equals" -> proxy === arguments?.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "ResyncTestRuntime"
                        "recordHostTiming" -> dev.ipf.marmotkit.ProductRecordResultFfi.IGNORED_DISABLED
                        else -> error("Unexpected test runtime call: $name")
                    }
                } as MarmotInterface
            return object : MarmotInterface by metadata {
                override suspend fun removeMembersDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                ): GroupMutationResultFfi {
                    assertEquals(listOf(PEER), memberRefs)
                    calls += "remove"
                    current = snapshot(listOf(SELF), listOf(SELF), devicesBefore)
                    return testGroupMutationResult(listOf(SELF), listOf(SELF), SELF, ACCOUNT)
                        .copy(details = current.details, managementState = current.managementState)
                }
            }
        }
    }

    private companion object {
        const val ACCOUNT = "alice"
        val SELF = ConversationTimelineTestIds.ACCOUNT_ID
        val PEER = "cc".repeat(32)
        val GROUP = ConversationTimelineTestIds.GROUP_ID

        fun snapshot(
            ids: List<String>,
            admins: List<String>,
            peerDevices: UInt,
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
                            deviceCount = if (id == SELF) 1u else peerDevices,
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
