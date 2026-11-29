package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import java.util.Locale

/** Lazy content type shared by every member card on the Members page. */
internal const val GROUP_MEMBER_ROW_CONTENT_TYPE = "group-member"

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

/** The sorted roster and the part of it shown: a search match, the inline preview or everyone. */
internal data class GroupMemberRosterLists(
    val displayed: List<AppGroupMemberRecordFfi>,
    val visible: List<AppGroupMemberRecordFfi>,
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

/** The native roster group the member cards register with, and the modifier that reports its outline. */
internal class GroupMemberRosterSurface(
    val token: Any,
    val modifier: Modifier,
    val suppressChrome: () -> Boolean,
)

/**
 * Registers the roster with the settings route morph. The inline preview measures the column holding its rows;
 * the lazy Members page passes [verticalSpan] so the list reports only where its member cards are placed.
 */
@Composable
internal fun rememberGroupMemberRosterSurface(
    morphKey: Any,
    membersExpanded: Boolean,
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
        )
    return GroupMemberRosterSurface(token, modifier, suppressChrome)
}

/**
 * Vertical extent of the member cards the list has placed, relative to the list's top. Rows outside the
 * viewport are not composed, so the native roster group spans the placed cards; anything beyond them is clipped
 * by the viewport exactly as the full-height roster was.
 */
internal fun LazyListState.placedMemberSpan(): Pair<Float, Float>? {
    val info = layoutInfo
    val placed = info.visibleItemsInfo.filter { it.contentType == GROUP_MEMBER_ROW_CONTENT_TYPE }
    val first = placed.firstOrNull() ?: return null
    val last = placed.last()
    val origin = info.viewportStartOffset
    return (first.offset - origin).toFloat() to (last.offset + last.size - origin).toFloat()
}

/** One roster card: row taps open the profile sheet, which carries the admin actions (#444/#635 scope rules). */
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
) {
    // Only another member with a presentable identity has a profile to
    // open, so self and unresolved rows stay inert and chevron-free.
    val profileNpub = if (isSelfRow) "" else appState.npubForDisplay(member.memberIdHex)
    val opensProfile = profileNpub.isNotBlank()
    val memberTitle = if (isSelfRow) stringResource(R.string.you) else controller.memberDisplayName(member)
    // The title actually shown decides: a member titled by their own key copies it (#3565).
    val titleIsKey = opensProfile && abbreviatesPublicKey(memberTitle, profileNpub)
    val profileLaunch =
        rememberMeasuredControlClick { origin ->
            appState.presentProfile(profileNpub, origin = origin)
        }
    ChatInfoMemberCard(
        index = index,
        count = count,
        suppressChrome = suppressChrome,
        nativeGroup = nativeGroup,
        nativeKey = member.memberIdHex,
        modifier = Modifier.testTag("chat_info.member.${member.memberIdHex}"),
    ) {
        PersonRow(
            segmented = false,
            title = memberTitle,
            subtitle = memberRoleLabel(controller.isAdmin(member), mutationPending),
            publicKey = profileNpub.takeIf { titleIsKey },
            publicKeyInTitle = true,
            avatarSeed = member.memberIdHex,
            avatarUrl = controller.memberAvatarUrl(member),
            followedAccount = member.memberIdHex,
            modifier =
                if (index == 0) {
                    profileLaunch.first.performanceTestTag(PerformanceTestTags.MEMBER_LIST)
                } else {
                    profileLaunch.first
                },
            onClick = if (opensProfile) profileLaunch.second else null,
            trailing =
                if (opensProfile) {
                    { ChatInfoRowChevron() }
                } else {
                    null
                },
            avatarDomain = AvatarImageLoader.publicProfiles(),
        )
    }
}
