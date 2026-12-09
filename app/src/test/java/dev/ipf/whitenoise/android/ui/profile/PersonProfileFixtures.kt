package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.ui.UiOtherFixtures

/** Current native roster fixtures, using the existing production FFI constructor shapes. */
internal fun personTestGroup(
    groupId: String,
    name: String,
    admins: List<String> = emptyList(),
    members: List<String>?,
    pending: Boolean = false,
) = ChatListItem(
    group = group(groupId, name, admins, pending),
    latest = null,
    otherMemberAccount = null,
    memberCount = members?.size ?: 0,
    memberSnapshot = members?.let { GroupMemberSnapshot(it.map(::member)) },
)

/** Builds a group record fixture. */
private fun group(
    groupId: String,
    name: String,
    admins: List<String>,
    pending: Boolean,
) = UiOtherFixtures.groupRecord(groupId, "nostr-$groupId").copy(
    name = name,
    admins = admins,
    relays = listOf("wss://relay.example"),
    encryptedMedia = encryptedMedia(),
    pendingConfirmation = pending,
)

private fun member(memberId: String) =
    AppGroupMemberRecordFfi(
        memberIdHex = memberId,
        account = memberId,
        local = false,
    )

/** Builds an encrypted media reference fixture. */
private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")
