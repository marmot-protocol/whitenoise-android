@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.planMemberKey
import dev.ipf.whitenoise.android.ui.group.GroupInviteTracking
import dev.ipf.whitenoise.android.ui.group.GroupPendingInvite
import dev.ipf.whitenoise.android.ui.group.rememberGroupInviteTracking
import dev.ipf.whitenoise.android.ui.group.rememberGroupPendingInvites
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsValue
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Shows that [personHex] is still being invited to [controller]'s group, as one read-only status line. The profile
 * already shows their picture, name and key. Removing an unsent invitation stays on Members and group management, which
 * also own the staged selection. Someone already on the roster gets no line and starts no invitation reads.
 */
@Composable
internal fun ProfileSheetPendingInvite(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    personHex: String,
) {
    if (controller.memberRosterState != GroupRosterLoadState.READY) return
    if (controller.members.any { it.memberIdHex.equals(personHex, ignoreCase = true) }) return
    val invites = rememberGroupInviteTracking(appState, controller, isDm = false)
    val pending = rememberGroupPendingInvites(shown = true, controller, invites.deliveries)
    val invite = profilePendingInvite(personHex, pending, invites) ?: return
    val status = if (invite.queued) R.string.toast_invitation_queued else R.string.invitation_pending
    SettingsGroup(Modifier.padding(top = WhiteNoiseSpacing.FormField)) {
        row("pending_invite") { row ->
            SettingsValue(
                row,
                title = stringResource(status),
                value = null,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                leading = { SettingsLeadingIcon(R.drawable.ic_schedule) },
            )
        }
    }
}

/** The invitation of [personHex] in [pending], or a queued one while an active plan has yet to add them. */
private fun profilePendingInvite(
    personHex: String,
    pending: List<GroupPendingInvite>,
    invites: GroupInviteTracking,
): GroupPendingInvite? {
    val person = planMemberKey(personHex)
    val planned =
        invites.plans
            ?.presentation
            ?.activeInviteeIds
            .orEmpty()
    return pending.firstOrNull { planMemberKey(it.memberRef) == person }
        ?: GroupPendingInvite(personHex, queued = true).takeIf { person in planned }
}
