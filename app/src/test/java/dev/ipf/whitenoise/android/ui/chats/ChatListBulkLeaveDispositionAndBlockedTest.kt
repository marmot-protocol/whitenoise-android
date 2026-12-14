package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.BulkLeaveExecutionResult
import dev.ipf.whitenoise.android.state.BulkLeavePreparation
import dev.ipf.whitenoise.android.state.ChatDepartureStage
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.leaveKeepHistoryFromChatList
import dev.ipf.whitenoise.android.state.noChatRowActions
import dev.ipf.whitenoise.android.state.prepareBulkLeaveKeepHistory
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Regressions for queued ACCEPTED_PENDING leaves, last-admin blocked leaves, and pending invites (#5157). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListBulkLeaveDispositionAndBlockedTest {
    private val selfMember = AppGroupMemberRecordFfi(SELF_HEX, null, true)
    private val peerMember = AppGroupMemberRecordFfi(PEER_HEX, null, false)
    private val otherAdmin = AppGroupMemberRecordFfi(OTHER_ADMIN_HEX, null, true)

    @Test
    fun acceptedPendingLeaveStaysPendingAndDoesNotRetireRosterOnMemberOrAdminDemotePaths() =
        runBlocking {
            val fixture = FakeBulkLeaveMarmot()
            val leftRow =
                chatRow("queued-member").copy(
                    title = "Queued member",
                    groupName = "Queued member",
                    selfMembership = SelfMembershipFfi.LEFT,
                    leaveRequestPending = false,
                )
            fixture.putGroup(
                id = "queued-member",
                name = "Queued member",
                members = listOf(selfMember, otherAdmin),
                admins = listOf(OTHER_ADMIN_HEX),
                leaveDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                rowAfterLeave = leftRow,
            )
            val demoteLeftRow =
                chatRow("queued-admin").copy(
                    title = "Queued admin",
                    groupName = "Queued admin",
                    selfMembership = SelfMembershipFfi.LEFT,
                    leaveRequestPending = false,
                )
            fixture.putGroup(
                id = "queued-admin",
                name = "Queued admin",
                members = listOf(selfMember, otherAdmin),
                admins = listOf(SELF_HEX, OTHER_ADMIN_HEX),
                requiresSelfDemote = true,
                leaveDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                rowAfterLeave = demoteLeftRow,
            )
            val state = appState(fixture.proxy())
            val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
            try {
                val memberStages = mutableListOf<ChatDepartureStage>()
                val memberResult = controller.leaveKeepHistoryFromChatList("queued-member") { memberStages += it }
                assertEquals(BulkLeaveExecutionResult.Pending, memberResult)
                assertFalse(ChatDepartureStage.LEFT in memberStages)
                assertFalse(ChatDepartureStage.COMPLETED in memberStages)
                assertFalse("queued-member" in controller.removedGroupIds)

                val adminStages = mutableListOf<ChatDepartureStage>()
                val adminResult = controller.leaveKeepHistoryFromChatList("queued-admin") { adminStages += it }
                assertEquals(BulkLeaveExecutionResult.Pending, adminResult)
                assertTrue(ChatDepartureStage.ADMIN_DEMOTED in adminStages)
                assertFalse(ChatDepartureStage.LEFT in adminStages)
                assertFalse(ChatDepartureStage.COMPLETED in adminStages)
                assertFalse("queued-admin" in controller.removedGroupIds)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun leaveBlockedWithPendingRequestReportsLastAdminBlockedAtCapture() {
        val blockedRow =
            chatRow("blocked-1").copy(
                title = "Last admin blocked",
                groupName = "Last admin blocked",
                leaveRequestPending = true,
                leaveBlocked = true,
            )
        val blockedItem =
            chatListItemFromProjection(
                blockedRow,
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember, peerMember),
            )
        val eligibleItem =
            chatListItemFromProjection(
                chatRow("eligible-1").copy(title = "Eligible", groupName = "Eligible"),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember, peerMember),
            )
        val capture = blockedItem.bulkLeaveCaptureIneligibility(SELF_HEX)
        assertEquals(ChatDepartureOutcome.BLOCKED, capture?.outcome)
        assertEquals(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN, capture?.reason)
        assertEquals(
            R.string.chat_bulk_leave_reason_leave_blocked_last_admin,
            bulkLeaveBlockReasonLabel(capture?.reason),
        )
        val state = appState(FakeBulkLeaveMarmot().proxy())
        val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
        try {
            val request =
                requireNotNull(
                    captureBulkLeaveKeepHistory(
                        listOf(eligibleItem, blockedItem),
                        controller,
                        state,
                        GroupTitleCopy.Default,
                    ),
                )
            assertEquals(ChatDepartureOutcome.BLOCKED, request.preResolvedOutcomes["blocked-1"])
            assertEquals(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN, request.preResolvedReasons["blocked-1"])
        } finally {
            controller.onCleared()
        }
    }

    @Test
    fun leaveBlockedWithPendingRequestReportsLastAdminBlockedAtPreflightAndExecution() =
        runBlocking {
            val fixture = FakeBulkLeaveMarmot()
            fixture.putGroup(
                id = "blocked-1",
                name = "Last admin blocked",
                members = listOf(selfMember, peerMember),
                admins = listOf(SELF_HEX),
                leaveRequestPending = true,
                leaveBlocked = true,
            )
            fixture.putGroup(
                id = "eligible-1",
                name = "Eligible",
                members = listOf(selfMember, peerMember),
                admins = listOf(OTHER_ADMIN_HEX),
                rowAfterLeave =
                    chatRow("eligible-1").copy(
                        title = "Eligible",
                        groupName = "Eligible",
                        leaveRequestPending = true,
                        leaveBlocked = true,
                    ),
            )
            val state = appState(fixture.proxy())
            val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
            try {
                assertEquals(
                    BulkLeavePreparation.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN),
                    controller.prepareBulkLeaveKeepHistory("blocked-1"),
                )
                assertEquals(
                    BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN),
                    controller.leaveKeepHistoryFromChatList("blocked-1"),
                )
                assertEquals(
                    BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN),
                    controller.leaveKeepHistoryFromChatList("eligible-1"),
                )
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun pendingInviteWithCanStartLeaveFalseReportsPendingInviteNotAlreadyLeft() {
        val inviteActions = noChatRowActions().copy(canDeleteLocal = true)
        val inviteItem =
            chatListItemFromProjection(
                chatRow("invite-1").copy(
                    title = "New invite",
                    groupName = "New invite",
                    pendingConfirmation = true,
                ),
                activeAccountIdHex = SELF_HEX,
                actions = inviteActions,
            )
        val inviteIneligibility = inviteItem.bulkLeaveCaptureIneligibility(SELF_HEX)
        assertEquals(ChatDepartureOutcome.BLOCKED, inviteIneligibility?.outcome)
        assertEquals(BulkLeaveBlockReason.PENDING_INVITE, inviteIneligibility?.reason)

        val genericBlockedItem =
            chatListItemFromProjection(
                chatRow("generic-blocked").copy(title = "Busy group", groupName = "Busy group"),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember, peerMember),
                actions = inviteActions,
            )
        val genericIneligibility = genericBlockedItem.bulkLeaveCaptureIneligibility(SELF_HEX)
        assertEquals(ChatDepartureOutcome.BLOCKED, genericIneligibility?.outcome)
        assertNull(genericIneligibility?.reason)

        val departedItem =
            chatListItemFromProjection(
                chatRow("departed-1").copy(
                    title = "Departed group",
                    groupName = "Departed group",
                    selfMembership = SelfMembershipFfi.LEFT,
                ),
                activeAccountIdHex = SELF_HEX,
                actions = inviteActions,
            )
        val departedIneligibility = departedItem.bulkLeaveCaptureIneligibility(SELF_HEX)
        assertEquals(ChatDepartureOutcome.BLOCKED, departedIneligibility?.outcome)
        assertEquals(BulkLeaveBlockReason.ALREADY_LEFT, departedIneligibility?.reason)
    }

    private fun appState(marmot: MarmotInterface): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { SELF_HEX },
            accounts = listOf(AccountSummaryFfi(ACCOUNT_A, SELF_HEX, true, false, false, true, false)),
            activeAccountRef = ACCOUNT_A,
            initialMarmotRuntime = AppMarmotRuntime("test", marmot),
        )
    }

    private class FakeBulkLeaveMarmot {
        private data class GroupEntry(
            val row: ChatListRowFfi,
            val details: GroupDetailsFfi,
            val management: GroupManagementStateFfi,
            val demoteMutation: GroupMutationResultFfi,
            val leaveDisposition: SendAcceptDispositionFfi,
            val rowAfterLeave: ChatListRowFfi,
        )

        private val groups = linkedMapOf<String, GroupEntry>()
        private val leftIds = mutableSetOf<String>()

        @Suppress("LongParameterList")
        fun putGroup(
            id: String,
            name: String,
            members: List<AppGroupMemberRecordFfi>,
            admins: List<String>,
            leaveRequestPending: Boolean = false,
            leaveBlocked: Boolean = false,
            requiresSelfDemote: Boolean = false,
            leaveDisposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
            rowAfterLeave: ChatListRowFfi =
                chatRow(id).copy(title = name, groupName = name, leaveRequestPending = true),
        ) {
            val row =
                chatRow(id).copy(
                    title = name,
                    groupName = name,
                    leaveRequestPending = leaveRequestPending,
                    leaveBlocked = leaveBlocked,
                )
            val mutation = testGroupMutationResult(members.map { it.memberIdHex }, admins, SELF_HEX, ACCOUNT_A)
            val record =
                mutation.details.group.copy(
                    groupIdHex = id,
                    name = name,
                    leaveRequestPending = leaveRequestPending,
                    leaveBlocked = leaveBlocked,
                )
            val details =
                mutation.details.copy(
                    group = record,
                    mlsState = mutation.details.mlsState.copy(groupIdHex = id),
                )
            val isSelfAdmin = admins.any { it.equals(SELF_HEX, ignoreCase = true) }
            val isLastAdmin = admins.size == 1 && isSelfAdmin
            val management =
                mutation.managementState.copy(
                    isSelfAdmin = isSelfAdmin,
                    isLastAdmin = isLastAdmin,
                    canLeave = !isLastAdmin && !leaveRequestPending && !leaveBlocked && !requiresSelfDemote,
                    requiresSelfDemoteBeforeLeave = requiresSelfDemote,
                    leaveRequestPending = leaveRequestPending,
                    leaveBlocked = leaveBlocked,
                )
            groups[id] = GroupEntry(row, details, management, mutation, leaveDisposition, rowAfterLeave)
        }

        fun proxy(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, arguments ->
                val name = method.name.substringBefore('-')
                val groupId = arguments?.getOrNull(1) as? String
                when (name) {
                    "chatListRow" -> groups[groupId]?.let { if (groupId in leftIds) it.rowAfterLeave else it.row }
                    "groupDetails" -> groups[groupId]?.details
                    "groupManagementState" -> groups[groupId]?.management
                    "selfDemoteAdminDetailed" -> groups[groupId]?.demoteMutation
                    "leaveGroup" -> {
                        if (groupId != null) leftIds += groupId
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = emptyList(),
                            acceptDisposition =
                                groups[groupId]?.leaveDisposition ?: SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    }
                    "messageDrafts" -> emptyList<Any>()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> null
                }
            } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT_A = "personal"
        val SELF_HEX = "1".repeat(64)
        val PEER_HEX = "2".repeat(64)
        val OTHER_ADMIN_HEX = "3".repeat(64)
    }
}
