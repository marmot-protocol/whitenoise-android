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

    @Test fun activeGroupRequiresGroupReInitComponent0x8010NotIdentityProof0x8011() {
        val activeGroup = group()
        assertEquals(
            ChatEncryptionStatus.QUANTUM_SAFE,
            resolveChatEncryptionStatus(
                activeGroup,
                isSelfMember = true,
                mlsState = mlsState(listOf(0x8001u, 0x8010u, 0x8011u)),
            ),
        )
        assertNull(
            resolveChatEncryptionStatus(
                activeGroup,
                isSelfMember = true,
                mlsState = mlsState(listOf(0x8001u, 0x8011u)),
            ),
        )
        assertNull(
            resolveChatEncryptionStatus(
                activeGroup,
                isSelfMember = true,
                mlsState = null,
            ),
        )
    }

    /** MDK answers a retired group's MLS read for its successor, which says nothing about the group on screen. */
    @Test fun successorStateDoesNotDescribeTheRetiredGroup() {
        val successorMls = mlsState(listOf(0x8010u)).copy(groupIdHex = "33".repeat(32))
        assertNull(resolveChatEncryptionStatus(group(), isSelfMember = true, mlsState = successorMls))
    }

    /** Developer tools names a confirmed status in Chat Info's words and never presents an upgrade notice as one. */
    @Test fun developerToolsNamesOnlyAConfirmedStatus() {
        val unavailable = R.string.chat_encryption_status_unavailable
        assertEquals(unavailable, chatEncryptionLabel(loading = false, status = null))
        ChatEncryptionStatus.entries.forEach { status ->
            val confirmed = status == ChatEncryptionStatus.QUANTUM_SAFE
            val expected = if (confirmed) R.string.chat_encryption_quantum_safe_title else unavailable
            assertEquals(status.name, expected, chatEncryptionLabel(loading = false, status = status))
        }
    }

    @Test fun nonActiveOrNonMemberOrLeavingGroupsHideQuantumSafeCard() {
        val reinitMls = mlsState(listOf(0x8010u))
        assertNull(resolveChatEncryptionStatus(group(), isSelfMember = false, mlsState = reinitMls))
        assertNull(
            resolveChatEncryptionStatus(group(pendingConfirmation = true), isSelfMember = true, mlsState = reinitMls),
        )
        assertNull(
            resolveChatEncryptionStatus(group(leaveRequestPending = true), isSelfMember = true, mlsState = reinitMls),
        )
        assertNull(resolveChatEncryptionStatus(group(disbanding = true), isSelfMember = true, mlsState = reinitMls))
        assertNull(resolveChatEncryptionStatus(group(disbanded = true), isSelfMember = true, mlsState = reinitMls))
        assertNull(resolveChatEncryptionStatus(group(unrecoverable = true), isSelfMember = true, mlsState = reinitMls))
    }

    /** A stable two-member legacy-profile MLS state that requires [components]. */
    private fun mlsState(components: List<UShort>) =
        AppGroupMlsStateFfi(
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
            encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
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
