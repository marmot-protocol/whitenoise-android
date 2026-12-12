package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AttachmentAutomaticPolicyDeferredException
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.automaticMediaBlockedByPendingInvite
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.GROUP_AVATAR_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.TINY_JPEG
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.TINY_PNG
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.installBlockedSender
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.jpegAutolinkDocument
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.missingDurableAvatar
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleAgentItem
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleNostrEvent
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleOperation
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleReactionEntry
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.setWifiNetwork
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sha256Hex
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.testTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemRowContext
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLabAvatar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverview
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverviews
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.conversation.media.remoteGiphyNetworkAllowed
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.PublicJpegMessagePreviews
import dev.ipf.whitenoise.android.ui.conversation.messages.publicJpegPreviewOwnerCurrent
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.enabledForMessage
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionDetailsContent
import dev.ipf.whitenoise.android.ui.conversation.reactions.conversationReactionArtwork
import dev.ipf.whitenoise.android.ui.conversation.share.ConversationSharedUserCard
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerMessageContent
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.SoleAdminDeletePicker
import dev.ipf.whitenoise.android.ui.group.TransferAdminSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies opened pending/unresolved invites and blocked senders/DM peers never trigger automatic remote avatar
 * fetches, Nostr event card relay dialing, public JPEG preview fetches, or foreground media/GIPHY/sticker/emoji/
 * reaction-artwork auto-downloads, while accepted chats and unblocked senders continue working normally.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class OpenedInviteBlockedZeroFetchGuardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedAvatarUrls = CopyOnWriteArrayList<String>()
    private val trackedControllers = mutableListOf<ConversationController>()
    private var activeFixture: MediaDownloadIntegrationFixture? = null

    /** Resets process-wide avatar caches, JPEG preview preferences, and records every profile image fetch. */
    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            TINY_PNG
        }
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("whitenoise.public_jpeg_previews", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Clears controllers, fixtures, and avatar caches after every test. */
    @After
    fun tearDown() {
        trackedControllers.forEach { runCatching { it.onCleared() } }
        trackedControllers.clear()
        activeFixture?.close()
        activeFixture = null
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
    }

    /**
     * An unresolved invite keeps `group.pendingConfirmation == false` for invite banner semantics while failing
     * closed for header avatar fetches until confirmation resolves as accepted.
     */
    @Test
    fun conversationTopBarFailsClosedWhileInviteConfirmationUnresolvedAndFetchesWhenAccepted() {
        val state = fixtureWithProfiles().state
        val unresolvedGroup = group(pending = true, avatarUrl = GROUP_AVATAR_URL, name = "Unresolved Group")
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = unresolvedGroup,
                    initialInviteConfirmationUnresolved = true,
                ),
            )
        assertFalse(controller.group.pendingConfirmation)
        assertTrue(controller.inviteConfirmationUnresolved)
        assertTrue(controller.headerRemoteAvatarFetchBlocked())
        assertNull(controller.avatarUrl)

        composeRule.setContent { WhiteNoiseTheme { TestConversationTopBar(state, controller, dmHint = false) } }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle {
            controller.inviteConfirmationUnresolved = false
            controller.group = unresolvedGroup.copy(pendingConfirmation = false)
        }
        assertFalse(controller.headerRemoteAvatarFetchBlocked())
        assertEquals(GROUP_AVATAR_URL, controller.avatarUrl)
        awaitAvatarUrl(GROUP_AVATAR_URL)
    }

    /**
     * Optimistic Join keeps automatic fetch restrictions active while the native Join call is suspended, when
     * it fails and rolls back, and when an ambiguous native outcome leaves `inviteAcceptanceAwaitingAuthority`
     * pending, releasing automatic header fetches only after positive native confirmation.
     */
    @Test
    fun optimisticJoinKeepsAutomaticFetchesBlockedUntilPositiveConfirmation() {
        val state = fixtureWithProfiles().state
        val pendingWelcome =
            group(pending = true, avatarUrl = GROUP_AVATAR_URL, name = "Optimistic Group")
                .copy(viaWelcomeMessageIdHex = "ee".repeat(32))
        val gate = CompletableDeferred<Result<dev.ipf.marmotkit.AppGroupRecordFfi>>()
        val entered = CompletableDeferred<Unit>()
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = pendingWelcome,
                    inviteAcceptor = { _, _ ->
                        entered.complete(Unit)
                        gate.await().getOrThrow()
                    },
                ),
            )
        composeRule.setContent { WhiteNoiseTheme { TestConversationTopBar(state, controller, dmHint = false) } }
        settleComposeEffects()

        runBlocking {
            val joinJob = async { controller.acceptInvite(notify = false) }
            entered.await()
            assertFalse(controller.group.pendingConfirmation)
            assertTrue(controller.automaticMediaBlockedByPendingInvite)
            assertTrue(controller.headerRemoteAvatarFetchBlocked())
            settleComposeEffects()
            assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

            gate.complete(Result.failure(MarmotKitException.GroupInviteNotPending()))
            assertFalse(joinJob.await())
            assertNotNull(controller.inviteAcceptanceAwaitingAuthority)
            assertTrue(controller.automaticMediaBlockedByPendingInvite)
            assertTrue(controller.headerRemoteAvatarFetchBlocked())
            settleComposeEffects()
            assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
        }

        composeRule.runOnIdle {
            controller.inviteAcceptanceAwaitingAuthority = null
            controller.group = pendingWelcome.copy(pendingConfirmation = false)
        }
        assertFalse(controller.headerRemoteAvatarFetchBlocked())
        awaitAvatarUrl(GROUP_AVATAR_URL)
    }

    /** A failed optimistic Join rolls back to pending confirmation with zero remote fetches throughout. */
    @Test
    fun failedOptimisticJoinRollsBackWithZeroRemoteFetches() =
        runBlocking {
            val state = fixtureWithProfiles().state
            val pendingWelcome =
                group(pending = true, avatarUrl = GROUP_AVATAR_URL, name = "Failed Join Group")
                    .copy(viaWelcomeMessageIdHex = "ff".repeat(32))
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val controller =
                track(
                    ConversationController(
                        appState = state,
                        initialGroup = pendingWelcome,
                        inviteAcceptor = { _, _ ->
                            entered.complete(Unit)
                            gate.await()
                            throw IllegalStateException("native join failed")
                        },
                    ),
                )
            val joinJob = async { controller.acceptInvite(notify = false) }
            entered.await()
            assertFalse(controller.group.pendingConfirmation)
            assertTrue(controller.automaticMediaBlockedByPendingInvite)
            gate.complete(Unit)
            assertFalse(joinJob.await())
            assertTrue(controller.group.pendingConfirmation)
            assertTrue(controller.automaticMediaBlockedByPendingInvite)
            assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
        }

    /**
     * Sender avatars, shared-user cards, agent operation rows, and agent timeline rows perform zero remote
     * avatar fetches or MDK avatar acquisitions on pending invites, unresolved invites, and blocked senders.
     */
    @Test
    fun openedConversationAvatarsBlockRemoteFetchOnPendingInviteUnresolvedInviteAndBlockedSender() {
        val fixture = fixtureWithProfiles()
        val state = fixture.state
        val avatarRequests = AtomicInteger(0)
        fixture.onRequestAvatarAssets = { _, _ -> avatarRequests.incrementAndGet() }
        val controllers = blockedAndPendingGroupControllers(state)
        installBlockedSender(state)

        composeRule.setContent {
            WhiteNoiseTheme {
                controllers.forEach { controller -> ConversationAvatarSurfaces(state, controller) }
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
        assertEquals(0, avatarRequests.get())
    }

    /** A blocked DM peer suppresses ConversationTopBar remote avatar fetches while unblocked DMs fetch normally. */
    @Test
    fun conversationTopBarBlocksRemoteAvatarForBlockedDmPeer() {
        val state = fixtureWithProfiles().state
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "", avatarUrl = null),
                    initialIsDm = true,
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                ),
            )
        assertEquals(SENDER_PICTURE_URL, state.avatarUrl(SENDER_HEX))
        installBlockedSender(state)
        assertTrue(controller.headerRemoteAvatarFetchBlocked())

        composeRule.setContent { WhiteNoiseTheme { TestConversationTopBar(state, controller, dmHint = true) } }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), accountRef = ACCOUNT)
        }
        assertFalse(controller.headerRemoteAvatarFetchBlocked())
        assertEquals(SENDER_PICTURE_URL, controller.avatarUrl)
        awaitAvatarUrl(SENDER_PICTURE_URL)
    }

    /**
     * Nostr event card resolution never dials relays automatically on pending invites, unresolved invites,
     * blocked DM peers, or messages from blocked group senders, while unblocked senders resolve normally.
     */
    @Test
    fun nostrEventCardsBlockAutomaticRelayResolutionOnPendingInviteAndBlockedSender() =
        runBlocking {
            val state = fixtureWithProfiles().state
            val (pendingController, unresolvedController, acceptedController) = blockedAndPendingGroupControllers(state)
            installBlockedSender(state)
            val refreshCount = AtomicInteger(0)
            val authorRefreshCount = AtomicInteger(0)
            val eventRef = NostrEventReference.Event("e".repeat(64), relayHints = listOf("wss://attacker.invalid"))
            val pendingResolver =
                NostrEventCardResolver(
                    parentScope = this,
                    readCached = { refs -> refs.map { null } },
                    refresh = {
                        refreshCount.incrementAndGet()
                        NostrEventCardState.Loaded(sampleNostrEvent().toCardModel())
                    },
                    refreshAuthor = { loaded ->
                        authorRefreshCount.incrementAndGet()
                        loaded
                    },
                    allowAutomaticNetwork = { !pendingController.automaticMediaBlockedFor() },
                )
            try {
                assertNull(pendingResolver.enabledForMessage(pendingController, SECOND_MEMBER_HEX))
                assertNull(pendingResolver.enabledForMessage(unresolvedController, SECOND_MEMBER_HEX))
                assertNull(pendingResolver.enabledForMessage(acceptedController, SENDER_HEX))
                assertNotNull(pendingResolver.enabledForMessage(acceptedController, SECOND_MEMBER_HEX))

                pendingResolver.state(eventRef, "nostr:nevent1attacker")
                delay(150L)
                assertEquals(0, refreshCount.get())
                assertEquals(0, authorRefreshCount.get())
            } finally {
                pendingResolver.close()
            }
        }

    /**
     * [PublicJpegMessagePreviews] respects [ConversationController.automaticAttachmentDownloadsPaused] so pending
     * invites, unresolved invites, and blocked senders never initiate public JPEG HTTP fetches.
     */
    @Test
    fun publicJpegPreviewsBlockFetchesOnPendingInviteUnresolvedInviteAndBlockedSender() {
        val fixture = fixtureWithProfiles()
        val state = fixture.state
        setWifiNetwork(state)
        assertTrue(runBlocking { state.publicJpegPreviewPreferences.setEnabled(ACCOUNT_ID, true) })
        val fetchCount = AtomicInteger(0)
        fixture.onDownloadProfileImage = { _, _ ->
            fetchCount.incrementAndGet()
            TINY_JPEG
        }
        val document = jpegAutolinkDocument("https://images.example/${sha256Hex(TINY_JPEG)}.jpg")
        val (pendingController, unresolvedController, acceptedController) = blockedAndPendingGroupControllers(state)
        installBlockedSender(state)
        assertTrue(state.publicJpegPreviewNetworkAllowed())
        assertTrue(publicJpegPreviewOwnerCurrent(state, ACCOUNT, ACCOUNT_ID, state.runtimeGeneration))
        assertFalse(acceptedController.automaticAttachmentDownloadsPaused(SECOND_MEMBER_HEX))
        val showUnblocked = mutableStateOf(false)

        composeRule.setContent {
            PreviewProbe(state, "msg-p", document, pendingController, SECOND_MEMBER_HEX)
            PreviewProbe(state, "msg-u", document, unresolvedController, SECOND_MEMBER_HEX)
            PreviewProbe(state, "msg-b", document, acceptedController, SENDER_HEX)
            if (showUnblocked.value) {
                PreviewProbe(state, "msg-ok", document, acceptedController, SECOND_MEMBER_HEX)
            }
        }
        settleComposeEffects()
        assertEquals(0, fetchCount.get())

        composeRule.runOnIdle { showUnblocked.value = true }
        awaitComposeCondition { fetchCount.get() >= 1 }
    }

    /**
     * Foreground attachment transfers, GIPHY, and reaction artwork enforce blocked-sender and
     * blocked-DM holds while permitting explicit manual downloads and unblocked senders.
     */
    @Test
    fun foregroundMediaGiphyAndReactionArtworkEnforceBlockedSenderHolds() =
        runBlocking {
            val fixture = fixtureWithProfiles()
            val state = fixture.state
            setWifiNetwork(state)
            val groupController = acceptedGroupController(state)
            val blockedDmController = blockedDmController(state)
            installBlockedSender(state)

            assertBlockedForegroundPolicies(groupController, blockedDmController)
            assertBlockedAttachmentDownloadDeferred(groupController, fixture)

            fixture.onReactionAttachment = { _, _, _ -> sampleReactionEntry(SENDER_HEX) }
            assertNull(conversationReactionArtwork(state, groupController).load("react-1", allowNetwork = true))
            assertEquals(0, fixture.automaticDemands.get())
            assertFalse(conversationReactionArtwork(state, blockedDmController).allowNetwork())
        }

    /** Stickers from a blocked sender or on a pending/unresolved invite never fetch automatically. */
    @Test
    fun stickerMessageContentBlocksAutomaticFetchForBlockedSenderAndPendingInvite() {
        val fixture = fixtureWithProfiles()
        val state = fixture.state
        setWifiNetwork(state)
        val groupController = acceptedGroupController(state)
        val unresolvedController = unresolvedInviteController(state)
        installBlockedSender(state)
        val stickerRef = StickerRefFfi("30031:$SENDER_HEX:pack", "wave", "ab".repeat(32))
        val stickerFetches = AtomicInteger(0)
        fixture.onFetchStickerAsset = { _, _ ->
            stickerFetches.incrementAndGet()
            error("blocked-sender or unresolved-invite sticker must not fetch automatically")
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                StickerMessageContent(stickerRef, false, groupController, state, senderPubkeyHex = SENDER_HEX)
                StickerMessageContent(
                    ref = stickerRef,
                    mine = false,
                    controller = unresolvedController,
                    appState = state,
                    senderPubkeyHex = SECOND_MEMBER_HEX,
                )
            }
        }
        settleComposeEffects()
        assertEquals(0, stickerFetches.get())
    }

    /**
     * Group member roster/admin pickers, reaction details, and agent selector/overview avatars trigger zero
     * remote fetches for pending invites, blocked members, or an unbound block-list mirror.
     */
    @Test
    fun groupMemberReactionAndAgentAvatarSurfacesBlockRemoteFetchWhenBlockedOrUnresolved() {
        val state = fixtureWithProfiles().state
        val controllers = blockedAndPendingGroupControllers(state)
        val accepted = controllers.last()
        installBlockedSender(state)
        val blockedMember = AppGroupMemberRecordFfi(memberIdHex = SENDER_HEX, account = null, local = false)
        val sessionBody = AgentItemBody.Session(settings = emptyList(), title = "Session")
        val overview =
            AgentOverview(
                session =
                    AgentItem(
                        rowId = "session-1",
                        agentPubkeyHex = SENDER_HEX,
                        version = 1,
                        state = AgentItemState.Running,
                        title = "Session",
                        text = "",
                        itemId = "session-1",
                        session = "s1",
                        turn = null,
                        body = sessionBody,
                    ),
                body = sessionBody,
                status = AgentStatus.Idle,
            )

        composeRule.setContent {
            WhiteNoiseTheme {
                controllers.forEach { controller ->
                    AgentLabAvatar(
                        entry =
                            AgentSelectorEntry(
                                pubkeyHex = SENDER_HEX,
                                name = "Mallory",
                                pictureUrl = SENDER_PICTURE_URL,
                                status = AgentStatus.Idle,
                                lab = null,
                                settings = emptyList(),
                                allowRemoteAvatarFetch = !controller.automaticMediaBlockedFor(SENDER_HEX),
                            ),
                        size = 24.dp,
                    )
                    AgentOverviews(
                        overviews = listOf(overview),
                        appState = state,
                        controller = controller,
                        readOnly = true,
                        onOpenActivity = {},
                        selectedAgentHex = SENDER_HEX,
                    )
                    GroupMemberRosterRow(
                        appState = state,
                        controller = controller,
                        member = blockedMember,
                        index = 0,
                        count = 1,
                        isSelfRow = false,
                        mutationPending = false,
                        nativeGroup = "roster",
                        suppressChrome = { false },
                    )
                    ReactionDetailsContent(
                        participants = listOf(ReactionParticipant(SENDER_HEX, "👍", 1uL)),
                        appState = state,
                        onRemoveOwnReaction = null,
                        allowRemoteAvatarFetch = { sender -> !controller.automaticMediaBlockedFor(sender) },
                    )
                }
                TransferAdminSheet(listOf(blockedMember), accepted, state, busy = false, onPick = {}, onDismiss = {})
                SoleAdminDeletePicker(listOf(blockedMember), state, onPick = {}, onDismiss = {})
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** Verifies conversation avatar, event-card, preview, and media surfaces remain wired to the shared guards. */
    @Test
    fun conversationSurfacesStayWiredToZeroFetchGuards() {
        val expectations =
            listOf(
                "src/main/java/dev/ipf/whitenoise/android/ui/common/DurableAvatar.kt" to
                    "acquireMissing: Boolean = true",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationTopBar.kt" to
                    "allowRemoteFetch = allowHeaderRemoteAvatarFetch",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageReactionChrome.kt" to
                    "acquireMissing = allowRemoteFetch",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AgentOperationRow.kt" to
                    "allowRemoteFetch = sender.allowRemoteFetch",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentItemTimelineRow.kt" to
                    "allowRemoteFetch = allowRemoteFetch",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/BubbleContentBlocks.kt" to
                    "eventCardResolver.enabledForMessage(controller, record.sender)",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/BubbleContentBlocks.kt" to
                    "allowAutomaticNetwork = { !controller.automaticMediaBlockedFor(record.sender) }",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NativePublicEventCard.kt" to
                    "allowAutomaticNetwork = { !controller.automaticMediaBlockedFor() }",
                "src/main/java/dev/ipf/whitenoise/android/ui/settings/BlockedUsersScreen.kt" to
                    "allowRemoteAvatarFetch = false",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleOverlays.kt" to
                    "messageDetailsSenderAvatarUrl(controller, appState, record.sender)",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageDetailsScreen.kt" to
                    "allowRemoteFetch = recipient.allowRemoteAvatarFetch",
                "src/main/java/dev/ipf/whitenoise/android/state/BlockList.kt" to
                    "snapshot.accountRef == null || accountRef == null || snapshot.accountRef != accountRef",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentLabAvatar.kt" to
                    "allowRemoteFetch = entry.allowRemoteAvatarFetch",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentComposerSelector.kt" to
                    "val allowRemoteAvatar = !controller.automaticMediaBlockedFor(hex)",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentOverview.kt" to
                    "val allowRemoteAvatarOf: (String) -> Boolean = { !controller.automaticMediaBlockedFor(it) }",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentOverviewSwitcher.kt" to
                    "allowRemoteAvatarFetch = allowRemoteAvatarFetchOf(hex)",
                "src/main/java/dev/ipf/whitenoise/android/ui/group/GroupMemberRoster.kt" to
                    "allowRemoteAvatarFetch = !controller.automaticMediaBlockedFor(member.memberIdHex)",
                "src/main/java/dev/ipf/whitenoise/android/ui/group/GroupMembers.kt" to
                    "allowRemoteAvatarFetch = !controller.automaticMediaBlockedFor(member.memberIdHex)",
                "src/main/java/dev/ipf/whitenoise/android/ui/group/GroupMembers.kt" to
                    "allowRemoteFetch = appState.allowsRemoteMemberAvatar(member.memberIdHex)",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/CompleteReactionDetailsSheet.kt" to
                    "allowRemoteAvatarFetch = { sender -> !controller.automaticMediaBlockedFor(sender) }",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/Reactions.kt" to
                    "allowRemoteFetch = allowRemoteAvatarFetch",
            )
        expectations.forEach { (path, snippet) ->
            assertTrue("$path must contain $snippet", snippet in appModuleSource(path))
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun TestConversationTopBar(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        dmHint: Boolean,
    ) {
        ConversationTopBar(
            selectionMode = false,
            selectedCount = 0,
            onCloseSelection = {},
            searchOpen = false,
            searchQuery = "",
            onSearchQueryChange = {},
            onClearSearch = {},
            onCloseSearch = {},
            onSearchAction = {},
            searchFocusRequester = remember { FocusRequester() },
            appState = state,
            controller = controller,
            groupTitleCopy = testTitleCopy(),
            openedAsDmHint = dmHint,
            openDetailsDescription = "Details",
            onOpenDetails = {},
            onBack = {},
        )
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun ConversationAvatarSurfaces(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        Row {
            ConversationMessageSenderAvatarSlot(
                showSenderAvatar = true,
                sender = SENDER_HEX,
                controller = controller,
                appState = state,
                enabled = true,
                alignToBubbleBottom = false,
                rowOwnsSemantics = false,
                onClick = {},
            )
        }
        rememberDurableAvatar(
            appState = state,
            asset = missingDurableAvatar(),
            accountRef = ACCOUNT,
            acquireMissing = !controller.automaticMediaBlockedFor(SENDER_HEX),
        )
        ConversationSharedUserCard(
            user = SharedUser(npub = SENDER_HEX, name = "Mallory"),
            messageSenderPubkeyHex = SENDER_HEX,
            controller = controller,
            appState = state,
            showViewAction = true,
        )
        AgentOperationTimelineRow(timelineMessage(SENDER_HEX), sampleOperation(), controller, state)
        AgentItemTimelineRow(
            agentItem = sampleAgentItem(),
            controller = controller,
            appState = state,
            context = AgentItemRowContext(showSenderName = true, readOnly = true, showSenderAvatar = true),
        )
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun PreviewProbe(
        state: WhiteNoiseAppState,
        messageId: String,
        document: dev.ipf.marmotkit.MarkdownDocumentFfi,
        controller: ConversationController,
        sender: String,
    ) {
        PublicJpegMessagePreviews(
            appState = state,
            accountRef = ACCOUNT,
            messageId = messageId,
            document = document,
            controller = controller,
            senderPubkeyHex = sender,
        )
    }

    private fun assertBlockedForegroundPolicies(
        groupController: ConversationController,
        blockedDmController: ConversationController,
    ) {
        assertTrue(groupController.automaticAttachmentDownloadsPaused(SENDER_HEX))
        assertFalse(groupController.automaticAttachmentDownloadsPaused(SECOND_MEMBER_HEX))
        assertTrue(blockedDmController.automaticAttachmentDownloadsPaused(SECOND_MEMBER_HEX))
        assertFalse(remoteGiphyNetworkAllowed(groupController, manualRequest = false, senderPubkeyHex = SENDER_HEX))
        assertTrue(remoteGiphyNetworkAllowed(groupController, manualRequest = true, senderPubkeyHex = SENDER_HEX))
        assertTrue(
            remoteGiphyNetworkAllowed(groupController, manualRequest = false, senderPubkeyHex = SECOND_MEMBER_HEX),
        )
        assertFalse(
            remoteGiphyNetworkAllowed(blockedDmController, manualRequest = false, senderPubkeyHex = SECOND_MEMBER_HEX),
        )
    }

    private suspend fun assertBlockedAttachmentDownloadDeferred(
        groupController: ConversationController,
        fixture: MediaDownloadIntegrationFixture,
    ) {
        try {
            groupController
                .downloadAttachmentSource(
                    messageIdHex = "blocked-msg",
                    attachmentIndex = 0,
                    reference = reference(0),
                    priority = AttachmentDownloadPriority.Automatic,
                    senderPubkeyHex = SENDER_HEX,
                ).use { }
            fail("expected blocked-sender automatic downloadAttachmentSource to fail closed")
        } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
            assertEquals(AutomaticAttachmentHold.BlockedSender, deferred.hold)
        }
        val blocks = groupController.appState.runtimeMirrors.blocks
        blocks.markUnavailable()
        try {
            groupController
                .downloadAttachmentSource(
                    messageIdHex = "unavailable-block-msg",
                    attachmentIndex = 0,
                    reference = reference(0),
                    priority = AttachmentDownloadPriority.Automatic,
                    senderPubkeyHex = SECOND_MEMBER_HEX,
                ).use { }
            fail("expected unavailable block state to defer with BlockStateUnavailable")
        } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, deferred.hold)
        }
        installBlockedSender(groupController.appState, revision = 2uL)
        assertEquals(0, fixture.automaticDemands.get())
    }

    private fun blockedAndPendingGroupControllers(state: WhiteNoiseAppState): List<ConversationController> =
        listOf(
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = true, name = "Pending Group"),
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            ),
            unresolvedInviteController(state),
            acceptedGroupController(state),
        )

    private fun unresolvedInviteController(state: WhiteNoiseAppState): ConversationController =
        track(
            ConversationController(
                appState = state,
                initialGroup = group(pending = true, name = "Unresolved Group"),
                initialInviteConfirmationUnresolved = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ),
        )

    private fun acceptedGroupController(state: WhiteNoiseAppState): ConversationController =
        track(
            ConversationController(
                appState = state,
                initialGroup = group(pending = false, name = "Team"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ),
        )

    private fun blockedDmController(state: WhiteNoiseAppState): ConversationController =
        track(
            ConversationController(
                appState = state,
                initialGroup = group(pending = false, name = ""),
                initialIsDm = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            ),
        )

    private fun fixtureWithProfiles(): MediaDownloadIntegrationFixture {
        activeFixture?.close()
        val fixture = ZeroFetchGuardFixtures.newFixture()
        activeFixture = fixture
        runBlocking { fixture.state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        AvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        return fixture
    }

    private fun track(controller: ConversationController): ConversationController {
        trackedControllers += controller
        return controller
    }

    private fun settleComposeEffects() {
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitAvatarUrl(url: String) = awaitComposeCondition { url in fetchedAvatarUrls }

    private fun awaitComposeCondition(predicate: () -> Boolean) {
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            predicate()
        }
    }
}
