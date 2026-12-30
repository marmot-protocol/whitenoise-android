package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedContactAvatarSource
import dev.ipf.whitenoise.android.state.requestRosterProfiles

@Stable
internal class ConversationMentionPickerState(
    val enabled: Boolean,
    private val candidatesState: State<List<MentionComposer.Candidate>>,
) {
    val candidates: List<MentionComposer.Candidate>
        get() = candidatesState.value
}

/**
 * Remembers authoritative group-member candidates using the viewer's contact presentation and optional profile
 * prefetch. Roster and profile-revision reads stay inside [derivedStateOf] and [snapshotFlow] so background profile
 * updates never recompose the host conversation screen.
 */
@Composable
internal fun rememberConversationMentionPickerState(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    requestProfiles: Boolean = true,
): ConversationMentionPickerState {
    val enabled = !controller.isDm
    LaunchedEffect(controller, appState, appState.activeAccountRef, enabled, requestProfiles) {
        if (!enabled || !requestProfiles) return@LaunchedEffect
        // Publishing a profile clears cached presentations without changing membership.
        snapshotFlow {
            appState.profilePresentationEpochForCompose to controller.members.map { it.memberIdHex }
        }.collect { (_, memberIds) ->
            appState.requestRosterProfiles(controller.conversationAccountRef, memberIds)
        }
    }
    val candidatesState =
        remember(controller, appState, enabled) {
            derivedStateOf(structuralEqualityPolicy()) {
                if (!enabled) {
                    emptyList()
                } else {
                    // Subscribe inside derivedStateOf so profile updates only invalidate readers of candidates.
                    appState.profileRevisionForCompose
                    val activeAccountIdHex = appState.activeAccount?.accountIdHex
                    controller.members
                        // Exclude only the active account, not every member flagged
                        // `local`. Marmot marks any identity present on this device
                        // as local; filtering all locals can empty the picker.
                        .filterNot { GroupProjector.isActiveAccountMember(it, activeAccountIdHex) }
                        .mapNotNull { member ->
                            val mentionNpub =
                                appState.npubForDisplay(member.memberIdHex).takeIf { it.isNotBlank() }
                                    ?: return@mapNotNull null
                            val authoredName = appState.contactDisplayNameCachedOrNull(member.memberIdHex)
                            MentionComposer.Candidate(
                                accountIdHex = member.memberIdHex,
                                npub = mentionNpub,
                                displayName = authoredName ?: appState.contactDisplayNameCached(member.memberIdHex),
                                displayNameIsRealName = authoredName != null,
                                nip05 = appState.userProfileCached(member.memberIdHex)?.nip05,
                                avatarUrl =
                                    appState.cachedContactAvatarSource(
                                        member.memberIdHex,
                                        controller.conversationAccountRef,
                                    ),
                            )
                        }
                }
            }
        }
    return remember(enabled, candidatesState) {
        ConversationMentionPickerState(enabled = enabled, candidatesState = candidatesState)
    }
}
