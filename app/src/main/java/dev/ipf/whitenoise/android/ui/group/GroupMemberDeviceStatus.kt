package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.AccountDevicesAnswer
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ownsAccountDevicesStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.theme.statusColors

/**
 * MDK's linked-device answer as the Members page shows it. An admin sees each disclosed reason on the affected row and
 * can filter by it. [hasAnswer] is false until MDK's answer covers the group, so an unread or incomplete answer never
 * reads as ready. [canSeePeerStatus] is false when the page offers no linked-device choice at all.
 */
internal class GroupMemberDeviceStatus private constructor(
    val canSeePeerStatus: Boolean,
    private val blockers: Map<String, AccountDevicesBlockFfi>,
    private val answeredMembers: Set<String>,
) {
    val hasAnswer: Boolean get() = answeredMembers.isNotEmpty()

    /** The reason MDK disclosed for this member, or null when it named none. */
    fun blockerFor(memberIdHex: String): AccountDevicesBlockFfi? = blockers[memberIdHex.lowercase()]

    /** Whether [filter] lists this member. A specific choice lists only other members the answer covers. */
    fun admits(
        filter: GroupMemberDeviceFilter,
        memberIdHex: String,
        isSelf: Boolean,
    ): Boolean {
        val answered = !isSelf && memberIdHex.lowercase() in answeredMembers
        return when (filter) {
            GroupMemberDeviceFilter.AnyStatus -> true
            GroupMemberDeviceFilter.Ready -> answered && blockerFor(memberIdHex) == null
            GroupMemberDeviceFilter.NeedsUpdate ->
                answered && blockerFor(memberIdHex) == AccountDevicesBlockFfi.NEEDS_UPDATE
        }
    }

    companion object {
        /** For viewers who may not see other members' readiness, and for groups where nobody waits on a device. */
        val Hidden = GroupMemberDeviceStatus(canSeePeerStatus = false, emptyMap(), emptySet())

        /**
         * The status an admin sees for [answer], or [Hidden] for anyone else. A group that already has linked devices,
         * or can never have them, is [Hidden] too: MDK names no member there, now or later (#5881).
         */
        fun of(
            answer: AccountDevicesAnswer?,
            isAdmin: Boolean,
        ): GroupMemberDeviceStatus {
            val blockers = groupAccountDeviceBlockers(answer?.readiness, isAdmin)
            // Null marks a settled group, which has no status left to read.
            val complete =
                when (answer?.readiness?.activation) {
                    AccountDevicesActivationFfi.ELIGIBLE -> true
                    AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                    AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT,
                    AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED,
                    -> blockers.isNotEmpty()
                    AccountDevicesActivationFfi.ALREADY_ENABLED, AccountDevicesActivationFfi.LEGACY_GROUP -> null
                    AccountDevicesActivationFfi.NOT_ADMIN, null -> false
                }
            if (!isAdmin || complete == null) return Hidden
            val verified = answer?.revision?.takeIf { complete && it.membersVerified }
            val covered = verified?.members.orEmpty()
            return GroupMemberDeviceStatus(true, blockers, covered.mapTo(HashSet()) { it.memberIdHex.lowercase() })
        }
    }
}

/** The status for this conversation's Members page. It keeps the last answer while a newer one is being read. */
@Composable
internal fun rememberGroupMemberDeviceStatus(
    controller: ConversationController,
    isDm: Boolean,
): GroupMemberDeviceStatus {
    val devices = controller.accountDevices
    val isAdmin =
        !isDm &&
            linkedDevicesAvailable() &&
            controller.isSelfMember &&
            controller.isSelfAdmin &&
            controller.ownsAccountDevicesStatus()
    val answer = devices.lastAnswer
    return remember(answer, isAdmin) { GroupMemberDeviceStatus.of(answer, isAdmin) }
}

/** The warning beside a member. It takes its own tap and TalkBack focus, so its reason opens without the profile. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberDeviceWarning(
    memberTitle: String,
    block: AccountDevicesBlockFfi,
) {
    var open by remember(block) { mutableStateOf(false) }
    val reason = stringResource(accountDevicesBlockReason(block))
    IconButton(onClick = { open = true }, modifier = Modifier.size(48.dp)) {
        Icon(
            painter = painterResource(R.drawable.ic_warning),
            contentDescription = stringResource(R.string.group_member_device_warning_description, memberTitle, reason),
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.statusColors.warning,
        )
    }
    if (open) {
        WhiteNoiseAlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.group_account_devices_title)) },
            text = { Text(reason) },
            confirmButton = { TextButton(onClick = this.dismiss) { Text(stringResource(R.string.ok)) } },
        )
    }
}

/** The label of a linked-device choice in the menu and on its chip. */
internal fun GroupMemberDeviceFilter.labelRes(): Int =
    when (this) {
        GroupMemberDeviceFilter.AnyStatus -> R.string.member_list_role_all
        GroupMemberDeviceFilter.Ready -> R.string.group_member_device_filter_ready
        GroupMemberDeviceFilter.NeedsUpdate -> R.string.group_member_device_filter_update
    }
