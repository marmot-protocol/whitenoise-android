package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatEncryptionStatusTest {
    @Test fun reinitializedGroupMapsEverySuccessorStatus() {
        assertEquals(
            ChatEncryptionStatus.UPGRADING,
            resolveChatEncryptionStatus(
                group(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.AWAITING),
                isSelfMember = true,
                mlsState = null,
            ),
        )
        assertEquals(
            ChatEncryptionStatus.UPGRADED_NOT_RECEIVED,
            resolveChatEncryptionStatus(
                group(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED),
                isSelfMember = true,
                mlsState = null,
            ),
        )
        assertEquals(
            ChatEncryptionStatus.UPGRADED_DISMISSED,
            resolveChatEncryptionStatus(
                group(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.DISMISSED),
                isSelfMember = true,
                mlsState = null,
            ),
        )
        assertNull(
            resolveChatEncryptionStatus(
                group(reinitialized = true, successorStatus = null),
                isSelfMember = true,
                mlsState = null,
            ),
        )
    }

    @Test fun unjoinedSuccessorStatesUseNeutralUnavailableHeadingInsteadOfSuccessHeading() {
        listOf(ChatEncryptionStatus.UPGRADED_NOT_RECEIVED, ChatEncryptionStatus.UPGRADED_DISMISSED).forEach { state ->
            assertEquals(R.string.chat_encryption_unavailable_title, state.titleRes)
            assertNotEquals(R.string.chat_encryption_quantum_safe_title, state.titleRes)
        }
    }

    /** A chat MDK reports as post-quantum shows the badge whether it was created that way or upgraded to it. */
    @Test fun freshAndUpgradedPostQuantumChatsShowTheBadge() {
        val fresh = mlsState(listOf(0x8001u, 0x8011u), GroupEncryptionStatusFfi.POST_QUANTUM)
        val upgraded = mlsState(listOf(0x8001u, 0x8010u, 0x8011u), GroupEncryptionStatusFfi.POST_QUANTUM)
        assertEquals(ChatEncryptionStatus.QUANTUM_SAFE, resolveChatEncryptionStatus(group(), true, fresh))
        assertEquals(ChatEncryptionStatus.QUANTUM_SAFE, resolveChatEncryptionStatus(group(), true, upgraded))
    }

    /**
     * Classical and unavailable chats stay hidden even when they require Identity Proof v3 or carry the ReInit
     * component, because only MDK's encryption status says which suite is active.
     */
    @Test fun classicalAndUnavailableChatsHideTheBadgeWhateverTheirComponents() {
        val components: List<UShort> = listOf(0x8001u, 0x8010u, 0x8011u)
        listOf(GroupEncryptionStatusFfi.CLASSICAL, GroupEncryptionStatusFfi.UNAVAILABLE).forEach { status ->
            assertNull(status.name, resolveChatEncryptionStatus(group(), true, mlsState(components, status)))
        }
        assertNull(resolveChatEncryptionStatus(group(), isSelfMember = true, mlsState = null))
    }

    /** MDK answers a retired group's MLS read for its successor, which says nothing about the group on screen. */
    @Test fun successorStateDoesNotDescribeTheRetiredGroup() {
        val successorMls = pqState().copy(groupIdHex = "33".repeat(32))
        assertNull(resolveChatEncryptionStatus(group(), isSelfMember = true, mlsState = successorMls))
        assertEquals(GroupEncryptionStatusFfi.UNAVAILABLE, activeChatEncryption(group(), true, successorMls))
    }

    /** Developer tools names every status MDK reports, and says unavailable while nothing confirms one. */
    @Test fun developerToolsNamesEveryReportedStatus() {
        assertEquals(
            R.string.chat_encryption_loading,
            chatEncryptionLabel(loading = true, GroupEncryptionStatusFfi.CLASSICAL),
        )
        assertEquals(
            R.string.chat_encryption_quantum_safe_title,
            chatEncryptionLabel(loading = false, GroupEncryptionStatusFfi.POST_QUANTUM),
        )
        assertEquals(
            R.string.chat_encryption_standard,
            chatEncryptionLabel(loading = false, GroupEncryptionStatusFfi.CLASSICAL),
        )
        assertEquals(
            R.string.chat_encryption_status_unavailable,
            chatEncryptionLabel(loading = false, GroupEncryptionStatusFfi.UNAVAILABLE),
        )
    }

    /** Developer tools and Chat Info read the same status, so a confirmed label always matches the badge. */
    @Test fun developerToolsAgreesWithChatInfo() {
        GroupEncryptionStatusFfi.entries.forEach { status ->
            val state = mlsState(emptyList(), status)
            val badge = resolveChatEncryptionStatus(group(), isSelfMember = true, mlsState = state)
            val label = chatEncryptionLabel(loading = false, activeChatEncryption(group(), true, state))
            assertEquals(status.name, badge == ChatEncryptionStatus.QUANTUM_SAFE, label == badge?.titleRes)
        }
    }

    /** Upgrade notices never read as a confirmed encryption in Developer tools. */
    @Test fun upgradeNoticesLeaveTheDeveloperAnswerUnavailable() {
        val retired = group(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.AWAITING)
        assertEquals(GroupEncryptionStatusFfi.UNAVAILABLE, activeChatEncryption(retired, true, pqState()))
    }

    /** Membership and lifecycle gates hide the badge and the developer answer even for a post-quantum read. */
    @Test fun nonActiveOrNonMemberOrLeavingGroupsHideQuantumSafeCard() {
        val pq = pqState()
        val hidden =
            mapOf(
                "non-member" to (group() to false),
                "pending" to (group(pendingConfirmation = true) to true),
                "leaving" to (group(leaveRequestPending = true) to true),
                "disbanding" to (group(disbanding = true) to true),
                "disbanded" to (group(disbanded = true) to true),
                "unrecoverable" to (group(unrecoverable = true) to true),
            )
        hidden.forEach { (case, input) ->
            val (group, isSelfMember) = input
            assertNull(case, resolveChatEncryptionStatus(group, isSelfMember, pq))
            assertEquals(case, GroupEncryptionStatusFfi.UNAVAILABLE, activeChatEncryption(group, isSelfMember, pq))
        }
    }

    /** A post-quantum MLS state for the chat on screen. */
    private fun pqState() = mlsState(emptyList(), GroupEncryptionStatusFfi.POST_QUANTUM)

    /** A stable two-member legacy-profile MLS state that requires [components] and reports [encryption]. */
    private fun mlsState(
        components: List<UShort>,
        encryption: GroupEncryptionStatusFfi,
    ) = AppGroupMlsStateFfi(
        groupIdHex = "11".repeat(32),
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        epoch = 3uL,
        memberCount = 2u,
        unrecoverable = false,
        requiredAppComponents = components,
        disbandingEnabled = false,
        disbanding = false,
        disbandingBlockers = emptyList(),
        disbandRequest = null,
        convergenceParked = false,
        encryptionStatus = encryption,
    )

    private fun group(
        reinitialized: Boolean = false,
        successorStatus: ReInitSuccessorStatusFfi? = null,
        pendingConfirmation: Boolean = false,
        leaveRequestPending: Boolean = false,
        disbanding: Boolean = false,
        disbanded: Boolean = false,
        unrecoverable: Boolean = false,
    ) = AppGroupRecordFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        groupIdHex = "11".repeat(32),
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        profilePresent = false,
        endpoint = "endpoint",
        name = "Test chat",
        description = "",
        admins = listOf("aa".repeat(32)),
        relays = listOf("wss://relay.example"),
        nostrGroupIdHex = "22".repeat(32),
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia =
            AppGroupEncryptedMediaComponentFfi(
                componentId = 0x8008u,
                component = "marmot.group.encrypted-media.v1",
                required = true,
                version = EncryptedMediaVersionFfi.V1,
                mediaFormat = "encrypted-media-v1",
                allowedLocatorKinds = listOf("blossom-v1"),
                defaultBlobEndpoints = listOf(AppBlobEndpointFfi("blossom-v1", "https://blossom.primal.net")),
            ),
        archived = false,
        pendingConfirmation = pendingConfirmation,
        unrecoverable = unrecoverable,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
        disappearingMessageSecs = 0uL,
        leaveRequestPending = leaveRequestPending,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = disbanding,
        disbanded = disbanded,
        reinitialized = reinitialized,
        successorGroupIdHex = null,
        successorStatus = successorStatus,
        disbandRequest = null,
    )
}
