package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.StateAction
import dev.ipf.whitenoise.android.ui.common.StatePage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The ready list's heading on the settings content line. While a check runs, how many follows are checked ends the
 * heading and a bar spans the same line beneath it; the bar is indeterminate until MDK's rows are read and while the
 * next batch waits its turn. Shown while checking or once anyone is ready, so a failed or unanswered check with
 * nobody ready leaves the explanation to its banner or Try again callout.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotHeader(
    state: FriendsOnMarmotState,
    readyCount: Int,
) {
    val checking = state.phase != FriendsOnMarmotPhase.Done && state.phase != FriendsOnMarmotPhase.Failed
    if (!checking && readyCount == 0) return
    val counted = checking && state.loaded && state.total > 0
    Column(Modifier.fillMaxWidth().testTag("friends_on_marmot.status")) {
        SettingsSection(
            title =
                if (readyCount > 0) {
                    stringResource(R.string.friends_on_marmot_section_ready, readyCount)
                } else {
                    stringResource(R.string.friends_on_marmot_section_ready_empty)
                },
            trailing = if (counted) ({ FriendsOnMarmotCheckedCount(state) }) else null,
        )
        if (checking) {
            val bar =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset)
                    .padding(bottom = WhiteNoiseSpacing.Related)
            if (counted && state.phase == FriendsOnMarmotPhase.Checking) {
                val progress = state.checked.toFloat() / state.total
                LinearProgressIndicator(progress = { progress }, modifier = bar)
            } else {
                LinearProgressIndicator(bar)
            }
        }
    }
}

/**
 * Shares the heading line evenly with the title, so either label wraps rather than squeezing the other out. It is not a
 * live region: it changes every few seconds, and a screen reader would keep announcing it through a long check.
 */
@Composable
@Suppress("FunctionNaming")
private fun RowScope.FriendsOnMarmotCheckedCount(state: FriendsOnMarmotState) {
    Text(
        text = pluralStringResource(R.plurals.friends_on_marmot_checked, state.total, state.checked, state.total),
        modifier =
            Modifier
                .weight(1f)
                .padding(start = WhiteNoiseSpacing.Related),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        // Follow the row, not the text: English copy in an RTL layout would otherwise hug the middle.
        textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Left else TextAlign.Right,
        style = MaterialTheme.typography.labelMedium,
    )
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
        officialAccount = candidate.accountIdHex,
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

/** The Invite friends action both empty states offer. */
@Composable
private fun friendsOnMarmotInvite(onInvite: () -> Unit) =
    StateAction(
        label = stringResource(R.string.invite_friends),
        onClick = onInvite,
        iconRes = R.drawable.ic_share,
        testTag = "friends_on_marmot.invite",
    )
