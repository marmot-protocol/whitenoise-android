package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileAddableGroupsTest {
    @Test
    fun includesOnlyAdminGroupsWhereTargetIsMissing() {
        val self = "self"
        val target = "target"
        val eligible = item("eligible", name = "Friends", admins = listOf(self), members = listOf(self, "bob"))
        val notAdmin =
            item("not-admin", name = "Nope", admins = emptyList(), members = listOf(self, "bob"))
        val alreadyMember =
            item("already", name = "Already", admins = listOf(self), members = listOf(self, target))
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
                    listOf(
                        item(
                            "group",
                            name = "Friends",
                            admins = listOf("self"),
                            members = listOf("self", "bob"),
                        ),
                    ),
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

    @Test
    fun inviteToastCoversSuccessPartialAndFailureCounts() {
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 1, failures = 0),
            messageRes = R.string.toast_invitation_sending,
            kind = TransientNoticeKind.Confirmation,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 3, failures = 0),
            messageRes = R.string.toast_invitations_sending_to_groups,
            kind = TransientNoticeKind.Confirmation,
        )

        val failure = AppText.Plain("relay unavailable")
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 3, failures = 1, firstFailure = failure),
            messageRes = R.string.toast_invitations_started_some_groups_failed,
            detail = failure,
            copyable = true,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 2, failures = 2, firstFailure = failure),
            messageRes = R.string.toast_couldnt_add_members,
            detail = failure,
            copyable = true,
        )
    }

    @Test
    fun inviteOutcomeDismissesOnlyAfterCompleteSuccess() {
        assertTrue(ProfileGroupInviteOutcome(attempted = 2, failures = 0).completedSuccessfully)
        assertFalse(ProfileGroupInviteOutcome(attempted = 2, failures = 1).completedSuccessfully)
        assertFalse(ProfileGroupInviteOutcome(attempted = 2, failures = 2).completedSuccessfully)
        assertFalse(ProfileGroupInviteOutcome(attempted = 0, failures = 0).completedSuccessfully)
    }

    /** Groups the user waited on are never reported as failures, and waiting on all of them stays quiet. */
    @Test
    fun waitedGroupsAreReportedAsWaitingNotFailed() {
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 3, failures = 0, waited = 1),
            messageRes = R.string.toast_invitations_started_some_groups_waited,
            kind = TransientNoticeKind.Partial,
        )
        assertNull(profileGroupInviteToast(ProfileGroupInviteOutcome(attempted = 2, failures = 0, waited = 2)))
        val failure = AppText.Plain("relay unavailable")
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 3, failures = 1, firstFailure = failure, waited = 1),
            messageRes = R.string.toast_invitations_started_some_groups_failed,
            detail = failure,
            copyable = true,
        )
        assertFalse(ProfileGroupInviteOutcome(attempted = 3, failures = 0, waited = 1).completedSuccessfully)
    }

    /** A queued or unconfirmed invite commit is never reported as an invitation that is sending (#2452). */
    @Test
    fun queuedOrUnconfirmedInvitesAreNotReportedAsSending() {
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(1, 0, acceptances = listOf(InviteAcceptance.QUEUED)),
            messageRes = R.string.toast_invitation_queued,
            kind = TransientNoticeKind.Information,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(1, 0, acceptances = listOf(InviteAcceptance.UNCONFIRMED)),
            messageRes = R.string.toast_invitation_unconfirmed,
            kind = TransientNoticeKind.Information,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(2, 0, acceptances = List(2) { InviteAcceptance.QUEUED }),
            messageRes = R.string.toast_invitations_queued,
            kind = TransientNoticeKind.Information,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(2, 0, acceptances = List(2) { InviteAcceptance.UNCONFIRMED }),
            messageRes = R.string.toast_invitations_unconfirmed,
            kind = TransientNoticeKind.Information,
        )
    }

    /** A mixed selection names each weaker acceptance once, beside the waited or failed groups. */
    @Test
    fun mixedAcceptancesKeepEveryWeakerOutcomeVisible() {
        val queued = AppText.Resource(R.string.invite_note_some_queued)
        val unconfirmed = AppText.Resource(R.string.invite_note_some_unconfirmed)
        assertInviteToast(
            outcome =
                ProfileGroupInviteOutcome(
                    attempted = 3,
                    failures = 0,
                    acceptances =
                        listOf(InviteAcceptance.SENDING, InviteAcceptance.QUEUED, InviteAcceptance.UNCONFIRMED),
                ),
            messageRes = R.string.toast_invitations_started_for_groups,
            detail = AppText.Resource(R.string.invite_result_detail_lines, listOf(queued, unconfirmed)),
            kind = TransientNoticeKind.Information,
        )
        assertInviteToast(
            outcome =
                ProfileGroupInviteOutcome(
                    attempted = 3,
                    failures = 0,
                    waited = 1,
                    acceptances = listOf(InviteAcceptance.SENDING, InviteAcceptance.QUEUED),
                ),
            messageRes = R.string.toast_invitations_started_some_groups_waited,
            detail = queued,
            kind = TransientNoticeKind.Partial,
        )
        val failure = AppText.Plain("relay unavailable")
        assertInviteToast(
            outcome =
                ProfileGroupInviteOutcome(
                    attempted = 2,
                    failures = 1,
                    firstFailure = failure,
                    acceptances = listOf(InviteAcceptance.UNCONFIRMED),
                ),
            messageRes = R.string.toast_invitations_started_some_groups_failed,
            detail = AppText.Resource(R.string.invite_result_detail_lines, listOf(failure, unconfirmed)),
            copyable = true,
        )
        // An absent failure detail is skipped, never joined as an empty first line.
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(2, 1, acceptances = listOf(InviteAcceptance.UNCONFIRMED)),
            messageRes = R.string.toast_invitations_started_some_groups_failed,
            detail = unconfirmed,
            copyable = true,
        )
        assertInviteToast(
            outcome = ProfileGroupInviteOutcome(attempted = 2, failures = 1),
            messageRes = R.string.toast_invitations_started_some_groups_failed,
            copyable = true,
        )
    }

    @Test
    fun noInviteToastWhenNothingWasAttempted() {
        assertNull(profileGroupInviteToast(ProfileGroupInviteOutcome(attempted = 0, failures = 0)))
    }

    private fun assertInviteToast(
        outcome: ProfileGroupInviteOutcome,
        messageRes: Int,
        detail: AppText? = null,
        copyable: Boolean = false,
        kind: TransientNoticeKind? = null,
    ) {
        val toast = profileGroupInviteToast(outcome)
        assertEquals(messageRes, toast?.messageRes)
        assertEquals(detail, toast?.detail)
        assertEquals(copyable, toast?.copyable)
        kind?.let { assertEquals(it, toast?.kind) }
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
    ) = AppGroupRecordFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        groupIdHex = groupId,
        protocolProfile = dev.ipf.marmotkit.AppProtocolProfileFfi.LEGACY,
        profilePresent = false,
        endpoint = "endpoint",
        name = name,
        description = "",
        admins = admins,
        relays = listOf("wss://relay.example"),
        nostrGroupIdHex = "nostr-$groupId",
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia = encryptedMedia(),
        archived = false,
        pendingConfirmation = pending,
        unrecoverable = false,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
        disappearingMessageSecs = 0uL,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = false,
        disbanded = false,
        disbandRequest = null,
    )

    private fun member(memberId: String) =
        AppGroupMemberRecordFfi(
            memberIdHex = memberId,
            account = memberId,
            local = false,
        )

    private fun encryptedMedia() =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(
                        locatorKind = "blossom-v1",
                        baseUrl = "https://blossom.primal.net",
                    ),
                ),
        )
}
