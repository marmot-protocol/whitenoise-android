package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activeDirectMessagePeers
import dev.ipf.whitenoise.android.state.isAcceptedDirectMessage
import dev.ipf.whitenoise.android.state.isDmPeerKnownBlocked
import dev.ipf.whitenoise.android.state.normalizedLowerHex
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorCard
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorUiState
import dev.ipf.whitenoise.android.ui.common.LookalikeWarningBanner
import dev.ipf.whitenoise.android.ui.common.isOfficialOrBrandImpersonator
import dev.ipf.whitenoise.android.ui.common.rememberLookalikeMatch
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Target identity inputs evaluated for a profile-sheet lookalike warning. [accountWide] holds the chats the chat list
 * has not loaded, where an accepted direct chat with the target can be.
 */
@Stable
internal data class ProfileSheetLookalikeTarget(
    val targetHex: String?,
    val targetIsSelf: Boolean,
    val candidateLabel: String?,
    val profile: ProfileSheetMetadata,
    val accountWide: ProfileAccountWideGroupsHolder? = null,
)

/** Chat-start error state and callbacks rendered below the profile identity block. */
@Stable
internal data class ProfileSheetChatErrorActions(
    val startChatError: StartChatErrorUiState?,
    val onRetryChat: (String?) -> Unit,
    val onInviteChat: () -> Unit,
    val onCopyError: (String) -> Unit,
)

/** Renders lookalike impersonation warnings and any chat-start error below the profile identity block. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileSheetStatusBanners(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    target: ProfileSheetLookalikeTarget,
    errors: ProfileSheetChatErrorActions,
) {
    val targetHex = target.targetHex?.takeUnless { target.targetIsSelf }
    if (targetHex != null) {
        dev.ipf.whitenoise.android.ui.common
            .PeerKeyWarning(appState, accountRef, peer = targetHex)
    }
    val brandTrustHandled =
        isOfficialOrBrandImpersonator(targetHex, target.candidateLabel, target.profile.nip05)
    val lookalikeNotice =
        if (targetHex != null && !brandTrustHandled) {
            rememberLookalikeMatch(
                LookalikeMatchRequest(
                    appState = appState,
                    accountRef = accountRef,
                    candidateHex = targetHex,
                    candidateLabels = listOfNotNull(target.candidateLabel),
                    candidateNip05 = target.profile.nip05,
                    candidatePictureUrl = target.profile.pictureUrl,
                ),
            )
        } else {
            null
        }
    val warning = lookalikeNotice?.takeUnless { hasAcceptedChatBeyondWindow(appState, target.accountWide, targetHex) }
    warning?.let { notice ->
        LookalikeWarningBanner(
            match = notice.match,
            dismissEnabled = notice.dismissEnabled,
            modifier =
                Modifier.padding(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = WhiteNoiseSpacing.Related,
                ),
            onDismiss = notice::dismiss,
        )
    }
    errors.startChatError?.let { error ->
        StartChatErrorCard(
            error = error,
            onRetry = { errors.onRetryChat(error.retryGroupIdHex) },
            onInvite = errors.onInviteChat,
            onCopy = errors.onCopyError,
        )
    }
}

/**
 * Whether the user accepted a direct chat with [peer] that the chat list has not loaded. The warning's own trust only
 * covers the loaded ones, and it stays until the complete list says otherwise. A block list that cannot be read takes
 * no trust away, the same as for the agents in Settings.
 */
@Composable
private fun hasAcceptedChatBeyondWindow(
    appState: WhiteNoiseAppState,
    accountWide: ProfileAccountWideGroupsHolder?,
    peer: String?,
): Boolean {
    val person = normalizedLowerHex(peer)
    if (accountWide == null || person == null) return false
    val groups = accountWide.current()
    val rosters = appState.profileGroupPickerRevision
    val blocks = appState.runtimeMirrors.blocks.revision
    // Until its members are read, a direct chat may not name its peer.
    val unread =
        remember(groups, rosters, person) {
            groups.snapshot
                ?.missingMemberGroupIds { chat ->
                    chat.isAcceptedDirectMessage() &&
                        activeDirectMessagePeers(listOf(chat), emptySet()).all { it == person }
                }.orEmpty()
        }
    LaunchedEffect(accountWide, groups.snapshot, unread) {
        if (unread.isNotEmpty()) accountWide.readMembersLocally(unread)
    }
    return remember(groups, rosters, blocks, person) {
        val chats = groups.snapshot?.items { appState.isDmPeerKnownBlocked(it, appState.activeAccountRef) }
        person in activeDirectMessagePeers(chats.orEmpty(), emptySet())
    }
}
