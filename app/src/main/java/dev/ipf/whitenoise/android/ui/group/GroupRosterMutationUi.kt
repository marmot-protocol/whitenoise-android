package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.PillShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

@Composable
@Suppress("FunctionNaming")
internal fun GroupMemberMutationStatus(
    isAdmin: Boolean,
    inProgress: Boolean,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isAdmin) {
            Surface(
                shape = PillShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    stringResource(R.string.admin),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                        Modifier.padding(
                            horizontal = Dimens.spaceSm,
                            vertical = Dimens.spaceXxs,
                        ),
                )
            }
        }
        if (inProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
            )
        }
    }
}

/**
 * A member who was invited but has not joined; tapping copies their key. A row without [onClick] is passive, and its
 * [status] wraps below the one-line [subtitle] instead of being truncated.
 */
@Composable
@Suppress("FunctionNaming")
internal fun PendingGroupInviteRow(
    title: String,
    subtitle: String?,
    avatarSeed: String,
    avatarUrl: String?,
    onClick: (() -> Unit)?,
    status: (@Composable () -> Unit)? = null,
    allowRemoteAvatarFetch: Boolean = true,
) {
    PersonRow(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        segmented = false,
        title = title,
        subtitle = subtitle,
        avatarSeed = avatarSeed,
        avatarUrl = avatarUrl,
        onClick = onClick,
        secondaryContent = status,
        trailing = {
            // The row already says the invite is pending, so the ring is not a stop of its own for screen readers.
            CircularProgressIndicator(
                modifier = Modifier.size(WhiteNoiseSizes.ProgressInline).clearAndSetSemantics {},
                strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
            )
        },
        avatarDomain = AvatarImageLoader.publicProfiles(),
        allowRemoteAvatarFetch = allowRemoteAvatarFetch,
    )
}

/** Shared presentation/admission ownership, with the same ordered account and runtime fences. */
internal fun ConversationController.isCurrentGroupMutationOwner(
    appState: WhiteNoiseAppState,
    reviewedRuntime: Int,
): Boolean =
    when {
        boundAccountRef == null || boundAccountRef != appState.activeAccountRef -> false
        reviewedRuntime != appState.runtimeGeneration -> false
        appState.signOutInProgress || appState.wipeInProgress -> false
        else -> true
    }
