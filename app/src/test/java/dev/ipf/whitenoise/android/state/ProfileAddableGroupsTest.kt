package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileAddableGroupsTest {
    @Test
    fun includesOnlyAdminGroupsWhereTargetIsMissing() {
        val self = "self"
        val target = "target"
        val eligible = item("eligible", name = "Friends", admins = listOf(self), members = listOf(self, "bob"))
        val notAdmin = item("not-admin", name = "Nope", admins = emptyList(), members = listOf(self, "bob"))
        val alreadyMember = item("already", name = "Already", admins = listOf(self), members = listOf(self, target))
        val pendingInvite =
            item(
                "pending",
                name = "Pending",
                admins = listOf(self),
                members = listOf(self),
                pending = true,
            )
        val directMessage = item("dm", name = "", admins = listOf(self), members = listOf(self, "bob"))
        assertEquals(
            listOf("eligible"),
            profileAddableGroupItems(
                items = listOf(eligible, notAdmin, alreadyMember, pendingInvite, directMessage),
                targetAccountIdHex = target,
                activeAccountIdHex = self,
            ).map { it.group.groupIdHex },
        )
    }

    @Test
    fun selfProfileHasNoAddableGroups() {
        assertTrue(
            profileAddableGroupItems(
                items =
                    listOf(item("group", name = "Friends", admins = listOf("self"), members = listOf("self", "bob"))),
                targetAccountIdHex = "SELF",
                activeAccountIdHex = "self",
            ).isEmpty(),
        )
    }

    @Test
    fun unresolvedAdminGroupsSurfaceAsLoadingInsteadOfTerminalEmpty() {
        val state =
            profileAddableGroupsState(
                items = listOf(item("pending-roster", name = "Friends", admins = listOf("self"), members = null)),
                targetAccountIdHex = "target",
                activeAccountIdHex = "self",
            )
        assertTrue(state.groups.isEmpty())
        assertEquals(setOf("pending-roster"), state.pendingGroupIds)
        assertEquals(ProfileGroupPickerLoadState.LOADING, state.loadState)
    }

    @Test
    fun failedUnresolvedRosterOffersRetryWithoutHidingKnownGroups() {
        val state =
            profileAddableGroupsState(
                items =
                    listOf(
                        item("ready", name = "Ready", admins = listOf("self"), members = listOf("self")),
                        item("failed", name = "Failed", admins = listOf("self"), members = null),
                    ),
                targetAccountIdHex = "target",
                activeAccountIdHex = "self",
                failedGroupIds = setOf("FAILED"),
            )
        assertEquals(listOf("ready"), state.groups.map { it.group.groupIdHex })
        assertEquals(setOf("failed"), state.pendingGroupIds)
        assertEquals(ProfileGroupPickerLoadState.FAILED, state.loadState)
    }

    @Test
    fun promotableGroupsRequireSharedMembershipAndNonAdminTarget() {
        val state =
            profilePromotableGroupsState(
                items =
                    listOf(
                        item("eligible", name = "Friends", admins = listOf("self"), members = listOf("self", "target")),
                        item("target-absent", name = "Other", admins = listOf("self"), members = listOf("self")),
                        item(
                            "already-admin",
                            name = "Admins",
                            admins = listOf("self", "target"),
                            members = listOf("self", "target"),
                        ),
                        item("not-admin", name = "No access", admins = emptyList(), members = listOf("self", "target")),
                    ),
                targetAccountIdHex = "target",
                activeAccountIdHex = "self",
            )
        assertEquals(listOf("eligible"), state.groups.map { it.group.groupIdHex })
        assertEquals(ProfileGroupPickerLoadState.READY, state.loadState)
    }

    @Test
    fun unresolvedManagedGroupKeepsGeneralAdminPathLoading() {
        val state =
            profilePromotableGroupsState(
                items = listOf(item("pending-roster", name = "Friends", admins = listOf("self"), members = null)),
                targetAccountIdHex = "target",
                activeAccountIdHex = "self",
            )
        assertTrue(state.groups.isEmpty())
        assertEquals(setOf("pending-roster"), state.pendingGroupIds)
        assertEquals(ProfileGroupPickerLoadState.LOADING, state.loadState)
    }

    private fun item(
        groupId: String,
        name: String,
        admins: List<String>,
        members: List<String>?,
        pending: Boolean = false,
    ) = ChatListItem(
        group = group(groupId, name, admins, pending),
        latest = null,
        otherMemberAccount = null,
        memberCount = members?.size ?: 0,
        memberSnapshot = members?.let { GroupMemberSnapshot(it.map(::member)) },
    )

    private fun group(
        groupId: String,
        name: String,
        admins: List<String>,
        pending: Boolean,
    ) = stateBGroupRecord().copy(
        groupIdHex = groupId,
        protocolProfile = dev.ipf.marmotkit.AppProtocolProfileFfi.LEGACY,
        endpoint = "endpoint",
        name = name,
        admins = admins,
        nostrGroupIdHex = "nostr-$groupId",
        encryptedMedia = encryptedMedia(),
        pendingConfirmation = pending,
    )

    private fun member(memberId: String) =
        AppGroupMemberRecordFfi(
            memberIdHex = memberId,
            account = memberId,
            local = false,
        )

    private fun encryptedMedia() =
        stateBEncryptedMedia().copy(
            version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(
                        locatorKind = "blossom-v1",
                        baseUrl = "https://blossom.primal.net",
                    ),
                ),
        )
}
