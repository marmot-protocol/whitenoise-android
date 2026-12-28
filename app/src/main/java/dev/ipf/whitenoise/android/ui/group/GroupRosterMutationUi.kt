package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.settings.SettingsRowDefaults
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.PillShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Marks the trailing pending-invite clock icon for layout verification tests. */
internal const val PENDING_INVITE_CLOCK_TAG = "group.pending_invite.clock"

/** Trailing admin badge and inline spinner for a group member whose role or membership change is in flight. */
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
 * A member who was invited but has not joined; tapping copies their key or opens pending actions. A row without
 * [onClick] is passive, and its [status] wraps below the one-line [subtitle] instead of being truncated. The trailing
 * muted clock icon is vertically centered on the full row height so tall large-font RTL rows never pin it to the top.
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
    Box(modifier = Modifier.fillMaxWidth()) {
        PersonRow(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            segmented = false,
            title = title,
            subtitle = subtitle,
            avatarSeed = avatarSeed,
            avatarUrl = avatarUrl,
            onClick = onClick,
            secondaryContent = status,
            trailing = { Spacer(Modifier.size(SettingsRowDefaults.LeadingIconSize)) },
            avatarDomain = AvatarImageLoader.publicProfiles(),
            allowRemoteAvatarFetch = allowRemoteAvatarFetch,
        )
        // Vertically centered on the full row so Material ListItem does not top-align the clock on tall rows.
        Box(
            modifier =
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = WhiteNoiseSpacing.CompactScreenMargin)
                    .size(SettingsRowDefaults.LeadingIconSize)
                    .testTag(PENDING_INVITE_CLOCK_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_schedule),
                contentDescription = null,
                modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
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
