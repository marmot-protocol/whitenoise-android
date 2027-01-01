@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.rememberRosterPicture
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

internal const val MENTION_PICKER_LIST_TAG = "composer.mention_picker.list"

/** Upper bound matching slash commands; shorter viewports constrain it further and every match scrolls lazily. */
private val MentionPickerMaxHeight = 320.dp

/**
 * Member picker for the group composer's `@`-mention flow (#414). It is a plain
 * sibling surface directly above the composer input row rather than a popup or
 * dropdown, so the keyboard never re-anchors under it. Tapping a row inserts
 * that member's canonical mention token via [MentionComposer.insertMention].
 */
@Composable
internal fun MentionPicker(
    candidates: List<MentionComposer.Candidate>,
    onPick: (MentionComposer.Candidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = rememberSystemAnimationsEnabled()
    val listState = rememberLazyListState()
    val resultIds = remember(candidates) { candidates.map { it.accountIdHex } }
    // A changed result set starts at the first match while keeping list state intact across keystrokes.
    LaunchedEffect(resultIds) { listState.scrollToItem(0) }
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .composerSuggestionFilterSize(motionEnabled),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = amoledOutlineBorder(),
    ) {
        WhiteNoiseLazyColumn(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = MentionPickerMaxHeight)
                    .testTag(MENTION_PICKER_LIST_TAG),
            state = listState,
        ) {
            items(candidates, key = { it.accountIdHex }, contentType = { "mention" }) { candidate ->
                MentionPickerRow(candidate, onPick)
            }
        }
    }
}

/** One roster row: the shared person row, unsegmented inside the panel, inserting the mention on tap. */
@Composable
private fun MentionPickerRow(
    candidate: MentionComposer.Candidate,
    onPick: (MentionComposer.Candidate) -> Unit,
) {
    val mentionLabel = stringResource(R.string.mention_picker_member, candidate.displayName)
    val picture = rememberRosterPicture(candidate.accountIdHex, candidate.avatarUrl)
    PersonRow(
        title = candidate.displayName,
        subtitle = null,
        avatarSeed = candidate.accountIdHex,
        avatarUrl = picture.url,
        avatarImage = picture.image,
        allowRemoteAvatarFetch = picture.allowed,
        avatarDomain = AvatarImageLoader.publicProfiles(),
        followedAccount = candidate.accountIdHex,
        officialAccount = candidate.accountIdHex,
        segmented = false,
        onClick = { onPick(candidate) },
        modifier = Modifier.semantics { contentDescription = mentionLabel },
    )
}
