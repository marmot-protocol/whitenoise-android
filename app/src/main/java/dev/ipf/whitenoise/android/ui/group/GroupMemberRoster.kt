package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.GroupInviteNotice
import dev.ipf.whitenoise.android.state.GroupInviteNotices
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedContactAvatarSource
import dev.ipf.whitenoise.android.state.cachedRosterTitle
import dev.ipf.whitenoise.android.state.inboxRelayInstructionsRes
import dev.ipf.whitenoise.android.state.inviteDeliveryNote
import dev.ipf.whitenoise.android.state.memberInviteNotice
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.presentProfileInGroup
import dev.ipf.whitenoise.android.state.profileGroupContextFor
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.lookalikeSecondaryContent
import dev.ipf.whitenoise.android.ui.common.publicKeyCopyAction
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.conversation.rememberRosterPicture
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.settings.rememberViewport
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import java.util.Locale

/** Lazy content type shared by every member card on the Members page. */
internal const val GROUP_MEMBER_ROW_CONTENT_TYPE = "group-member"

/** The roster header occupies one lazy item after local pending invitations and before the confirmed cards. */
private const val GROUP_MEMBER_ROSTER_HEADER_ITEMS = 1

/**
 * #612 order: you first, then other admins, then everyone else, each alphabetical by display name with the
 * member id as a stable tiebreaker. Keys are folded once per member, so a sort allocates N strings, not one
 * per comparison. lowercase(Locale.ROOT) keeps the order the same in every device locale (e.g. Turkish I).
 */
internal fun groupMembersInDisplayOrder(
    members: List<AppGroupMemberRecordFfi>,
    titlesByHex: Map<String, String?>,
    isSelf: (AppGroupMemberRecordFfi) -> Boolean,
    isAdmin: (AppGroupMemberRecordFfi) -> Boolean,
): List<AppGroupMemberRecordFfi> =
    members
        .map { member ->
            MemberSortKey(
                member,
                !isSelf(member),
                !isAdmin(member),
                titlesByHex[member.memberIdHex]?.lowercase(Locale.ROOT).orEmpty(),
                member.memberIdHex.lowercase(Locale.ROOT),
            )
        }.sortedWith(MemberSortKey.ORDER)
        .map { it.member }

private class MemberSortKey(
    val member: AppGroupMemberRecordFfi,
    val other: Boolean,
    val nonAdmin: Boolean,
    val title: String,
    val id: String,
) {
    companion object {
        val ORDER: Comparator<MemberSortKey> =
            compareBy<MemberSortKey> { it.other }
                .thenBy { it.nonAdmin }
                .thenBy { it.title }
                .thenBy { it.id }
    }
}

/**
 * The sorted roster and the part of it shown: a search match, the inline preview or everyone. Invitations join it only
 * while [withInvites].
 */
internal data class GroupMemberRosterLists(
    val displayed: List<AppGroupMemberRecordFfi>,
    val visible: List<AppGroupMemberRecordFfi>,
    val withInvites: Boolean,
)

/** Lazy keys must be unique: a member listed twice keeps its id on the first row and gains a suffix after. */
internal fun groupMemberRowKeys(members: List<AppGroupMemberRecordFfi>): List<String> {
    val seen = HashMap<String, Int>(members.size)
    return members.map { member ->
        val occurrence = (seen[member.memberIdHex] ?: 0) + 1
        seen[member.memberIdHex] = occurrence
        if (occurrence == 1) member.memberIdHex else "${member.memberIdHex}#$occurrence"
    }
}

/**
 * The native roster group the member cards register with, and the modifier that reports its outline. A lazy
 * Members page roster also owns its list's scroll [viewport], which the list provides to its rows.
 */
internal class GroupMemberRosterSurface(
    val token: Any,
    val modifier: Modifier,
    val suppressChrome: () -> Boolean,
    val viewport: Any? = null,
)

/**
 * Registers the roster with the settings route morph in [viewport]. The inline preview measures the column holding
 * its rows; the lazy Members page passes [verticalSpan] so the list reports the roster span from its placed cards.
 */
@Composable
internal fun rememberGroupMemberRosterSurface(
    morphKey: Any,
    membersExpanded: Boolean,
    viewport: Any? = LocalSettingsNativeViewport.current,
    verticalSpan: (() -> Pair<Float, Float>?)? = null,
): GroupMemberRosterSurface {
    val token = remember(morphKey, membersExpanded) { Any() }
    val border = amoledOutlineBorder()
    val (modifier, suppressChrome) =
        rememberSettingsNativeSurface(
            destination = if (membersExpanded) "members" else null,
            surface = "members-roster",
            horizontalInset = 16.dp,
            registrationToken = token,
            strokeColor = if (border != null) Color.White else Color.Unspecified,
            verticalSpan = verticalSpan,
            viewport = viewport,
        )
    return GroupMemberRosterSurface(token, modifier, suppressChrome)
}

/**
 * The lazy Members page roster. It measures the list as its own scroll viewport, so the route morph clips the
 * roster to the Members list (below any feedback banner), not to the page it was opened from. The outline spans
 * the [memberCount] cards from those placed (see [placedMemberSpan]); apply [GroupMemberRosterSurface.modifier]
 * to the list.
 */
@Composable
internal fun rememberMembersPageRoster(
    morphKey: Any,
    membersExpanded: Boolean,
    listState: LazyListState,
    memberCount: Int,
    localInviteCount: Int,
): GroupMemberRosterSurface {
    val (viewport, measureViewport) = rememberViewport()
    val roster =
        rememberGroupMemberRosterSurface(morphKey, membersExpanded, viewport) {
            listState.placedMemberSpan(memberCount, GROUP_MEMBER_ROSTER_HEADER_ITEMS + localInviteCount)
        }
    val modifier = measureViewport.then(roster.modifier)
    return GroupMemberRosterSurface(roster.token, modifier, roster.suppressChrome, viewport)
}

/**
 * Vertical extent of the whole roster of [memberCount] cards relative to the list's top. Rows
 * outside the viewport are not composed, so the edges past the placed cards are extended by the average placed
 * pitch. The outline keeps the full roster's geometry: its rounded ends sit at the real first and last card and
 * stay outside the viewport while the list is scrolled into the middle. Null when no member card is placed.
 */
private fun LazyListState.placedMemberSpan(
    memberCount: Int,
    firstMemberIndex: Int,
): Pair<Float, Float>? {
    val members = firstMemberIndex until firstMemberIndex + memberCount
    val info = layoutInfo
    val origin = info.viewportStartOffset
    // Only cards crossing the viewport: a pinned item can be laid out next to them away from its real position.
    val placed =
        info.visibleItemsInfo.filter {
            it.index in members && it.offset + it.size > origin && it.offset < info.viewportEndOffset
        }
    val first = placed.firstOrNull() ?: return null
    val last = placed.last()
    val pitch = (last.offset + last.size - first.offset).toFloat() / placed.size
    val top = first.offset - origin - (first.index - members.first) * pitch
    val bottom = last.offset + last.size - origin + (members.last - last.index) * pitch
    return top to bottom
}

/**
 * Lays out [content] in a column and keeps the enclosing lazy item composed while [pinned]. The Members page pins
 * its header while search is open, so scrolling a long match list does not dispose the field, its focus or its
 * reveal animation.
 */
@Suppress("FunctionNaming")
@Composable
internal fun PinnedWhile(
    pinned: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val container = LocalPinnableContainer.current
    DisposableEffect(container, pinned) {
        val handle = if (pinned) container?.pin() else null
        onDispose { handle?.release() }
    }
    Column(content = content)
}

/**
 * One roster card: row taps open the profile sheet, which carries the admin actions (#444/#635 scope rules). While
 * [selection] is open a tap ticks the person instead.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun GroupMemberRosterRow(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    member: AppGroupMemberRecordFfi,
    index: Int,
    count: Int,
    isSelfRow: Boolean,
    mutationPending: Boolean,
    nativeGroup: Any,
    suppressChrome: () -> Boolean,
    inviteDeliveries: GroupInviteDeliveries? = null,
    accountDeviceBlock: AccountDevicesBlockFfi? = null,
    onCopy: (String) -> Unit = {},
    inviteNotices: GroupInviteNotices? = null,
    onDismissExpired: (String) -> Unit = {},
    selection: GroupMemberRowSelection? = null,
) {
    val deliveries = inviteDeliveries?.deliveries.orEmpty()
    val notice =
        memberInviteNotice(
            deliveries,
            inviteNotices,
            member.memberIdHex,
            isSelfRow,
            mutationPending,
            controller.pendingInviteMemberRefs,
        )
    // An expired invitation replaces the delivery note: a stored Welcome cannot help once the group data is gone.
    val expired = notice is GroupInviteNotice.Expired
    val invitationNote = if (expired) null else inviteDeliveryNote(deliveries, member.memberIdHex, mutationPending)
    val statusLine =
        invitationNote?.let(::invitationStatusLine)
            ?: notice?.let {
                inviteNoticeStatusLine(it, member.memberIdHex, controller.canRemoveRosterMember(member, isSelfRow))
            }
    ChatInfoMemberCard(
        index,
        count,
        suppressChrome = suppressChrome,
        nativeGroup = nativeGroup,
        nativeKey = member.memberIdHex,
        modifier = Modifier.testTag("chat_info.member.${member.memberIdHex}"),
    ) {
        Column {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    GroupMemberPersonRow(
                        appState,
                        controller,
                        member,
                        index,
                        isSelfRow,
                        mutationPending,
                        statusLine,
                        accountDeviceBlock.takeIf { controller.isSelfAdmin && !isSelfRow },
                        selection,
                        expired = expired,
                    )
                }
                if (expired) {
                    MemberExpiredInviteDismissAction(
                        member.memberIdHex,
                        appState.cachedRosterTitle(controller.boundAccountRef, member.memberIdHex),
                        inviteNotices,
                        onDismissExpired,
                        modifier = Modifier.padding(end = Dimens.spaceXs),
                    )
                }
            }
            invitationNote?.inboxRelayInstructionsRes()?.let {
                MemberInboxInstructionsAction(member.memberIdHex, it, onCopy)
            }
        }
    }
}

/** Whether the viewer's member menu offers Remove for [member], gating the remove-and-reinvite prompt and selection. */
internal fun ConversationController.canRemoveRosterMember(
    member: AppGroupMemberRecordFfi,
    isSelfRow: Boolean,
): Boolean =
    GroupMemberMenuAction.RemoveMember in
        groupMemberMenuActions(
            viewerIsMember = isSelfMember,
            viewerIsAdmin = isSelfAdmin,
            targetIsSelf = isSelfRow,
            targetIsAdmin = isAuthoritativeAdmin(member),
        )

/**
 * Renders the member's profile entry and trailing device warning within its roster card. For an admin, holding the row
 * or its Select action opens [selection]; from then on the row is a checkbox, and plain where nobody can be removed.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun GroupMemberPersonRow(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    member: AppGroupMemberRecordFfi,
    index: Int,
    isSelfRow: Boolean,
    mutationPending: Boolean,
    secondary: (@Composable () -> Unit)?,
    deviceBlock: AccountDevicesBlockFfi?,
    selection: GroupMemberRowSelection?,
    expired: Boolean = false,
) {
    val open = selection?.takeIf { it.selecting }
    val start = selection?.onSelect?.takeIf { open == null }
    val profileNpub = if (isSelfRow) "" else appState.npubForDisplay(member.memberIdHex)
    val opensProfile = profileNpub.isNotBlank()
    val memberTitle =
        if (isSelfRow) {
            stringResource(R.string.you)
        } else {
            appState.cachedRosterTitle(controller.boundAccountRef, member.memberIdHex)
        }
    val titleIsKey = opensProfile && abbreviatesPublicKey(memberTitle, profileNpub)
    val copyKey = if (titleIsKey) publicKeyCopyAction(profileNpub) else null
    val profileLaunch =
        rememberMeasuredControlClick { origin ->
            controller.openingProfile {
                appState.presentProfileInGroup(
                    profileNpub,
                    groupContext = controller.profileGroupContextFor(member.memberIdHex),
                    origin = origin,
                )
            }
        }
    val source = appState.cachedContactAvatarSource(member.memberIdHex, controller.boundAccountRef)
    val picture = rememberRosterPicture(member.memberIdHex, source, controller)
    PersonRow(
        segmented = false,
        title = memberTitle,
        subtitle = memberRoleLabel(controller.isAdmin(member), mutationPending),
        secondaryContent =
            lookalikeSecondaryContent(
                if (isSelfRow) null else LookalikeCandidate(member.memberIdHex, emptyList()),
                secondary,
            ),
        publicKey = profileNpub.takeIf { titleIsKey },
        publicKeyInTitle = true,
        avatarSeed = member.memberIdHex,
        avatarUrl = picture.url,
        avatarImage = picture.image,
        followedAccount = member.memberIdHex,
        officialAccount = member.memberIdHex,
        agentAccount = member.memberIdHex.takeUnless { isSelfRow },
        modifier =
            profileLaunch.first
                .then(if (index == 0) Modifier.performanceTestTag(PerformanceTestTags.MEMBER_LIST) else Modifier)
                .memberSelectAction(stringResource(R.string.select), start, copyKey),
        selectionState = open?.ticked,
        publicKeyCopyEnabled = open == null,
        onClick = if (open == null) profileLaunch.second.takeIf { opensProfile } else open.onSelect,
        onLongClick = start,
        trailing = memberRowTrailing(memberTitle, deviceBlock, chevron = !expired && opensProfile && open == null),
        titleMaxLines = if (expired) Int.MAX_VALUE else 1,
        avatarDomain = AvatarImageLoader.publicProfiles(),
        allowRemoteAvatarFetch = picture.allowed,
    )
}

/**
 * Offers TalkBack the Select action that a long press gives, so starting a selection never needs a gesture. TalkBack
 * reads the row's own actions and not those of the title in it, so a title that is a key passes [copyKey] as well.
 */
private fun Modifier.memberSelectAction(
    label: String,
    onSelect: (() -> Unit)?,
    copyKey: CustomAccessibilityAction?,
): Modifier {
    if (onSelect == null) return this
    val select =
        CustomAccessibilityAction(label) {
            onSelect()
            true
        }
    return semantics { customActions = listOfNotNull(select, copyKey) }
}

/** The row's device warning and, where a tap opens the profile, its [chevron]. Null when it has neither. */
private fun memberRowTrailing(
    memberTitle: String,
    deviceBlock: AccountDevicesBlockFfi?,
    chevron: Boolean,
): (@Composable () -> Unit)? =
    when {
        deviceBlock != null -> {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GroupMemberDeviceWarning(memberTitle, deviceBlock)
                    if (chevron) ChatInfoRowChevron()
                }
            }
        }
        chevron -> ({ ChatInfoRowChevron() })
        else -> null
    }
