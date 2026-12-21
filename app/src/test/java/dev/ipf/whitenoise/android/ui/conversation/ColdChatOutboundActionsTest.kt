package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.canQueueAttachmentBytes
import dev.ipf.whitenoise.android.state.canQueueMediaForAccount
import dev.ipf.whitenoise.android.state.canSendWithSeededMembership
import dev.ipf.whitenoise.android.state.editMessage
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies #5877: cold positively seeded active member chats accept attachment queuing, voice/sticker/poll/Wave
 * eligibility, and message edits before async `refreshMembers()` settles, while fail-closed safety boundaries and
 * verified-only admin moderation remain enforced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ColdChatOutboundActionsTest {
    /**
     * A cold positively seeded active member (`membersVerified == false`, `canSendMessages == false`) immediately
     * satisfies `canSendWithSeededMembership`, admits attachment queuing and message edits, and keeps remote
     * delete-for-everyone gated on verified membership.
     */
    @Test
    fun unverifiedSeededMemberAdmitsOutboundActionsWhileKeepingModerationVerified() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            val publishedEdits = mutableListOf<Pair<String, String>>()
            val controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = group(pending = false, name = "Cold Group"),
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                    messageEditPublisher = { _, _, target, text -> publishedEdits += target to text },
                )
            val ownMessage = timelineMessage(sender = ACCOUNT_ID).record
            try {
                assertFalse("fresh controller starts unverified", controller.membersVerified)
                assertTrue("member chat is positively seeded", controller.seededSelfMember)
                assertFalse("canSendMessages remains false before verification", controller.canSendMessages)
                assertTrue("seeded member satisfies cold outbound gate", controller.canSendWithSeededMembership)
                assertTrue(
                    "seeded member admits attachment queuing",
                    controller.canQueueAttachmentBytes(listOf(sampleAttachment()), replyTarget = null),
                )
                assertTrue(
                    "seeded member admits media account gate",
                    controller.canQueueMediaForAccount(ACCOUNT) { true },
                )
                assertFalse(
                    "delete-for-everyone stays verified-only",
                    controller.deleteCapabilityFor(ownMessage).canDeleteForEveryone,
                )

                controller.editMessage(ownMessage.messageIdHex, "edited body")
                assertEquals(listOf(ownMessage.messageIdHex to "edited body"), publishedEdits)

                // Positive cold DM baseline (resolved empty block list) also admits immediately.
                val coldDm =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = false, name = ""),
                        initialIsDm = true,
                        initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                    )
                try {
                    assertFalse("cold DM starts unverified", coldDm.membersVerified)
                    assertTrue(
                        "cold DM with resolved empty block list admits immediately",
                        coldDm.canSendWithSeededMembership,
                    )
                } finally {
                    coldDm.onCleared()
                }
            } finally {
                controller.onCleared()
                fixture.close()
            }
        }

    /**
     * Once async roster verification settles without the active account, the optimistic seeded window revokes
     * immediately and fails closed on `canSendWithSeededMembership`.
     */
    @Test
    fun staleSeedRevokesWhenRosterVerificationConfirmsNonMember() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            val controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = group(pending = false, name = "Stale Seed Group"),
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                    groupRosterReader = { _, groupIdHex ->
                        GroupRosterFfi(
                            groupIdHex = groupIdHex,
                            members =
                                listOf(
                                    GroupMemberDetailsFfi(
                                        memberIdHex = SENDER_HEX,
                                        account = null,
                                        local = false,
                                        isAdmin = false,
                                        isSelf = false,
                                        npub = "npub-$SENDER_HEX",
                                        displayName = null,
                                    ),
                                ),
                            epoch = 1uL,
                            rosterRevision = 1uL,
                            selfMembership = SelfMembershipFfi.REMOVED,
                            memberCount = 1u,
                            lifecycleState = GroupLifecycleStateFfi.STABLE,
                        )
                    },
                )
            try {
                assertTrue("seeded member starts eligible", controller.canSendWithSeededMembership)
                controller.retryMembers()
                assertTrue("roster is now verified", controller.membersVerified)
                assertFalse("verified roster excludes viewer", controller.isSelfMember)
                assertFalse("verified non-member must fail closed", controller.canSendWithSeededMembership)
            } finally {
                controller.onCleared()
                fixture.close()
            }
        }

    /**
     * A cold DM with an empty roster cache stays disabled until roster verification resolves the peer and runs the
     * block check; an unblocked peer then enables sends while a blocked peer stays disabled.
     */
    @Test
    fun coldDmWithEmptyRosterCacheStaysDisabledUntilPeerResolves() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            try {
                val unblockedDm =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = false, name = ""),
                        initialIsDm = true,
                        initialMemberSnapshot = null,
                        groupRosterReader = { _, groupIdHex -> dmRoster(groupIdHex) },
                    )
                try {
                    assertFalse("unresolved DM peer starts disabled", unblockedDm.canSendWithSeededMembership)
                    assertFalse(
                        "unresolved DM peer refuses attachment queuing",
                        unblockedDm.canQueueAttachmentBytes(listOf(sampleAttachment()), replyTarget = null),
                    )
                    unblockedDm.retryMembers()
                    assertTrue("resolved unblocked DM peer enables sends", unblockedDm.canSendWithSeededMembership)
                } finally {
                    unblockedDm.onCleared()
                }

                ZeroFetchGuardFixtures.installBlockedSender(fixture.state, SENDER_HEX)
                val blockedDm =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = false, name = ""),
                        initialIsDm = true,
                        initialMemberSnapshot = null,
                        groupRosterReader = { _, groupIdHex -> dmRoster(groupIdHex) },
                    )
                try {
                    assertFalse("blocked cold DM starts disabled", blockedDm.canSendWithSeededMembership)
                    blockedDm.retryMembers()
                    assertFalse("blocked DM stays disabled after peer resolves", blockedDm.canSendWithSeededMembership)
                } finally {
                    blockedDm.onCleared()
                }
            } finally {
                fixture.close()
            }
        }

    /**
     * Row-seeded groups with an empty roster cache remain eligible, while non-member states, pending invites,
     * terminal groups, and blocked or unresolved DM block mirrors fail closed.
     */
    @Test
    fun nonMembersPendingInvitesTerminalGroupsAndBlockedDmsFailClosed() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            try {
                val rowSeededGroup =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = false, name = "Row Seeded Group"),
                        initialIsDm = false,
                        initialMemberSnapshot = null,
                    )
                try {
                    assertFalse("row-seeded group starts unverified", rowSeededGroup.membersVerified)
                    assertTrue("selfMembership = MEMBER seeds membership", rowSeededGroup.seededSelfMember)
                    assertTrue("row-seeded group admits cold sends", rowSeededGroup.canSendWithSeededMembership)
                } finally {
                    rowSeededGroup.onCleared()
                }

                for (initialGroup in failClosedGroupCases()) {
                    assertColdSendRefused(
                        fixture.state,
                        initialGroup,
                        membersSnapshot(SENDER_HEX),
                        initialIsDm = false,
                    )
                }

                ZeroFetchGuardFixtures.installBlockedSender(fixture.state, SENDER_HEX)
                assertColdSendRefused(
                    fixture.state,
                    group(pending = false, name = ""),
                    membersSnapshot(SENDER_HEX),
                    initialIsDm = true,
                )
            } finally {
                fixture.close()
            }

            val unresolvedFixture = unresolvedBlockFixture()
            try {
                assertColdSendRefused(
                    unresolvedFixture.state,
                    group(pending = false, name = ""),
                    membersSnapshot(SENDER_HEX),
                    initialIsDm = true,
                )
            } finally {
                unresolvedFixture.close()
            }
        }

    /** Returns every non-member, pending-invite, terminal, and blocked-leave group state that must fail closed. */
    private fun failClosedGroupCases(): List<dev.ipf.marmotkit.AppGroupRecordFfi> =
        listOf(
            group(pending = true, name = "Pending Invite"),
            group(pending = false, name = "Removed").copy(selfMembership = SelfMembershipFfi.REMOVED),
            group(pending = false, name = "Left").copy(selfMembership = SelfMembershipFfi.LEFT),
            group(pending = false, name = "DeviceRemoved").copy(selfMembership = SelfMembershipFfi.DEVICE_REMOVED),
            group(pending = false, name = "Unrecoverable").copy(unrecoverable = true),
            group(pending = false, name = "Disbanding").copy(disbanding = true),
            group(pending = false, name = "Disbanded").copy(disbanded = true),
            group(pending = false, name = "BlockedLeave").copy(leaveBlocked = true),
        )

    /** Asserts that a controller built from [initialGroup] refuses cold outbound eligibility, media queue, and edit. */
    private suspend fun assertColdSendRefused(
        appState: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        initialGroup: dev.ipf.marmotkit.AppGroupRecordFfi,
        snapshot: dev.ipf.whitenoise.android.state.GroupMemberSnapshot?,
        initialIsDm: Boolean,
    ) {
        val publishedEdits = mutableListOf<String>()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = initialGroup,
                initialIsDm = initialIsDm,
                initialMemberSnapshot = snapshot,
                messageEditPublisher = { _, _, target, _ -> publishedEdits += target },
            )
        try {
            assertFalse("${initialGroup.name} must fail closed", controller.canSendWithSeededMembership)
            assertFalse(
                "${initialGroup.name} must refuse attachment queuing",
                controller.canQueueAttachmentBytes(listOf(sampleAttachment()), replyTarget = null),
            )
            controller.editMessage("msg-1", "blocked edit")
            assertTrue("${initialGroup.name} must not publish edits", publishedEdits.isEmpty())
        } finally {
            controller.onCleared()
        }
    }

    /** Builds a minimal valid in-memory attachment for queue-eligibility checks. */
    private fun sampleAttachment(): PendingAttachment = PendingAttachment(byteArrayOf(1, 2, 3), "image/png", "img.png")

    /** Builds a 2-member DM roster containing the viewer and [SENDER_HEX]. */
    private fun dmRoster(groupIdHex: String): GroupRosterFfi =
        GroupRosterFfi(
            groupIdHex = groupIdHex,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = ACCOUNT_ID,
                        account = ACCOUNT,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-$ACCOUNT_ID",
                        displayName = null,
                    ),
                    GroupMemberDetailsFfi(
                        memberIdHex = SENDER_HEX,
                        account = null,
                        local = false,
                        isAdmin = false,
                        isSelf = false,
                        npub = "npub-$SENDER_HEX",
                        displayName = null,
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 2u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** Builds a fixture whose block-list mirror is intentionally unresolved, as during cold startup. */
    private fun unresolvedBlockFixture(): MediaDownloadIntegrationFixture =
        MediaDownloadIntegrationFixture(
            accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)),
            accountIdHexResolver = { candidate ->
                when (candidate) {
                    ACCOUNT, ACCOUNT_ID -> ACCOUNT_ID
                    SENDER_HEX -> SENDER_HEX
                    else -> null
                }
            },
            seedEmptyBlockList = false,
        )
}
