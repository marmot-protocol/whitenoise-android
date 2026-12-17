package dev.ipf.whitenoise.android.ui.share

import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.common.PickerQuery
import dev.ipf.whitenoise.android.ui.common.pickerPeerIds

/** One share target with its resolved title and searchable names and keys. */
internal data class ShareChatPickerTargetPresentation(
    val item: ChatListItem,
    val title: String,
    private val names: List<String>,
    private val accountKeys: List<String>,
) {
    /** A pasted npub can identify a DM before its key label loads. Group IDs are never account keys. */
    fun matches(query: PickerQuery): Boolean =
        names.any(query::matchesName) ||
            query.matchesKey(item.group.groupIdHex) ||
            accountKeys.any(query::matchesAccount)
}

/** An unnamed pair can borrow a visible title and avatar even when the engine classifies it as a group. */
internal fun shareProfileIds(
    item: ChatListItem,
    ownerHex: String?,
): List<String> {
    if (item.isDm()) return pickerPeerIds(item, ownerHex)
    return listOfNotNull(
        GroupProjector.avatarAccount(
            item.group,
            item.presentationOtherMemberAccount,
            item.presentationMemberCount,
            ownerHex ?: item.ownerAccountIdHex,
        ),
    )
}

/** Resolves a target's visible title and its human and identity search values from the owner's aliases. */
internal fun shareTargetPresentation(
    item: ChatListItem,
    accountAliases: Map<String, ShareAccountAliases>,
    groupTitleCopy: GroupTitleCopy,
): ShareChatPickerTargetPresentation {
    val projectedTitle =
        item.sanitizedNamedTitle ?: GroupProjector.displayTitle(
            group = item.group,
            otherMemberAccount = item.presentationOtherMemberAccount,
            memberCount = item.presentationMemberCount,
            memberTitle = { accountIdHex ->
                accountAliases[accountIdHex]?.displayName ?: groupTitleCopy.unknownTitle
            },
            copy = groupTitleCopy,
            conversationKind = item.projection?.conversationKind,
            soleSelfMember = item.presentationActiveAccountIsSoleMember,
            selfAccountIdHex = item.ownerAccountIdHex,
        )
    val title =
        when {
            item.sanitizedNamedTitle != null || projectedTitle != groupTitleCopy.unknownTitle -> projectedTitle
            accountAliases.isNotEmpty() -> accountAliases.values.first().displayName
            else -> "${groupTitleCopy.unknownTitle} · ${IdentityFormatter.short(item.group.groupIdHex)}"
        }
    val searchableTitle =
        title.takeIf {
            item.sanitizedNamedTitle != null ||
                title == groupTitleCopy.groupOfPeople(item.presentationMemberCount) ||
                accountAliases.values.any { aliases -> title in aliases.human }
        }
    // A group can match its visible title, never the other member's private aliases or public key.
    val searchableAccounts = if (item.isDm()) accountAliases.values else emptyList()
    val humanSearchValues =
        (listOfNotNull(searchableTitle) + searchableAccounts.flatMap { it.human })
            .mapNotNull(ProfileSanitizer::displayName)
            .distinct()
    return ShareChatPickerTargetPresentation(
        item = item,
        title = title,
        names = humanSearchValues,
        accountKeys = searchableAccounts.flatMap { it.identity }.distinct(),
    )
}
