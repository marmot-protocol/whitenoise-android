package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.GroupProjector

internal enum class GroupRosterLoadState {
    LOADING,
    READY,
    FAILED,
    INCONSISTENT,
}

internal enum class GroupRosterRefreshEvent {
    STARTED,
    SUCCEEDED,
    FAILED,
    INCONSISTENT,
}

internal fun reduceGroupRosterLoadState(
    current: GroupRosterLoadState,
    event: GroupRosterRefreshEvent,
): GroupRosterLoadState =
    when (event) {
        GroupRosterRefreshEvent.STARTED ->
            if (current == GroupRosterLoadState.READY) {
                current
            } else {
                GroupRosterLoadState.LOADING
            }
        GroupRosterRefreshEvent.SUCCEEDED -> GroupRosterLoadState.READY
        GroupRosterRefreshEvent.FAILED ->
            if (current == GroupRosterLoadState.READY) {
                current
            } else {
                GroupRosterLoadState.FAILED
            }
        GroupRosterRefreshEvent.INCONSISTENT -> GroupRosterLoadState.INCONSISTENT
    }

internal fun restoreGroupRosterLoadStateAfterCancellation(
    previous: GroupRosterLoadState,
    current: GroupRosterLoadState,
): GroupRosterLoadState =
    if (current != GroupRosterLoadState.LOADING) {
        current
    } else {
        previous.takeUnless { it == GroupRosterLoadState.LOADING } ?: GroupRosterLoadState.FAILED
    }

internal class GroupRosterLoadTracker(
    initial: GroupRosterLoadState,
) {
    var state by mutableStateOf(initial)
        private set

    /** True until a refresh first settles; a cancelled read is not an outcome, and a retry's LOADING follows one. */
    var awaitingFirstOutcome by mutableStateOf(initial == GroupRosterLoadState.LOADING)
        private set

    private var lastSettledState =
        initial.takeUnless { it == GroupRosterLoadState.LOADING }
            ?: GroupRosterLoadState.FAILED

    /** Applies [event]; any non-loading result becomes the last settled state and ends the first load. */
    fun transition(event: GroupRosterRefreshEvent) {
        state = reduceGroupRosterLoadState(state, event)
        if (state != GroupRosterLoadState.LOADING) {
            lastSettledState = state
            awaitingFirstOutcome = false
        }
    }

    fun restoreAfterCancellation() {
        state =
            restoreGroupRosterLoadStateAfterCancellation(
                previous = lastSettledState,
                current = state,
            )
    }
}

internal data class AppliedGroupDetails(
    val group: AppGroupRecordFfi,
    val members: List<AppGroupMemberRecordFfi>,
)

internal enum class GroupRosterInvariant {
    GROUP_ID_MISMATCH,
    EMPTY_JOINED_ROSTER,
    LOCAL_MEMBER_MISSING,
    MEMBER_COUNT_MISMATCH,
}

internal data class GroupRosterResolution(
    val applied: AppliedGroupDetails,
    val invariant: GroupRosterInvariant?,
    val uniqueMemberCount: Int,
    val mlsMemberCount: UInt,
    val containsLocalMember: Boolean,
)

internal fun applyAuthoritativeGroupDetails(details: GroupDetailsFfi): AppliedGroupDetails =
    AppliedGroupDetails(
        group = details.group,
        members =
            GroupProjector.identityDistinctMembers(
                details.members.map { member ->
                    AppGroupMemberRecordFfi(
                        memberIdHex = member.memberIdHex,
                        account = member.account,
                        local = member.local,
                    )
                },
            ),
    )

internal fun resolveAuthoritativeGroupRoster(
    details: GroupDetailsFfi,
    activeAccountIdHex: String?,
): GroupRosterResolution {
    val applied = applyAuthoritativeGroupDetails(details)
    val uniqueMemberCount = GroupProjector.uniqueMemberCount(applied.members)
    val containsLocalMember = details.holdsAccount(activeAccountIdHex)
    val activeJoinedGroup =
        details.group.selfMembership == SelfMembershipFfi.MEMBER &&
            !details.group.pendingConfirmation
    val invariant =
        when {
            !activeJoinedGroup -> null
            uniqueMemberCount == 0 -> GroupRosterInvariant.EMPTY_JOINED_ROSTER
            !containsLocalMember -> GroupRosterInvariant.LOCAL_MEMBER_MISSING
            details.members.size.toLong() !=
                details.mlsState.memberCount.toLong() -> GroupRosterInvariant.MEMBER_COUNT_MISMATCH
            else -> null
        }
    return GroupRosterResolution(
        applied = applied,
        invariant = invariant,
        uniqueMemberCount = uniqueMemberCount,
        mlsMemberCount = details.mlsState.memberCount,
        containsLocalMember = containsLocalMember,
    )
}

/** Whether the user, whose account is [accountIdHex], is one of the members these details list. */
private fun GroupDetailsFfi.holdsAccount(accountIdHex: String?): Boolean =
    members.any { member ->
        member.isSelf || (accountIdHex != null && member.memberIdHex.equals(accountIdHex, ignoreCase = true))
    }

/**
 * These details with the leave request that [known], the group as MDK last reported it, has. MDK answers a read of the
 * details without the request, so they only say that the user left or is a member. A last admin whose leave is held
 * back still gets the chat's pictures, and a leave that waits for the relays still withholds them (#6279). The page
 * keeps the request until a report of the group, or a member list without the user, ends it. Details that call the
 * user a member again after a leave was held back say that it was taken back, so they are left as they are.
 */
internal fun GroupDetailsFfi.keepingLeaveOf(
    known: AppGroupRecordFfi,
    accountIdHex: String?,
): GroupDetailsFfi {
    val sameLeave =
        when (group.selfMembership) {
            SelfMembershipFfi.LEFT -> true // A resumed leave also reads as LEFT while the roster still lists us.
            SelfMembershipFfi.MEMBER -> known.leaveRequestPending && !known.leaveBlocked && !known.hasLeft
            else -> false
        }
    val missing = known.leaveRequestPending && !group.leaveRequestPending
    return if (sameLeave && missing && holdsAccount(accountIdHex)) copy(group = group.withLeaveOf(known)) else this
}

/** Whether MDK has recorded that the user left this group. */
private val AppGroupRecordFfi.hasLeft: Boolean get() = selfMembership == SelfMembershipFfi.LEFT

/** Convert the lightweight MDK roster projection without a second details read. */
internal fun applyAuthoritativeGroupRoster(
    currentGroup: AppGroupRecordFfi,
    roster: GroupRosterFfi,
): AppliedGroupDetails =
    AppliedGroupDetails(
        group =
            currentGroup.copy(
                admins = roster.members.filter { it.isAdmin }.map { it.memberIdHex },
                selfMembership = roster.selfMembership,
                unrecoverable = roster.lifecycleState == GroupLifecycleStateFfi.UNRECOVERABLE,
                disbanded = roster.lifecycleState == GroupLifecycleStateFfi.DISBANDED,
                reinitialized =
                    currentGroup.reinitialized || roster.lifecycleState == GroupLifecycleStateFfi.REINITIALIZED,
            ),
        members =
            GroupProjector.identityDistinctMembers(
                roster.members.map { member ->
                    AppGroupMemberRecordFfi(
                        memberIdHex = member.memberIdHex,
                        account = member.account,
                        local = member.local,
                    )
                },
            ),
    )

internal fun resolveAuthoritativeGroupRoster(
    currentGroup: AppGroupRecordFfi,
    roster: GroupRosterFfi,
    activeAccountIdHex: String?,
): GroupRosterResolution {
    val applied = applyAuthoritativeGroupRoster(currentGroup, roster)
    val uniqueMemberCount = GroupProjector.uniqueMemberCount(applied.members)
    val matchesCurrentGroup =
        currentGroup.groupIdHex.trim().equals(roster.groupIdHex.trim(), ignoreCase = true)
    val containsLocalMember =
        roster.members.any { member ->
            member.isSelf ||
                activeAccountIdHex?.let { accountId ->
                    member.memberIdHex.equals(accountId, ignoreCase = true)
                } == true
        }
    val activeJoinedGroup =
        applied.group.selfMembership == SelfMembershipFfi.MEMBER &&
            !applied.group.pendingConfirmation
    val invariant =
        when {
            !matchesCurrentGroup -> GroupRosterInvariant.GROUP_ID_MISMATCH
            !activeJoinedGroup -> null
            uniqueMemberCount == 0 -> GroupRosterInvariant.EMPTY_JOINED_ROSTER
            !containsLocalMember -> GroupRosterInvariant.LOCAL_MEMBER_MISSING
            uniqueMemberCount.toLong() != roster.memberCount.toLong() ->
                GroupRosterInvariant.MEMBER_COUNT_MISMATCH
            else -> null
        }
    return GroupRosterResolution(
        applied = applied,
        invariant = invariant,
        uniqueMemberCount = uniqueMemberCount,
        mlsMemberCount = roster.memberCount,
        containsLocalMember = containsLocalMember,
    )
}

/** A newer canonical group observation invalidated the captured roster read. */
internal class SupersededGroupRosterRead : Exception()
