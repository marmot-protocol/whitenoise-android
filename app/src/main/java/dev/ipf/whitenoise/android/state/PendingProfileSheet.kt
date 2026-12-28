package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.ui.settings.SettingsContour

/** Pending profile-sheet request and the launch details that belong to its presentation generation. */
internal class PendingProfileSheet {
    /** Launch geometry belongs to this one profile presentation, never the next request. */
    var pendingProfileContour: SettingsContour? = null
        private set
    var pendingProfileOrigin by mutableStateOf<Rect?>(null)
        private set
    var pendingProfilePresentationId by mutableLongStateOf(0L)
        private set
    var pendingProfileNpub by mutableStateOf<String?>(null)
        private set

    /**
     * The group member list or message this profile was opened from (#4892). Owned by this
     * presentation generation, so it never follows the sheet into the next profile; null for
     * every entry point outside a group.
     */
    var pendingProfileGroupContext by mutableStateOf<ProfileGroupContext?>(null)
        private set

    /** Ephemeral metadata carried by a live user-directory result. */
    var pendingProfileMetadata by mutableStateOf<UserProfileMetadataFfi?>(null)
        private set

    /**
     * Whether the presented profile was opened from user search. Tracked
     * separately from [pendingProfileMetadata], which is also the fallback for
     * profile data generally and so cannot identify the entry point.
     */
    var pendingProfileFromDiscovery by mutableStateOf(false)
        private set

    var pendingProfileGroupsInCommon by mutableStateOf(false)
        private set

    /**
     * The chat this profile was opened from (#6279). It lives with the presentation, so a recreated screen still
     * holds that person's pictures while the user is not in the chat; null for every other entry point.
     */
    var pendingProfileInvite by mutableStateOf<ProfileInviteContext?>(null)
        private set

    /** The chat whose surface is opening a profile right now, taken over by a presentation made meanwhile. */
    var openingInvite: ProfileInviteContext? = null
        private set

    /** Runs [present] with [invite] as the origin of a profile it presents. Main thread only. */
    fun openedFrom(
        invite: ProfileInviteContext?,
        present: () -> Unit,
    ) {
        val outer = openingInvite
        openingInvite = invite
        try {
            present()
        } finally {
            openingInvite = outer
        }
    }

    /** Opens a profile link as a fresh presentation without carrying any previous group or launch origin. */
    fun presentProfilePayload(raw: String): Boolean {
        val link = ProfileLink.parse(raw) ?: return false
        pendingProfilePresentationId++
        pendingProfileContour = null
        pendingProfileOrigin = null
        pendingProfileGroupContext = null
        pendingProfileInvite = openingInvite
        pendingProfileGroupsInCommon = false
        pendingProfileMetadata = null
        pendingProfileFromDiscovery = false
        pendingProfileNpub = link.npub
        return true
    }

    /** Pins the source geometry and optional group to this presentation before publishing its target. */
    fun presentProfileWithContour(
        npub: String,
        groupsInCommon: Boolean,
        origin: Rect?,
        contour: SettingsContour?,
        groupContext: ProfileGroupContext? = null,
    ) {
        pendingProfilePresentationId++
        pendingProfileOrigin = origin?.takeUnless { it.isEmpty }
        pendingProfileContour = contour
        pendingProfileGroupContext = groupContext
        pendingProfileInvite = openingInvite
        pendingProfileGroupsInCommon = groupsInCommon
        pendingProfileMetadata = null
        pendingProfileFromDiscovery = false
        pendingProfileNpub = npub
    }

    /** Preserves search metadata for the new target and clears any prior group binding. */
    fun presentDiscoveredProfile(
        npub: String,
        profile: UserProfileMetadataFfi?,
        origin: Rect?,
    ) {
        pendingProfilePresentationId++
        pendingProfileContour = null
        pendingProfileOrigin = origin?.takeUnless { it.isEmpty }
        pendingProfileGroupContext = null
        pendingProfileInvite = openingInvite
        pendingProfileGroupsInCommon = false
        pendingProfileMetadata = profile
        pendingProfileFromDiscovery = true
        pendingProfileNpub = npub
    }

    /** Retires the presentation ID so in-flight lookups cannot update a later sheet. */
    fun clearPresentedProfile() {
        pendingProfilePresentationId++
        pendingProfileContour = null
        pendingProfileOrigin = null
        pendingProfileGroupContext = null
        pendingProfileInvite = null
        pendingProfileGroupsInCommon = false
        pendingProfileNpub = null
        pendingProfileMetadata = null
        pendingProfileFromDiscovery = false
    }
}
