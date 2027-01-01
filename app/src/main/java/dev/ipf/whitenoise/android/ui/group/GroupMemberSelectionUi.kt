package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.otherGroupMutationInFlight
import dev.ipf.whitenoise.android.state.removeSelectedMembers
import dev.ipf.whitenoise.android.ui.chats.DirectSelectionAction
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.BottomPanelSurface
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.dialogRowOverhang
import dev.ipf.whitenoise.android.ui.common.lookalikeSecondaryContent
import dev.ipf.whitenoise.android.ui.conversation.rememberRosterPicture
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationFooter
import dev.ipf.whitenoise.android.ui.theme.Dimens

internal const val MEMBER_SELECTION_START_TAG = "chat_info.member_selection.start"
internal const val MEMBER_SELECTION_COUNT_TAG = "chat_info.member_selection.count"
internal const val MEMBER_SELECTION_REMOVE_TAG = "chat_info.member_selection.remove"
internal const val MEMBER_REMOVAL_PEOPLE_TAG = "chat_info.member_selection.people"
internal const val MEMBER_REMOVAL_CONFIRM_TAG = "chat_info.member_selection.confirm"

/** The names list scrolls on its own above this height, so the message and actions stay in view. */
private val RemovalPeopleMaxHeight = 280.dp

/** Starts selection with nobody ticked, for people who do not hold a row. Only an admin is offered it. */
@Composable
internal fun GroupMemberSelectButton(selection: GroupMemberSelection) {
    if (!selection.canStart) return
    IconButton(
        onClick = { selection.ticks.start() },
        modifier = Modifier.testTag(MEMBER_SELECTION_START_TAG),
    ) {
        Icon(
            painterResource(R.drawable.ic_playlist_add_check),
            contentDescription = stringResource(R.string.select),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The page title while selecting. TalkBack hears the count as people are ticked. */
@Composable
internal fun GroupMemberSelectionTitle(count: Int) {
    Text(
        pluralStringResource(R.plurals.selected_members_count, count, count),
        style = MaterialTheme.typography.titleLarge,
        modifier =
            Modifier
                .testTag(MEMBER_SELECTION_COUNT_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** The chat list's pinned selection panel, with Remove as its one action. */
@Composable
internal fun GroupMemberSelectionBar(
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    BottomPanelSurface(Modifier.floatingDictationFooter().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(Dimens.spaceXs), horizontalArrangement = Arrangement.End) {
            DirectSelectionAction(
                label = stringResource(R.string.remove),
                icon = R.drawable.ic_person_remove,
                enabled = enabled,
                destructive = true,
                modifier = Modifier.testTag(MEMBER_SELECTION_REMOVE_TAG),
                onClick = onRemove,
            )
        }
    }
}

/** What the page's title, Close button and pinned bar show and do while an admin selects people. */
@Immutable
internal data class GroupMemberSelectionChrome(
    val count: Int,
    val canRemove: Boolean,
    val onRemove: () -> Unit,
    val onClose: () -> Unit,
)

/** The page chrome for an open [selection], or null for the ordinary page. [displayed] is the whole sorted roster. */
@Composable
internal fun groupMemberSelectionChrome(
    inputs: GroupDetailsMembersInputs,
    selection: GroupMemberSelection,
    displayed: List<AppGroupMemberRecordFfi>,
): GroupMemberSelectionChrome? {
    if (!selection.selecting) return null
    val count = selection.selected.size
    return GroupMemberSelectionChrome(
        count = count,
        canRemove = count > 0 && canRemoveSelectedMembers(inputs),
        onRemove = { selection.openReview(displayed) },
        onClose = selection.ticks::close,
    )
}

/** Whether a removal may be reviewed or confirmed now. Another group change, such as leaving, goes first. */
@Composable
private fun canRemoveSelectedMembers(inputs: GroupDetailsMembersInputs): Boolean {
    val activeMutation by inputs.sheets.activeMutationState
    return activeMutation == null && !inputs.sheets.controller.otherGroupMutationInFlight
}

/**
 * The one confirmation for everyone selected. It follows the live member list, so people who leave while it is open
 * drop out of its count, names and result, and it closes when nobody is left or the account may no longer remove.
 */
@Composable
internal fun GroupMemberRemovalReview(
    inputs: GroupDetailsMembersInputs,
    selection: GroupMemberSelection,
    actions: GroupDetailsActions,
) {
    val reviewed = selection.reviewed
    LaunchedEffect(selection, reviewed == null) { if (reviewed == null) selection.ticks.dismissReview() }
    if (reviewed == null) return
    val controller = inputs.sheets.controller
    val members = controller.members
    val byId = remember(members) { members.associateBy { it.memberIdHex.memberKey() } }
    val people = reviewed.mapNotNull(byId::get)
    ConfirmDialog(
        ownerKey = selection.ticks.review,
        title = pluralStringResource(R.plurals.confirm_remove_members_title, people.size, people.size),
        message = stringResource(R.string.confirm_remove_members_message),
        confirmLabel = stringResource(R.string.remove),
        destructive = true,
        confirmEnabled = canRemoveSelectedMembers(inputs),
        confirmTag = MEMBER_REMOVAL_CONFIRM_TAG,
        onDismiss = selection.ticks::dismissReview,
        onConfirm = {
            // Read again here, and closed first, so a second tap finds nothing to confirm.
            val confirmed = selection.reviewed
            selection.ticks.dismissReview()
            if (confirmed != null) {
                actions.runMutation(
                    action = GroupMutationAction.RemoveMember,
                    mutation = { controller.removeSelectedMembers(confirmed, onAdmitted = selection.ticks::close) },
                )
            }
        },
        identity = { RemovalPeople(controller, people) },
    )
}

/** Everyone the confirmation covers, in the page's order, which puts admins first and marks them. */
@Composable
internal fun RemovalPeople(
    controller: ConversationController,
    people: List<AppGroupMemberRecordFfi>,
) {
    WhiteNoiseLazyColumn(
        Modifier
            .dialogRowOverhang()
            .heightIn(max = RemovalPeopleMaxHeight)
            .testTag(MEMBER_REMOVAL_PEOPLE_TAG),
    ) {
        items(people, key = { it.memberIdHex }) { member ->
            val picture = rememberRosterPicture(member.memberIdHex, controller.memberAvatarUrl(member), controller)
            PersonRow(
                segmented = false,
                title = controller.memberDisplayName(member),
                subtitle = if (controller.isAdmin(member)) stringResource(R.string.admin) else null,
                secondaryContent = lookalikeSecondaryContent(LookalikeCandidate(member.memberIdHex, emptyList()), null),
                avatarSeed = member.memberIdHex,
                avatarUrl = picture.url,
                avatarImage = picture.image,
                officialAccount = member.memberIdHex,
                avatarDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteAvatarFetch = picture.allowed,
            )
        }
    }
}
