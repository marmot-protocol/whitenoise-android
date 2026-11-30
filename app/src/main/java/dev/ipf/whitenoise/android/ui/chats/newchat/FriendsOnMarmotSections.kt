package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.StateAction
import dev.ipf.whitenoise.android.ui.common.StatePage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Where the check stands: an indeterminate bar until the check starts and MDK's rows are read, a determinate bar while
 * checking, and the muted ready summary once done. A failed check, or a done one that found nobody ready while some
 * follows went unanswered, shows nothing here; its banner or Try again callout explains.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotStatus(
    state: FriendsOnMarmotState,
    readyCount: Int,
) {
    val unansweredOnly = state.phase == FriendsOnMarmotPhase.Done && readyCount == 0 && state.missing > 0
    if (state.phase == FriendsOnMarmotPhase.Failed || unansweredOnly) return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related)
            .testTag("friends_on_marmot.status")
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val body = MaterialTheme.typography.bodyMedium
        when {
            state.phase == FriendsOnMarmotPhase.Done -> {
                val summary =
                    pluralStringResource(R.plurals.friends_on_marmot_done_summary, readyCount, readyCount, state.total)
                Text(summary, color = muted, style = body)
            }
            state.phase == FriendsOnMarmotPhase.Idle || !state.loaded || state.total == 0 -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.friends_on_marmot_looking), color = muted, style = body)
            }
            else -> {
                val progress = state.checked.toFloat() / state.total
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    pluralStringResource(R.plurals.friends_on_marmot_checking, state.total, state.checked, state.total),
                    style = body,
                )
                if (state.phase == FriendsOnMarmotPhase.Waiting) {
                    Text(stringResource(R.string.friends_on_marmot_continuing), color = muted, style = body)
                }
                if (readyCount == 0) {
                    Text(stringResource(R.string.friends_on_marmot_looking), color = muted, style = body)
                }
            }
        }
    }
}

/** The follows this visit could not answer for, with Try again starting a fresh check. */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotPartialCallout(
    missing: Int,
    onRetry: () -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
) {
    WhiteNoiseCallout(
        modifier =
            modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related)
                .testTag("friends_on_marmot.partial"),
        text = pluralStringResource(R.plurals.friends_on_marmot_partial, missing, missing),
    ) {
        TextButton(onClick = onRetry, enabled = !busy, modifier = Modifier.testTag("friends_on_marmot.retry")) {
            Text(stringResource(R.string.friends_on_marmot_try_again))
        }
    }
}

/** A ready follow: tap starts or opens the chat, long-press opens the profile, the trailing glyph shows the action. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotPersonRow(
    person: NewMessagePerson,
    index: Int,
    count: Int,
    creatingHex: String?,
    actions: FriendsOnMarmotActions,
) {
    val candidate = person.candidate
    val (chatModifier, chatClick) = rememberMeasuredControlClick { origin -> actions.chat(candidate, origin) }
    val (profileModifier, profileClick) = rememberMeasuredControlClick { origin -> actions.profile(candidate, origin) }
    val key = personKeyPlacement(candidate.displayName, person.subtitle, candidate.npub)
    PersonRow(
        title = candidate.displayName,
        subtitle = key.subtitle,
        avatarSeed = candidate.accountIdHex,
        avatarUrl = person.avatarUrl,
        modifier =
            chatModifier
                .then(profileModifier)
                .testTag("friends_on_marmot.person.${candidate.accountIdHex}"),
        index = index,
        count = count,
        isFollowed = candidate.isFollowing,
        enabled = creatingHex == null,
        onClick = chatClick,
        onLongClick = profileClick,
        publicKey = key.publicKey,
        publicKeyInTitle = key.inTitle,
        trailing = {
            if (creatingHex == candidate.accountIdHex) {
                CircularProgressIndicator(
                    Modifier.size(WhiteNoiseSizes.ProgressInline),
                    strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                )
            } else {
                Icon(painterResource(R.drawable.ic_chat), contentDescription = null)
            }
        },
        avatarDomain = AvatarImageLoader.publicProfiles(),
    )
}

/** The account follows nobody yet; inviting is the one useful next step. */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotNoFollows(onInvite: () -> Unit) {
    StatePage(
        modifier = Modifier.testTag("friends_on_marmot.no_follows"),
        icon = R.drawable.ic_how_to_reg,
        title = stringResource(R.string.friends_on_marmot_no_follows_title),
        message = stringResource(R.string.friends_on_marmot_no_follows_message),
        primary = friendsOnMarmotInvite(onInvite),
    )
}

/** A complete check found none of the follows ready; inviting them is the next step. */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotNoneReady(onInvite: () -> Unit) {
    StatePage(
        modifier = Modifier.testTag("friends_on_marmot.none_ready"),
        icon = R.drawable.ic_how_to_reg,
        title = stringResource(R.string.friends_on_marmot_none_ready_title),
        message = stringResource(R.string.friends_on_marmot_none_ready_message),
        primary = friendsOnMarmotInvite(onInvite),
    )
}

@Composable
private fun friendsOnMarmotInvite(onInvite: () -> Unit) =
    StateAction(
        label = stringResource(R.string.invite_friends),
        onClick = onInvite,
        iconRes = R.drawable.ic_share,
        testTag = "friends_on_marmot.invite",
    )
