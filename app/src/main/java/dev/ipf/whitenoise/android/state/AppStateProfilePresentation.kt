package dev.ipf.whitenoise.android.state

import androidx.compose.ui.geometry.Rect

/**
 * Opens a profile that belongs to a group member list or a message in a group (#4892). The account,
 * group and member travel with this presentation only; every other entry point keeps
 * [WhiteNoiseAppState.presentProfile] and carries no group context. A null [groupContext], as in a
 * direct message, opens the same ordinary profile those entry points do.
 */
internal fun WhiteNoiseAppState.presentProfileInGroup(
    npub: String,
    groupContext: ProfileGroupContext?,
    origin: Rect? = null,
) {
    if (groupContext == null) {
        presentProfile(npub, origin = origin)
    } else {
        pendingProfileSheet.presentProfileWithContour(
            npub = npub,
            groupsInCommon = false,
            origin = origin,
            contour = null,
            groupContext = groupContext,
        )
    }
}

/** The group context owned by the current profile presentation, or null for an ordinary profile. */
internal val WhiteNoiseAppState.pendingProfileGroupContext: ProfileGroupContext?
    get() = pendingProfileSheet.pendingProfileGroupContext
