package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.AgentOperationPresentation
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.state.AttachmentAutomaticPolicyDeferredException
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemRowContext
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.conversation.media.remoteGiphyNetworkAllowed
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.PublicJpegMessagePreviews
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.enabledForMessage
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.ui.conversation.reactions.conversationReactionArtwork
import dev.ipf.whitenoise.android.ui.conversation.share.ConversationSharedUserCard
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerMessageContent
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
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
        val group =
            group(pending = true, avatarUrl = GROUP_AVATAR_URL, name = "Unresolved Group")
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group,
                    initialInviteConfirmationUnresolved = true,
                ),
            )
        assertFalse(controller.group.pendingConfirmation)
        assertTrue(controller.inviteConfirmationUnresolved)
        assertTrue(controller.headerRemoteAvatarFetchBlocked())
        assertNull(controller.avatarUrl)

        composeRule.setContent {
            WhiteNoiseTheme {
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
                    openedAsDmHint = false,
                    openDetailsDescription = "Details",
                    onOpenDetails = {},
                    onBack = {},
                )
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle {
            controller.inviteConfirmationUnresolved = false
            controller.group = group.copy(pendingConfirmation = false)
        }
        awaitAvatarUrl(GROUP_AVATAR_URL)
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

        val pendingController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = true, name = "Pending Group"),
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        val unresolvedController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = true, name = "Unresolved Group"),
                    initialInviteConfirmationUnresolved = true,
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        val blockedController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "Accepted Group"),
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )

        val controllers = listOf(pendingController, unresolvedController, blockedController)
        val senderMessage = timelineMessage(sender = SENDER_HEX)
        val sharedUser = SharedUser(npub = SENDER_HEX, name = "Mallory")
        val operation =
            AgentOperationPresentation(
                eventType = "tool_call",
                name = "read_file",
                text = "read_file",
                preview = "preview",
                argumentsJson = "{}",
                status = "completed",
                ok = true,
                durationMs = 10L,
            )
        val agentItem =
            AgentItem(
                rowId = "agent-row-1",
                agentPubkeyHex = SENDER_HEX,
                version = 1,
                state = AgentItemState.Done,
                title = "Task",
                text = "Done",
                itemId = "agent-row-1",
                session = "s1",
                turn = null,
                body = AgentItemBody.Task("Inspect", "subagent"),
            )

        composeRule.setContent {
            WhiteNoiseTheme {
                controllers.forEach { controller ->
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
                        user = sharedUser,
                        messageSenderPubkeyHex = SENDER_HEX,
                        controller = controller,
                        appState = state,
                        showViewAction = true,
                    )
                    AgentOperationTimelineRow(
                        item = senderMessage,
                        operation = operation,
                        controller = controller,
                        appState = state,
                    )
                    AgentItemTimelineRow(
                        agentItem = agentItem,
                        controller = controller,
                        appState = state,
                        context = AgentItemRowContext(showSenderName = true, readOnly = true, showSenderAvatar = true),
                    )
                }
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
        val dmGroup = group(pending = false, name = "", avatarUrl = null)
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = dmGroup,
                    initialIsDm = true,
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX),
                ),
            )
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        assertTrue(controller.headerRemoteAvatarFetchBlocked())

        composeRule.setContent {
            WhiteNoiseTheme {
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
                    openedAsDmHint = true,
                    openDetailsDescription = "Details",
                    onOpenDetails = {},
                    onBack = {},
                )
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()))
        }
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
            val pendingController =
                track(ConversationController(appState = state, initialGroup = group(pending = true)))
            val unresolvedController =
                track(
                    ConversationController(
                        appState = state,
                        initialGroup = group(pending = true),
                        initialInviteConfirmationUnresolved = true,
                    ),
                )
            val acceptedGroupController =
                track(
                    ConversationController(
                        appState = state,
                        initialGroup = group(pending = false, name = "Team"),
                        initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                    ),
                )
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
            )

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
                assertNull(pendingResolver.enabledForMessage(acceptedGroupController, SENDER_HEX))
                assertNotNull(pendingResolver.enabledForMessage(acceptedGroupController, SECOND_MEMBER_HEX))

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
        val url = "https://images.example/${sha256Hex(TINY_JPEG)}.jpg"
        val document = jpegAutolinkDocument(url)

        val pendingController =
            track(ConversationController(appState = state, initialGroup = group(pending = true)))
        val unresolvedController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = true),
                    initialInviteConfirmationUnresolved = true,
                ),
            )
        val acceptedController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "Team"),
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        val startedLifecycle = StartedLifecycleOwner()

        val showUnblocked = androidx.compose.runtime.mutableStateOf(false)
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides startedLifecycle) {
                PublicJpegMessagePreviews(
                    state,
                    ACCOUNT,
                    "msg-pending",
                    document,
                    controller = pendingController,
                    senderPubkeyHex = SECOND_MEMBER_HEX,
                )
                PublicJpegMessagePreviews(
                    state,
                    ACCOUNT,
                    "msg-unresolved",
                    document,
                    controller = unresolvedController,
                    senderPubkeyHex = SECOND_MEMBER_HEX,
                )
                PublicJpegMessagePreviews(
                    state,
                    ACCOUNT,
                    "msg-blocked",
                    document,
                    controller = acceptedController,
                    senderPubkeyHex = SENDER_HEX,
                )
                if (showUnblocked.value) {
                    PublicJpegMessagePreviews(
                        state,
                        ACCOUNT,
                        "msg-unblocked",
                        document,
                        controller = acceptedController,
                        senderPubkeyHex = SECOND_MEMBER_HEX,
                    )
                }
            }
        }
        settleComposeEffects()
        assertEquals(0, fetchCount.get())

        composeRule.runOnIdle { showUnblocked.value = true }
        composeRule.waitUntil(timeoutMillis = 5_000L) { fetchCount.get() >= 1 }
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
            val groupController =
                track(
                    ConversationController(
                        appState = state,
                        initialGroup = group(pending = false, name = "Team"),
                        initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                    ),
                )
            val blockedDmController =
                track(
                    ConversationController(
                        appState = state,
                        initialGroup = group(pending = false, name = ""),
                        initialIsDm = true,
                        initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX),
                    ),
                )
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
            )

            assertTrue(groupController.automaticAttachmentDownloadsPaused(SENDER_HEX))
            assertFalse(groupController.automaticAttachmentDownloadsPaused(SECOND_MEMBER_HEX))
            assertTrue(blockedDmController.automaticAttachmentDownloadsPaused(SECOND_MEMBER_HEX))

            assertFalse(remoteGiphyNetworkAllowed(groupController, manualRequest = false, senderPubkeyHex = SENDER_HEX))
            assertTrue(remoteGiphyNetworkAllowed(groupController, manualRequest = true, senderPubkeyHex = SENDER_HEX))
            assertTrue(
                remoteGiphyNetworkAllowed(groupController, manualRequest = false, senderPubkeyHex = SECOND_MEMBER_HEX),
            )
            assertFalse(
                remoteGiphyNetworkAllowed(
                    blockedDmController,
                    manualRequest = false,
                    senderPubkeyHex = SECOND_MEMBER_HEX,
                ),
            )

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
            assertEquals(0, fixture.automaticDemands.get())

            // Reaction artwork from a blocked reactor must not fetch over the network even when allowNetwork=true.
            val reactionEntry =
                AttachmentEntryFfi(
                    messageIdHex = "react-1",
                    sourceMessageIdHex = "react-src-1",
                    sender = SENDER_HEX,
                    createdAt = 1uL,
                    recordedAt = 1uL,
                    attachmentIndex = 0u,
                    category = AttachmentCategoryFfi.IMAGE,
                    role = AttachmentRoleFfi.SHARED,
                    attachment = MediaAttachmentOutcomeFfi.Accepted(0u, reference(0)),
                )
            fixture.onReactionAttachment = { _, _, _ -> reactionEntry }
            val reactionSource = conversationReactionArtwork(state, groupController)
            assertNull(reactionSource.load("react-1", allowNetwork = true))
            assertEquals(0, fixture.automaticDemands.get())
            assertFalse(conversationReactionArtwork(state, blockedDmController).allowNetwork())
        }

    /** Stickers from a blocked sender or on a pending/unresolved invite never fetch automatically. */
    @Test
    fun stickerMessageContentBlocksAutomaticFetchForBlockedSenderAndPendingInvite() {
        val fixture = fixtureWithProfiles()
        val state = fixture.state
        setWifiNetwork(state)
        val groupController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "Team"),
                    initialMemberSnapshot = groupMembersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        val unresolvedController =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = true, name = "Unresolved"),
                    initialInviteConfirmationUnresolved = true,
                ),
            )
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        val stickerRef = StickerRefFfi("30031:$SENDER_HEX:pack", "wave", "ab".repeat(32))
        val stickerFetches = AtomicInteger(0)
        fixture.onFetchStickerAsset = { _, _ ->
            stickerFetches.incrementAndGet()
            error("blocked-sender or unresolved-invite sticker must not fetch automatically")
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                StickerMessageContent(
                    ref = stickerRef,
                    mine = false,
                    controller = groupController,
                    appState = state,
                    senderPubkeyHex = SENDER_HEX,
                )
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

    /** Verifies conversation avatar, event-card, preview, and media surfaces remain wired to the shared guards. */
    @Test
    fun conversationSurfacesStayWiredToZeroFetchGuards() {
        val durableAvatarPath = "src/main/java/dev/ipf/whitenoise/android/ui/common/DurableAvatar.kt"
        val topBarPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationTopBar.kt"
        val reactionChromePath =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageReactionChrome.kt"
        val agentOpPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/AgentOperationRow.kt"
        val agentItemPath =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentItemTimelineRow.kt"
        val bubbleBlocksPath =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/BubbleContentBlocks.kt"
        val nativeCardPath =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NativePublicEventCard.kt"
        assertTrue(
            "DurableAvatar.kt must accept acquireMissing",
            "acquireMissing: Boolean = true" in appModuleSource(durableAvatarPath),
        )
        assertTrue(
            "ConversationTopBar.kt must pass allowRemoteFetch to GroupAvatar",
            "allowRemoteFetch = allowHeaderRemoteAvatarFetch" in appModuleSource(topBarPath),
        )
        assertTrue(
            "MessageReactionChrome.kt must pass acquireMissing to rememberDurableAvatar",
            "acquireMissing = allowRemoteFetch" in appModuleSource(reactionChromePath),
        )
        assertTrue(
            "AgentOperationRow.kt must gate Avatar remote fetches",
            "allowRemoteFetch = sender.allowRemoteFetch" in appModuleSource(agentOpPath),
        )
        assertTrue(
            "AgentItemTimelineRow.kt must gate Avatar remote fetches",
            "allowRemoteFetch = allowRemoteFetch" in appModuleSource(agentItemPath),
        )
        assertTrue(
            "BubbleContentBlocks.kt must gate eventCardResolver per message",
            "eventCardResolver.enabledForMessage(controller, record.sender)" in appModuleSource(bubbleBlocksPath),
        )
        assertTrue(
            "NativePublicEventCard.kt must wire allowAutomaticNetwork on NostrEventCardResolver",
            "allowAutomaticNetwork = { !controller.automaticMediaBlockedFor() }" in appModuleSource(nativeCardPath),
        )
    }

    private fun fixtureWithProfiles(): MediaDownloadIntegrationFixture {
        activeFixture?.close()
        val fixture =
            MediaDownloadIntegrationFixture(
                accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)),
                accountIdHexResolver = { candidate ->
                    candidate.takeIf { it == SENDER_HEX || it == SECOND_MEMBER_HEX }
                },
                profileReader = { accountIdHex ->
                    if (accountIdHex.equals(SENDER_HEX, ignoreCase = true)) {
                        UserProfileMetadataFfi(
                            name = "mallory",
                            displayName = "Mallory",
                            about = null,
                            picture = SENDER_PICTURE_URL,
                            nip05 = null,
                            lud16 = null,
                        )
                    } else {
                        null
                    }
                },
                profileDisplayNameReader = { accountIdHex ->
                    if (accountIdHex.equals(SENDER_HEX, ignoreCase = true)) "Mallory" else null
                },
                profileRefreshRequest = {},
            )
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

    private fun group(
        pending: Boolean,
        name: String = "Test Group",
        avatarUrl: String? = null,
    ): AppGroupRecordFfi =
        ShotsFixtures
            .group(
                groupIdHex = GROUP_ID,
                name = name,
                admins = emptyList(),
                nostrGroupIdHex = "22".repeat(32),
            ).copy(
                avatarUrl = avatarUrl,
                pendingConfirmation = pending,
            )

    private fun groupMembersSnapshot(vararg peers: String): GroupMemberSnapshot =
        GroupMemberSnapshot(
            members =
                buildList {
                    add(AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT, local = true))
                    peers.forEach { add(AppGroupMemberRecordFfi(memberIdHex = it, account = null, local = false)) }
                },
        )

    private fun timelineMessage(sender: String): TimelineMessage =
        TimelineMessage(
            id = "msg:msg-1",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = "msg-1",
                    direction = "received",
                    groupIdHex = GROUP_ID,
                    sender = sender,
                    plaintext = "hello",
                    contentTokens =
                        MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = 1uL,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = MessageStatus.Received,
        )

    private fun sampleNostrEvent(): NostrEvent =
        NostrEvent(
            id = "e".repeat(64),
            pubkey = SENDER_HEX,
            createdAt = 1_700_000_000L,
            kind = 1,
            tags = emptyList(),
            content = "Public note",
            sig = "0".repeat(128),
        )

    private fun jpegAutolinkDocument(url: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            listOf(
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        MarkdownInlineFfi.Autolink(
                            url,
                            MarkdownAutolinkKindFfi.URI,
                            MarkdownLinkDestinationKindFfi.WEB,
                        ),
                    ),
                ),
            ),
            false,
            byteArrayOf(0),
        )

    private fun setWifiNetwork(state: WhiteNoiseAppState) {
        state.network.hasActiveNetworkSnapshot = true
        state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        state.network.validatedInternetNetworks.update(1L, available = true)
    }

    private fun missingDurableAvatar(): AvatarAssetFfi =
        AvatarAssetFfi(
            target = "profile:$SENDER_HEX",
            reference = null,
            availability = AvatarAvailabilityFfi.MISSING,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = 0uL,
        )

    private fun testTitleCopy(): GroupTitleCopy =
        GroupTitleCopy(
            inviteFromFormat = "Invite from %1\$s",
            groupOfPeopleFormat = "%1\$d people",
            unknownTitle = "Chat",
        )

    private fun settleComposeEffects() {
        composeRule.waitForIdle()
        runBlocking { delay(200L) }
        composeRule.waitForIdle()
    }

    private fun awaitAvatarUrl(url: String) {
        composeRule.waitUntil(timeoutMillis = 5_000L) { url in fetchedAvatarUrls }
    }

    private class StartedLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }

    private companion object {
        val ACCOUNT_ID = "aa".repeat(32)
        val GROUP_ID = "11".repeat(32)
        val SENDER_HEX = "bb".repeat(32)
        val SECOND_MEMBER_HEX = "cc".repeat(32)
        const val GROUP_AVATAR_URL = "https://cdn.example.invalid/unresolved-group.png"
        const val SENDER_PICTURE_URL = "https://cdn.example.invalid/mallory-avatar.png"

        val TINY_PNG: ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.BLUE)
                        compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }.toByteArray()

        val TINY_JPEG: ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.RED)
                        compress(Bitmap.CompressFormat.JPEG, 80, out)
                    }
                }.toByteArray()

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
