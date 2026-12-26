package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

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
