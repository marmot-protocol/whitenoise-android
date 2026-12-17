package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.blocksInvite
import dev.ipf.whitenoise.android.state.peerKeyOwner
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/** Only a successful read for the displayed invitation can enable Accept. */
internal enum class InviteKeyCheck { CHECKING, BLOCKED, CLEAR, FAILED }

/** Block only for the same live conflicts that the invitation's Review action prioritizes. */
internal fun List<PeerPqKeyAlertFfi>.inviteKeyCheck(groupId: String): InviteKeyCheck =
    if (any { it.blocksInvite(groupId) }) InviteKeyCheck.BLOCKED else InviteKeyCheck.CLEAR

/** Check even when the header is hidden. The native accept operation still checks the live leaves on tap. */
@Composable
internal fun rememberInviteKeyCheck(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): InviteKeyCheck {
    val owner = appState.peerKeyOwner(controller.boundAccountRef) ?: return InviteKeyCheck.CHECKING
    val revision by appState.peerKeyChanges.changes.collectAsStateWithLifecycle()
    val group = controller.group
    val id = group.groupIdHex
    var check by remember(appState, owner, id, group.viaWelcomeMessageIdHex, revision) {
        mutableStateOf(InviteKeyCheck.CHECKING)
    }
    LaunchedEffect(appState, owner, id, group.viaWelcomeMessageIdHex, revision) {
        check =
            runCatchingCancellable {
                appState.marmotIo { peerPqKeyAlerts(owner.label).inviteKeyCheck(id) }
            }.getOrDefault(InviteKeyCheck.FAILED)
    }
    return check
}

/** Keep recovery beside Accept and leave Decline available while key review is pending. */
@Suppress("FunctionNaming")
@Composable
internal fun InviteKeyExplanation(
    check: InviteKeyCheck,
    retry: () -> Unit,
) {
    when (check) {
        InviteKeyCheck.BLOCKED -> Text(stringResource(R.string.peer_key_invite_blocked))
        InviteKeyCheck.FAILED -> TextButton(onClick = retry) { Text(stringResource(R.string.peer_key_retry)) }
        InviteKeyCheck.CHECKING, InviteKeyCheck.CLEAR -> Unit
    }
}
