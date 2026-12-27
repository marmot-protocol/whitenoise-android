package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.currentProjectedItems
import dev.ipf.whitenoise.android.state.networkDisplayNameOrNull
import dev.ipf.whitenoise.android.state.offWindowChanges
import dev.ipf.whitenoise.android.state.readRetainedPickerMembersLocally

/**
 * Combines the resolved identity with the current viewer's local picture while preserving unresolved/loading
 * distinctions.
 */
internal fun resolvedRecipientResolution(
    input: String,
    resolving: Boolean,
    resolvedHex: String?,
    appState: WhiteNoiseAppState,
): RecipientResolution {
    val profile = resolvedHex?.let { appState.userProfile(it) }
    val published = ProfileSanitizer.protocolImageUrl(profile?.picture)
    val pictureUrl = resolvedHex?.let { appState.contactAvatarSource(it) } ?: published
    val about = ProfileSanitizer.about(profile?.about)
    val nip05 = profile?.nip05?.trim()?.takeIf(Nip05Address::isDeclared)
    val hasProfile =
        profile != null &&
            (
                !ProfileSanitizer.displayName(profile.displayName ?: profile.name).isNullOrBlank() ||
                    about != null ||
                    pictureUrl != null ||
                    nip05 != null
            )
    return RecipientResolution(
        recipientPreviewState(input.isNotEmpty(), resolving, resolvedHex, hasProfile),
        resolvedHex,
    )
}

/** Whether an admin alone in a loaded group can still invite the first other member from the empty state. */
internal fun canInviteFromEmptyGroup(
    isSelfMember: Boolean,
    isSelfAdmin: Boolean,
    membersLoaded: Boolean,
    memberCount: Int,
): Boolean =
    isSelfMember &&
        isSelfAdmin &&
        membersLoaded &&
        memberCount == 1

/** Keeps retained people current even while Share user overlays the conversation. */
@Composable
internal fun readMissingRetainedRecipientRosters(
    chatsController: ChatsController?,
    chatsRevision: Long?,
    rosterRevision: Long,
    invalidationRevision: Long?,
) {
    val withoutMembers =
        remember(chatsController, chatsRevision, rosterRevision, invalidationRevision) {
            chatsController?.currentProjectedItems().orEmpty().missingRecipientRosterIds()
        }
    LaunchedEffect(chatsController, withoutMembers, invalidationRevision) {
        if (withoutMembers.isNotEmpty()) chatsController?.readRetainedPickerMembersLocally(withoutMembers)
    }
}

/** Refreshes after a settled off-window change, or immediately after a local action. */
@Composable
internal fun rememberOffWindowRecipientRevision(chatsController: ChatsController?): Long {
    val revision = remember(chatsController) { mutableLongStateOf(0L) }
    LaunchedEffect(chatsController) {
        chatsController?.offWindowChanges()?.collect { revision.longValue += 1L }
    }
    return revision.longValue
}

/** Keeps eligible older chats from the last successful read while its replacement is pending. */
@Composable
internal fun rememberSurvivingRecipientChats(
    lastRead: AccountWideForwardTargets?,
    chatsController: ChatsController?,
    rosterRevision: Long,
    invalidationRevision: Long?,
): List<ChatListItem> {
    val membershipRevision = chatsController?.materializedGroupsRevision
    val archiveRevision = chatsController?.archiveActions?.committedArchives?.revision
    return remember(
        lastRead,
        chatsController,
        membershipRevision,
        archiveRevision,
        rosterRevision,
        invalidationRevision,
    ) {
        lastRead
            ?.takeIf { chatsController != null }
            ?.survivingRecipientChats()
            .orEmpty()
    }
}

/** Recipient suggestions need local rosters even for chats that cannot receive a forward. */
internal fun List<ChatListItem>.missingRecipientRosterIds(): Set<String> =
    filter { !it.group.archived && it.memberSnapshot == null }.mapTo(linkedSetOf()) { it.group.groupIdHex }

/** Browsing stored chats can hydrate a local name without queuing a relay lookup for everyone found there. */
internal fun WhiteNoiseAppState.localSuggestedName(id: String): String? {
    val nickname = contactNickname(id)
    return nickname ?: profiles.networkDisplayNameOrNull(id, refreshOnMiss = false)
}

/** Uses the locally hydrated picture and private override without creating a relay refresh request. */
internal fun WhiteNoiseAppState.localSuggestedAvatar(id: String): String? =
    contactDetails.contactAvatarSource(
        id,
        activeAccountRef,
        refreshOnMiss = false,
    )
