package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PeerKeyReadResult
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.blocksInvite
import dev.ipf.whitenoise.android.state.peerKeyOwner
import dev.ipf.whitenoise.android.state.readPeerKeyAlerts
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Only a successful read for the displayed invitation can enable Accept. */
internal enum class InviteKeyCheck { CHECKING, BLOCKED, CLEAR, FAILED }

/** Block only for the same live conflicts that the invitation's Review action prioritizes. */
internal fun List<PeerPqKeyAlertFfi>.inviteKeyCheck(groupId: String): InviteKeyCheck =
    if (any { it.blocksInvite(groupId) }) InviteKeyCheck.BLOCKED else InviteKeyCheck.CLEAR

/** Accessible state description explaining why Accept is currently disabled, or null when enabled. */
@Composable
internal fun inviteAcceptStateDescription(check: InviteKeyCheck): String? =
    when (check) {
        InviteKeyCheck.CHECKING -> stringResource(R.string.peer_key_checking)
        InviteKeyCheck.BLOCKED -> stringResource(R.string.peer_key_invite_blocked)
        InviteKeyCheck.FAILED -> stringResource(R.string.peer_key_check_failed)
        InviteKeyCheck.CLEAR -> null
    }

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
        val result = appState.readPeerKeyAlerts(owner, revision)
        check =
            when (result) {
                PeerKeyReadResult.Unavailable -> InviteKeyCheck.CHECKING
                is PeerKeyReadResult.Success -> result.value.inviteKeyCheck(id)
                PeerKeyReadResult.Failed -> InviteKeyCheck.FAILED
            }
    }
    return check
}

/** Keep status and recovery beside Accept and leave Decline available while key review is pending. */
@Suppress("FunctionNaming")
@Composable
internal fun InviteKeyExplanation(
    check: InviteKeyCheck,
    retry: () -> Unit,
) {
    when (check) {
        InviteKeyCheck.CHECKING ->
            Row(
                modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(WhiteNoiseSizes.ProgressInline).clearAndSetSemantics {},
                    strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                )
                Text(
                    text = stringResource(R.string.peer_key_checking),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        InviteKeyCheck.BLOCKED -> Text(stringResource(R.string.peer_key_invite_blocked))
        InviteKeyCheck.FAILED ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.peer_key_check_failed),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = retry) { Text(stringResource(R.string.peer_key_retry)) }
            }
        InviteKeyCheck.CLEAR -> Unit
    }
}

/** Bottom inset decision for [InvitationActions]: full inset height plus whether IME leaves too little room. */
internal data class InviteBottomInsetLayout(
    val bottomInsetDp: Dp,
    val deferredForIme: Boolean,
)

/**
 * Computes bottom inset padding from [navBottomPx] and [imeBottomPx] without ever clamping below the reported
 * keyboard height, and reports whether bounded remaining space cannot fit the invite controls above the keyboard.
 */
internal fun inviteBottomInsetLayout(
    constraints: Constraints,
    density: Density,
    navBottomPx: Int,
    imeBottomPx: Int,
): InviteBottomInsetLayout =
    with(density) {
        val bottomInsetPx = maxOf(navBottomPx, imeBottomPx)
        val minControlsPx = InvitationActionsMinControlsHeight.roundToPx()
        val deferredForIme =
            constraints.hasBoundedHeight &&
                imeBottomPx > 0 &&
                constraints.maxHeight - bottomInsetPx < minControlsPx
        InviteBottomInsetLayout(bottomInsetDp = bottomInsetPx.toDp(), deferredForIme = deferredForIme)
    }

internal val InvitationActionsMinControlsHeight =
    WhiteNoiseButtonDefaults.TaskHeight + WhiteNoiseSpacing.CompactScreenMargin * 2

/**
 * Caps maximum height strictly to the space below [topBarHeightPx] when vertically bounded so the top bar
 * (including any peer-key Review action) is never overlapped.
 */
internal fun Modifier.capHeightBelowTopBar(topBarHeightPx: Int): Modifier =
    if (topBarHeightPx <= 0) {
        this
    } else {
        layout { measurable, constraints ->
            val capped =
                if (constraints.hasBoundedHeight) {
                    val maxH = (constraints.maxHeight - topBarHeightPx).coerceAtLeast(0)
                    constraints.copy(minHeight = constraints.minHeight.coerceAtMost(maxH), maxHeight = maxH)
                } else {
                    constraints
                }
            val placeable = measurable.measure(capped)
            layout(placeable.width, placeable.height) {
                placeable.placeRelative(0, 0)
            }
        }
    }
