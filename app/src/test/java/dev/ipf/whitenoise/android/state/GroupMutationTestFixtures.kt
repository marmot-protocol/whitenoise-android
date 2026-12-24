package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupInviteResultFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** A group change for the shared test group with members [ids], admins [admins] and self [selfRef]. */
internal fun testGroupMutationResult(
    ids: List<String>,
    admins: List<String>,
    self: String = ConversationTimelineTestIds.ACCOUNT_ID,
    selfRef: String = ConversationTimelineTestIds.ACCOUNT_REF,
): GroupMutationResultFfi {
    val group = conversationTimelineTestGroup().copy(admins = admins)
    val details =
        GroupDetailsFfi(
            group,
            ids.map { id ->
                val local = id == self
                GroupMemberDetailsFfi(id, selfRef.takeIf { local }, local, id in admins, local, "npub-$id", null)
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
            myAccountIdHex = self,
            isSelfAdmin = self in admins,
            isLastAdmin = admins == listOf(self),
            canInvite = self in admins,
            canLeave = self !in admins,
            requiresSelfDemoteBeforeLeave = self in admins,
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
    val sent = SendSummaryFfi(1u, emptyList(), SendAcceptDispositionFfi.PUBLISHED, SendMaintenanceDispositionFfi.READY)
    return GroupMutationResultFfi(sent, details, management)
}

/** Delivers a checked UniFFI error through a proxied suspend call's continuation, which a proxy cannot throw. */
internal fun failSuspendedNativeCall(
    arguments: Array<out Any?>?,
    failure: Throwable,
): Any {
    @Suppress("UNCHECKED_CAST")
    val continuation = arguments?.last() as Continuation<Any?>
    continuation.resumeWith(Result.failure(failure))
    return COROUTINE_SUSPENDED
}

/** Adapts the shared roster fixture to an accepted invite and its resolved members. */
internal fun GroupMutationResultFfi.asTestInviteResult(members: List<String>): GroupInviteResultFfi =
    GroupInviteResultFfi(
        InviteMembersResultFfi(
            summary,
            members.map { MemberResolutionOutcomeFfi(it, MemberResolutionStatusFfi.SELECTED, 1u) },
        ),
        details,
        managementState,
    )

/** Adapts the shared roster fixture to a fast-path plan invite reply (`plan == null`). */
internal fun GroupMutationResultFfi.asTestPlanInviteResult(members: List<String>): InviteMembersWithPlanResultFfi =
    InviteMembersWithPlanResultFfi(
        InviteMembersResultFfi(
            summary,
            members.map { MemberResolutionOutcomeFfi(it, MemberResolutionStatusFfi.SELECTED, 1u) },
        ),
        plan = null,
    )
