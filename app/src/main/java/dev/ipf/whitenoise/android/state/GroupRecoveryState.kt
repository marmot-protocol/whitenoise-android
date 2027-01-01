package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi

/** Finds an invitation only when every user-reviewed field still matches the current engine status. */
@Suppress("MaxLineLength") // Extension receiver plus generated FFI types exceed the project threshold.
internal fun GroupRecoveryStatusFfi.matchingRejoinInvitation(displayed: GroupRejoinInvitationFfi): GroupRejoinInvitationFfi? =
    rejoinInvitations.firstOrNull {
        it.welcomeIdHex == displayed.welcomeIdHex &&
            it.localStateToken == displayed.localStateToken &&
            it.welcomerAccountIdHex == displayed.welcomerAccountIdHex &&
            it.epoch == displayed.epoch
    }

/** This status without the invitation that the welcome [welcomeIdHex] made. */
internal fun GroupRecoveryStatusFfi.withoutInvitation(welcomeIdHex: String): GroupRecoveryStatusFfi =
    copy(rejoinInvitations = rejoinInvitations.filterNot { it.welcomeIdHex == welcomeIdHex })

/** Who a native recovery call was made for, captured before it. */
internal class GroupRecoveryCall(
    val accountRef: String,
    val groupIdHex: String,
    val runtimeGeneration: Int,
    val epoch: Long,
)
