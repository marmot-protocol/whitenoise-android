package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.mergeForwardTargets
import dev.ipf.whitenoise.android.state.missingRetainedForwardTargetMemberGroupIds
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The follows and chats suggestions come from; [failed] means at least one of them could not be read. */
internal class TrustedSuggestionSources(
    val followIds: List<String>,
    val chats: List<ChatListItem>,
    val failed: Boolean,
    val retry: () -> Unit,
)

/** One finished follows read, tagged with the account and runtime it was read for. */
private class FollowsRead(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val result: Result<List<String>>,
)

/**
 * Reads the follows of [accountRef] and its complete chat list, including chats the retained chat-list window
 * does not hold, while Trusted people is on screen. Results of another account or runtime are never returned.
 */
@Composable
internal fun rememberTrustedSuggestionSources(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): TrustedSuggestionSources {
    var followsAttempt by remember(accountRef, runtimeGeneration) { mutableIntStateOf(0) }
    val followsRead by
        produceState<FollowsRead?>(null, accountRef, runtimeGeneration, followsAttempt) {
            val result =
                if (accountRef == null || appState.marmotOrNull() == null) {
                    Result.success(emptyList())
                } else {
                    runCatchingCancellable { appState.marmotIo { accountFollows(accountRef) } }
                }
            value = FollowsRead(accountRef, runtimeGeneration, result)
        }
    val follows =
        followsRead?.takeIf { it.accountRef == accountRef && it.runtimeGeneration == runtimeGeneration }?.result

    val holder = rememberProfileAccountWideGroups(appState, enabled = accountRef != null)
    val accountWide = holder.current()
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val blocks = appState.runtimeMirrors.blocks
    val controller = appState.groupPresentationChatsController?.takeIf { it.accountRef == accountRef }
    val blockRevision = blocks.revision
    val blocksAvailable = blocks.available
    val chats =
        remember(controller, chatsRevision, rosterRevision, accountWide, blockRevision, blocksAvailable) {
            if (controller == null) {
                emptyList()
            } else {
                mergeForwardTargets(appState.forwardTargets(), accountWide.items())
            }
        }
    // A direct chat is suggested by its other member, which is unknown until its member list is read.
    val withoutMembers =
        remember(controller, chatsRevision, rosterRevision, accountWide) {
            controller?.missingRetainedForwardTargetMemberGroupIds().orEmpty() +
                accountWide.snapshot?.missingMemberGroupIds().orEmpty()
        }
    LaunchedEffect(holder, accountWide.snapshot, withoutMembers) {
        if (withoutMembers.isNotEmpty()) holder.requestMembers(withoutMembers)
    }
    val followsFailed = follows?.isFailure == true
    val failedMemberReads = accountWide.failedGroupIds + controller?.memberFetches?.failedGroupIds.orEmpty()
    val chatsFailed = accountWide.readFailed || withoutMembers.any { it in failedMemberReads }
    return TrustedSuggestionSources(
        followIds = follows?.getOrNull().orEmpty(),
        chats = chats,
        failed = followsFailed || chatsFailed,
        retry = {
            if (followsFailed) followsAttempt++
            if (chatsFailed) holder.requestMembers(withoutMembers, retry = true)
        },
    )
}

/** Says that some suggestions are missing because a read failed, and offers to read them again. */
@Composable
internal fun TrustedSuggestionsErrorCard(onRetry: () -> Unit) {
    WhiteNoiseCallout(
        text = stringResource(R.string.trusted_people_suggestions_failed),
        isError = true,
        modifier =
            Modifier
                .padding(top = WhiteNoiseSpacing.Related)
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("trusted_people.suggestions_error"),
        trailing = {
            TextButton(onClick = onRetry, modifier = Modifier.testTag("trusted_people.suggestions_retry")) {
                Text(stringResource(R.string.retry))
            }
        },
    )
}
