package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.state.nativeBoundary
import dev.ipf.whitenoise.android.state.scriptedMediaSendAppState
import dev.ipf.whitenoise.android.state.sendAgentRequest
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies #5878: cold positively seeded active member chats expose and admit non-secret agent controls before async
 * `refreshMembers()` settles, while secret-question answers still require a verified 2-member roster and fail-closed
 * boundaries remain enforced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentColdChatControlsTest {
    /**
     * Before `retryMembers()` runs on a positively seeded active member chat, `canSendAgentControl` is true and a
     * non-secret Stop request is admitted, while a secret-question answer is still refused until membership verifies.
     */
    @Test
    fun unverifiedSeededMemberAdmitsNonSecretAgentControlButRefusesSecretAnswer() =
        runTest {
            val (session, turn) = AgentRecordingFixtures.load("codex_approval_allowed", events = 3)
            val shown = requireNotNull(AgentItemReader.read(turn.record, turn.projected))
            val rows = listOf(requireNotNull(session.projected), requireNotNull(turn.projected))
            val published = mutableListOf<List<List<String>>>()
            val timelineReads = AtomicInteger(0)
            val native = agentControlNative(shown.agentPubkeyHex, published, timelineReads) { rows }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            try {
                assertFalse("fresh controller starts unverified", controller.membersVerified)
                assertTrue("controller is positively seeded", controller.seededSelfMember)
                assertFalse("canSendMessages stays false before verification", controller.canSendMessages)
                assertTrue("seeded member satisfies cold agent control gate", controller.canSendAgentControl)

                val admitted = controller.sendAgentRequest(shown, AgentRequest.Interrupt("Stop"), "cold-stop")
                assertEquals(app.toast?.diagnosticReport, "accepted", admitted?.eventId)
                assertEquals(1, published.size)
                val readsBeforeSecret = timelineReads.get()
                assertEquals(2, readsBeforeSecret)

                val questionItem = shown.copy(rowId = "cold-secret-question")
                val secretRequest =
                    AgentRequest.Questions(
                        answers = listOf(AgentQuestionAnswer("q1", emptyList(), "top-secret")),
                        words = "Secret answer",
                        secret = true,
                    )
                assertNull(
                    "secret answer must still require verified 2-member roster",
                    controller.sendAgentRequest(questionItem, secretRequest, "cold-secret"),
                )
                assertEquals(1, published.size)
                assertEquals("secret refusal must stop before marmotIo", readsBeforeSecret, timelineReads.get())
                assertEquals(
                    AppText.Resource(R.string.agent_question_secret_refused),
                    app.toast?.title,
                )
            } finally {
                controller.onCleared()
            }
        }

    /**
     * Once async roster verification settles without the active account, `canSendAgentControl` revokes immediately.
     */
    @Test
    fun staleSeedRevokesAgentControlWhenRosterVerificationConfirmsNonMember() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            val controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = group(pending = false, name = "Stale Agent Group"),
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
                assertTrue("seeded member starts eligible", controller.canSendAgentControl)
                controller.retryMembers()
                assertTrue("roster is now verified", controller.membersVerified)
                assertFalse("verified roster excludes viewer", controller.isSelfMember)
                assertFalse("verified non-member must fail closed", controller.canSendAgentControl)
            } finally {
                controller.onCleared()
                fixture.close()
            }
        }

    /**
     * A cold DM with an empty roster cache stays disabled until roster verification resolves the peer and runs the
     * block check; an unblocked peer then enables agent controls while a blocked peer stays disabled.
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
                    assertFalse("unresolved DM peer starts disabled", unblockedDm.canSendAgentControl)
                    unblockedDm.retryMembers()
                    assertTrue("resolved unblocked DM peer enables agent controls", unblockedDm.canSendAgentControl)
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
                    assertFalse("blocked cold DM starts disabled", blockedDm.canSendAgentControl)
                    blockedDm.retryMembers()
                    assertFalse("blocked DM stays disabled after peer resolves", blockedDm.canSendAgentControl)
                } finally {
                    blockedDm.onCleared()
                }
            } finally {
                fixture.close()
            }
        }

    /**
     * Row-seeded groups with an empty roster cache remain eligible, while non-member states, pending invites,
     * terminal groups, and blocked or unresolved DM block mirrors fail closed on `canSendAgentControl`.
     */
    @Test
    fun nonMembersPendingInvitesTerminalGroupsAndBlockedDmsFailClosed() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        try {
            assertColdAgentControlAllowed(
                fixture.state,
                group(pending = false, name = "Active Cold Group"),
                membersSnapshot(SENDER_HEX),
                initialIsDm = false,
            )
            assertColdAgentControlAllowed(
                fixture.state,
                group(pending = false, name = "Row Seeded Group"),
                snapshot = null,
                initialIsDm = false,
            )
            assertColdAgentControlAllowed(
                fixture.state,
                group(pending = false, name = ""),
                membersSnapshot(SENDER_HEX),
                initialIsDm = true,
            )

            val cases =
                listOf(
                    group(pending = true, name = "Pending Invite") to membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "Removed").copy(selfMembership = SelfMembershipFfi.REMOVED) to
                        membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "Left").copy(selfMembership = SelfMembershipFfi.LEFT) to
                        membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "DeviceRemoved")
                        .copy(selfMembership = SelfMembershipFfi.DEVICE_REMOVED) to membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "Unrecoverable").copy(unrecoverable = true) to
                        membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "Disbanding").copy(disbanding = true) to membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "Disbanded").copy(disbanded = true) to membersSnapshot(SENDER_HEX),
                    group(pending = false, name = "BlockedLeave").copy(leaveBlocked = true) to
                        membersSnapshot(SENDER_HEX),
                )
            for ((initialGroup, snapshot) in cases) {
                assertColdAgentControlRefused(fixture.state, initialGroup, snapshot, initialIsDm = false)
            }

            ZeroFetchGuardFixtures.installBlockedSender(fixture.state, SENDER_HEX)
            assertColdAgentControlRefused(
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
            assertColdAgentControlRefused(
                unresolvedFixture.state,
                group(pending = false, name = ""),
                membersSnapshot(SENDER_HEX),
                initialIsDm = true,
            )
        } finally {
            unresolvedFixture.close()
        }
    }

    /** Verifies a positively seeded cold controller satisfies `canSendAgentControl` before verification. */
    private fun assertColdAgentControlAllowed(
        appState: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        initialGroup: dev.ipf.marmotkit.AppGroupRecordFfi,
        snapshot: dev.ipf.whitenoise.android.state.GroupMemberSnapshot?,
        initialIsDm: Boolean,
    ) {
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = initialGroup,
                initialIsDm = initialIsDm,
                initialMemberSnapshot = snapshot,
            )
        try {
            assertFalse("fresh baseline starts unverified", controller.membersVerified)
            assertTrue("fresh baseline is positively seeded", controller.seededSelfMember)
            assertTrue("clean cold baseline must allow agent controls", controller.canSendAgentControl)
        } finally {
            controller.onCleared()
        }
    }

    /** Verifies a controller constructed from [initialGroup] fails closed on `canSendAgentControl`. */
    private fun assertColdAgentControlRefused(
        appState: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        initialGroup: dev.ipf.marmotkit.AppGroupRecordFfi,
        snapshot: dev.ipf.whitenoise.android.state.GroupMemberSnapshot?,
        initialIsDm: Boolean,
    ) {
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = initialGroup,
                initialIsDm = initialIsDm,
                initialMemberSnapshot = snapshot,
            )
        try {
            assertFalse("${initialGroup.name} must refuse agent controls", controller.canSendAgentControl)
        } finally {
            controller.onCleared()
        }
    }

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

    /** Builds a bounded fake native interface that accepts custom kind-1202 agent control sends. */
    private fun agentControlNative(
        agent: String,
        published: MutableList<List<List<String>>>,
        timelineReads: AtomicInteger,
        rows: () -> List<TimelineMessageRecordFfi>,
    ): MarmotInterface {
        val boundary =
            nativeBoundary { name, args ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> emptyList<AppMessageRecordFfi>()
                    "timelineMessages" -> {
                        timelineReads.incrementAndGet()
                        val query = args[1] as TimelineMessageQueryFfi
                        assertEquals(agent, query.sender)
                        TimelinePageFfi(rows(), false, false)
                    }
                    else -> error("Unexpected call $name")
                }
            }
        return object : MarmotInterface by boundary {
            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                published += tags
                return LocalSendAcceptanceFfi(clientToken, "accepted")
            }
        }
    }
}
