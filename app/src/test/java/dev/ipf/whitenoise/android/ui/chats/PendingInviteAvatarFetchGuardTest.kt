package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.attachChatListKnowing
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.preWarmNotificationAvatars
import dev.ipf.whitenoise.android.state.warmVisibleChatListMedia
import dev.ipf.whitenoise.android.ui.common.GroupAvatar
import dev.ipf.whitenoise.android.ui.common.allowedGroupAvatarFallback
import dev.ipf.whitenoise.android.ui.conversation.ConversationInvitePreview
import dev.ipf.whitenoise.android.ui.conversation.INVITE_CONTEXT_HEADER_TAG
import dev.ipf.whitenoise.android.ui.profile.PROFILE_SHEET_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies pending invites and chats the user left, declined invites included, never trigger speculative remote
 * HTTP(S) avatar pre-warming or Compose avatar fetches for a person's profile URLs or legacy group URLs, also in a
 * profile opened from such a chat, while joined chats continue fetching normally. [PendingInviteProfilePathsTest]
 * opens an inviter's profile every other way, and [LeftChatPicturesTest] and [LeftChatProfilePicturesTest] draw every
 * place of a chat that was left.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PendingInviteAvatarFetchGuardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedUrls = CopyOnWriteArrayList<String>()
    private val chatLists = mutableListOf<ChatsController>()

    /** Clears process-wide avatar caches and installs a recording fetcher before every test. */
    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            TINY_PNG
        }
    }

    /** Restores process-wide avatar caches and fetcher after every test. */
    @After
    fun tearDown() {
        chatLists.forEach(ChatsController::onCleared)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
    }

    /** Pending invites and left chats skip all remote HTTP(S) pre-warming in [preWarmNotificationAvatars]. */
    @Test
    fun preWarmNotificationAvatarsSkipsPendingInviteAndLeftChat() =
        runBlocking {
            val state = warmedAppStateWithInviterProfile()
            val controller = attachedChatList(state)
            try {
                val pendingItem =
                    chatItem(
                        pendingConfirmation = true,
                        groupAvatarUrl = GROUP_AVATAR_URL,
                        otherMemberAccount = INVITER_HEX,
                        latestSender = INVITER_HEX,
                    )
                controller.preWarmNotificationAvatars(pendingItem)
                controller.preWarmNotificationAvatars(pendingItem.left())
                delay(150L)
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** Accepted chats still pre-warm remote HTTP(S) avatars in [preWarmNotificationAvatars]. */
    @Test
    fun preWarmNotificationAvatarsWarmsAcceptedChat() =
        runBlocking {
            val state = warmedAppStateWithInviterProfile()
            val controller = attachedChatList(state)
            try {
                val acceptedItem =
                    chatItem(
                        pendingConfirmation = false,
                        groupAvatarUrl = GROUP_AVATAR_URL,
                        otherMemberAccount = INVITER_HEX,
                    )
                controller.preWarmNotificationAvatars(acceptedItem)
                assertTrue(
                    "expected pre-warm to fetch group avatar URL; got $fetchedUrls",
                    awaitUrl(GROUP_AVATAR_URL),
                )
            } finally {
                controller.onCleared()
            }
        }

    /**
     * Unresolved confirmation, blocked DM peers, unavailable block state, and blocked latest senders never
     * initiate speculative pre-warming.
     */
    @Test
    fun preWarmNotificationAvatarsSkipsUnresolvedBlockedAndUnavailableStates() =
        runBlocking {
            val state = warmedAppStateWithInviterProfile()
            val controller = attachedChatList(state)
            try {
                controller.preWarmNotificationAvatars(
                    chatItem(
                        pendingConfirmation = false,
                        inviteConfirmationUnresolved = true,
                        groupAvatarUrl = GROUP_AVATAR_URL,
                        otherMemberAccount = INVITER_HEX,
                        latestSender = INVITER_HEX,
                    ),
                )
                state.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(INVITER_HEX, false, 1L))),
                )
                controller.preWarmNotificationAvatars(
                    chatItem(false, "", GROUP_AVATAR_URL, INVITER_HEX, memberCount = 2, latestSender = INVITER_HEX),
                )
                controller.preWarmNotificationAvatars(
                    chatItem(false, "Team", null, memberCount = 3, latestSender = INVITER_HEX),
                )
                state.runtimeMirrors.blocks.markUnavailable()
                controller.preWarmNotificationAvatars(
                    chatItem(false, "", GROUP_AVATAR_URL, UNBLOCKED_HEX, memberCount = 2, latestSender = UNBLOCKED_HEX),
                )
                delay(150L)
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** A historical sender is not a reason to fetch a picture, even when the group icon needs warming. */
    @Test
    fun chatListWarmsGroupIconWithoutFetchingHistoricalSender() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        val row = chatItem(false, "Team", GROUP_AVATAR_URL, memberCount = 3, latestSender = INVITER_HEX)
        val controller = attachedChatList(state, row.group)
        chatLists += controller
        val retained =
            AvatarAssetFfi(
                target = "group:$GROUP_ID",
                reference = "stored-icon",
                availability = AvatarAvailabilityFfi.READY,
                acquisition = AvatarAcquisitionStateFfi.IDLE,
                contentRevision = 1uL,
                byteCount = 64uL,
            )
        controller.warmVisibleChatListMedia(listOf(row.copy(selectedAvatarAsset = retained)), avatarWarmLimit = 1)
        settleComposeEffects()
        assertTrue(fetchedUrls.isEmpty())

        controller.warmVisibleChatListMedia(listOf(row), avatarWarmLimit = 1)
        settleComposeEffects()
        assertEquals(listOf(GROUP_AVATAR_URL), fetchedUrls.toList())
    }

    /** Deferred pre-warming rechecks live block state before fetching when a profile URL lands later. */
    @Test
    fun deferredPreWarmSkipsWhenSenderBecomesBlockedBeforeProfileLands() =
        runBlocking {
            val releaseProfile = CompletableDeferred<Unit>()
            val state = appStateWithUnwarmedInviterProfile(gate = releaseProfile)
            val controller = attachedChatList(state)
            try {
                state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()))
                controller.preWarmNotificationAvatars(
                    chatItem(
                        pendingConfirmation = false,
                        groupName = "",
                        groupAvatarUrl = null,
                        otherMemberAccount = INVITER_HEX,
                        memberCount = 2,
                        latestSender = INVITER_HEX,
                    ),
                )
                assertNull(state.avatarUrl(INVITER_HEX))
                state.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(2uL, listOf(BlockedUserFfi(INVITER_HEX, false, 1L))),
                )
                releaseProfile.complete(Unit)
                state.warmProfilePresentationsBlocking(listOf(INVITER_HEX))
                assertEquals(INVITER_PICTURE_URL, state.avatarUrl(INVITER_HEX))
                delay(150L)
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                releaseProfile.complete(Unit)
                controller.onCleared()
            }
        }

    /**
     * An optimistic in-flight or awaiting-authority Join projects `pendingConfirmation = false` into the chat list
     * before native confirmation settles; both [preWarmNotificationAvatars] and [ChatListItemAvatar] withhold remote
     * fetches until positive confirmation lands, and resume fetching once confirmed.
     */
    @Test
    fun optimisticAndAwaitingAuthorityJoinWithholdChatListFetchesUntilConfirmed() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        val chatsController = attachedChatList(state, chatItem(pendingConfirmation = true).group)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<AppGroupRecordFfi>()
        val conversationController = gatedInviteConversationController(state, started, release)
        val acceptScope = CoroutineScope(Dispatchers.Main.immediate + Job())
        try {
            val acceptJob = acceptScope.launch { conversationController.acceptInvite(notify = false) }
            assertTrue(started.isCompleted)
            val optimisticItem = optimisticJoinChatItem()
            chatsController.preWarmNotificationAvatars(optimisticItem)
            composeRule.setContent {
                ChatListItemAvatar(optimisticItem, state, ACCOUNT_REF, title = "Invited Group", size = 48.dp)
            }
            settleComposeEffects()
            assertEquals(emptyList<String>(), fetchedUrls.toList())

            // Transition to awaiting-authority via GroupInviteNotPending: fetches must stay withheld.
            release.completeExceptionally(MarmotKitException.GroupInviteNotPending())
            settleComposeEffects()
            assertTrue(acceptJob.isCompleted)
            chatsController.preWarmNotificationAvatars(optimisticItem)
            settleComposeEffects()
            assertEquals(emptyList<String>(), fetchedUrls.toList())

            // Positive confirmation settles the Join: row rendering and prewarming both resume.
            composeRule.runOnIdle {
                state.attachedChatList.applyLocalGroupUpdate(
                    optimisticItem.group,
                    ACCOUNT_REF,
                    unconfirmedInviteJoin = false,
                )
            }
            awaitComposeUrl(GROUP_AVATAR_URL)

            AvatarImageLoader.clear()
            fetchedUrls.clear()
            chatsController.preWarmNotificationAvatars(optimisticItem)
            assertTrue(
                "expected pre-warm to fetch group avatar URL after confirmation; got $fetchedUrls",
                runBlocking { awaitUrl(GROUP_AVATAR_URL) },
            )
        } finally {
            release.cancel()
            acceptScope.cancel()
            conversationController.onCleared()
            state.attachChatsController(null)
            chatsController.onCleared()
        }
    }

    /**
     * The attached chat list of the account, where MDK reported [group]. It is a joined chat, so in a test that expects
     * no request the drawn row or group withholds the picture, and not a chat that nobody knows.
     */
    private fun attachedChatList(
        state: WhiteNoiseAppState,
        group: AppGroupRecordFfi = chatItem(pendingConfirmation = false).group,
    ): ChatsController = state.attachChatListKnowing(group)

    /** The page of the invitation, whose Join reports [started] and then waits for [release]. */
    private fun gatedInviteConversationController(
        state: WhiteNoiseAppState,
        started: CompletableDeferred<Unit>,
        release: CompletableDeferred<AppGroupRecordFfi>,
    ): ConversationController =
        ConversationController(
            appState = state,
            initialGroup =
                ShotsFixtures
                    .group(GROUP_ID, name = "Invited Group", admins = emptyList(), nostrGroupIdHex = "22".repeat(32))
                    .copy(avatarUrl = GROUP_AVATAR_URL, pendingConfirmation = true, viaWelcomeMessageIdHex = "w-1"),
            accountRefOverride = ACCOUNT_REF,
            startOnConstruction = false,
            groupRosterReader = { _, _ -> throw java.io.IOException("awaiting authority") },
            inviteAcceptor = { _, _ ->
                started.complete(Unit)
                release.await()
            },
        )

    /** The same chat after the user left it. */
    private fun ChatListItem.left(): ChatListItem =
        copy(
            group = group.copy(pendingConfirmation = false, selfMembership = SelfMembershipFfi.LEFT),
        )

    private fun optimisticJoinChatItem(): ChatListItem =
        chatItem(
            pendingConfirmation = false,
            groupAvatarUrl = GROUP_AVATAR_URL,
            otherMemberAccount = INVITER_HEX,
            latestSender = INVITER_HEX,
        )

    /** Rows of pending invites and left chats in [ChatListItemAvatar] never fetch person or legacy group URLs. */
    @Test
    fun chatListItemAvatarSkipsRemoteFetchForPendingInviteAndLeftChat() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val pendingDmInvite =
            chatItem(
                pendingConfirmation = true,
                groupName = "",
                groupAvatarUrl = GROUP_AVATAR_URL,
                otherMemberAccount = INVITER_HEX,
                memberCount = 2,
                selectedAvatarAsset = missingDurableAvatar(),
            )
        val leftWithoutAsset = pendingDmInvite.left().copy(selectedAvatarAsset = null)
        composeRule.setContent {
            Column {
                listOf(pendingDmInvite, pendingDmInvite.left(), leftWithoutAsset).forEach { item ->
                    ChatListItemAvatar(item, state, ACCOUNT_REF, title = "Alice", size = 48.dp)
                }
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedUrls.toList())
    }

    /** Accepted DM rows in [ChatListItemAvatar] still fetch the peer's profile picture URL normally. */
    @Test
    fun chatListItemAvatarFetchesPeerPictureForAcceptedDm() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val acceptedDm =
            chatItem(
                pendingConfirmation = false,
                groupName = "",
                groupAvatarUrl = null,
                otherMemberAccount = INVITER_HEX,
                memberCount = 2,
            )
        composeRule.setContent {
            ChatListItemAvatar(
                item = acceptedDm,
                appState = state,
                accountRef = ACCOUNT_REF,
                title = "Alice",
                size = 48.dp,
            )
        }
        awaitComposeUrl(INVITER_PICTURE_URL)
    }

    /** [GroupAvatar] never fetches legacy group URLs or remote fallback URLs while pending confirmation. */
    @Test
    fun groupAvatarSkipsRemoteFetchWhenPendingConfirmation() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val pendingGroup =
            ShotsFixtures
                .group(
                    groupIdHex = GROUP_ID,
                    name = "Invited Group",
                    admins = emptyList(),
                    nostrGroupIdHex = "22".repeat(32),
                ).copy(
                    avatarUrl = GROUP_AVATAR_URL,
                    pendingConfirmation = true,
                )
        composeRule.setContent {
            GroupAvatar(
                appState = state,
                group = pendingGroup,
                title = "Invited Group",
                seed = GROUP_ID,
                size = 48.dp,
                fallbackPictureUrl = INVITER_PICTURE_URL,
                accountRef = ACCOUNT_REF,
            )
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedUrls.toList())
    }

    /** [GroupAvatar] fetches legacy group URLs normally once the group is accepted. */
    @Test
    fun groupAvatarFetchesLegacyUrlWhenAccepted() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val acceptedGroup =
            ShotsFixtures
                .group(
                    groupIdHex = GROUP_ID,
                    name = "Accepted Group",
                    admins = emptyList(),
                    nostrGroupIdHex = "22".repeat(32),
                ).copy(
                    avatarUrl = GROUP_AVATAR_URL,
                    pendingConfirmation = false,
                )
        composeRule.setContent {
            GroupAvatar(
                appState = state,
                group = acceptedGroup,
                title = "Accepted Group",
                seed = GROUP_ID,
                size = 48.dp,
                accountRef = ACCOUNT_REF,
            )
        }
        awaitComposeUrl(GROUP_AVATAR_URL)
    }

    /**
     * A pending group given an owned private-contact handle whose local file is missing strips the embedded
     * HTTPS fallback URL and renders the local monogram with zero network fetches.
     */
    @Test
    fun groupAvatarStripsPrivateHandleRemoteFallbackWhenPendingConfirmation() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val (handle, root) = missingPrivateContactHandle(INVITER_PICTURE_URL)
        try {
            val pendingGroup =
                ShotsFixtures
                    .group(
                        groupIdHex = GROUP_ID,
                        name = "",
                        admins = emptyList(),
                        nostrGroupIdHex = "22".repeat(32),
                    ).copy(
                        avatarUrl = null,
                        pendingConfirmation = true,
                    )
            val filtered = allowedGroupAvatarFallback(state, pendingGroup, ACCOUNT_REF, handle)
            assertNotNull(filtered)
            composeRule.setContent {
                GroupAvatar(
                    appState = state,
                    group = pendingGroup,
                    title = "Alice",
                    seed = GROUP_ID,
                    size = 48.dp,
                    fallbackPictureUrl = handle,
                    accountRef = ACCOUNT_REF,
                )
            }
            settleComposeEffects()
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Once accepted, an owned private-contact handle whose local file is missing still falls back to its
     * embedded HTTPS published profile picture URL.
     */
    @Test
    fun groupAvatarUsesPrivateHandleRemoteFallbackWhenAccepted() {
        val state = runBlocking { warmedAppStateWithInviterProfile() }
        chatLists += attachedChatList(state)
        val (handle, root) = missingPrivateContactHandle(INVITER_PICTURE_URL)
        try {
            val acceptedGroup =
                ShotsFixtures
                    .group(
                        groupIdHex = GROUP_ID,
                        name = "",
                        admins = emptyList(),
                        nostrGroupIdHex = "22".repeat(32),
                    ).copy(
                        avatarUrl = null,
                        pendingConfirmation = false,
                    )
            composeRule.setContent {
                GroupAvatar(
                    appState = state,
                    group = acceptedGroup,
                    title = "Alice",
                    seed = GROUP_ID,
                    size = 48.dp,
                    fallbackPictureUrl = handle,
                    accountRef = ACCOUNT_REF,
                )
            }
            awaitComposeUrl(INVITER_PICTURE_URL)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun missingPrivateContactHandle(publishedFallbackUrl: String): Pair<String, java.io.File> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory("pending-invite-private-avatar").toFile()
        val prefs = context.getSharedPreferences("pending-invite-private-avatar-prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = ContactPictureStore(prefs, root)
        PrivateContactAvatarLoader.attach(store) { ACCOUNT_REF }
        store.save(
            ACCOUNT_REF,
            INVITER_HEX,
            "",
            "",
            ContactPictureChange.Replace(contactPicturePng(Color.BLUE)),
        ) { true }
        val reference = checkNotNull(store.reference(ACCOUNT_REF, INVITER_HEX))
        val file = root.resolve(reference.owner).resolve(reference.fileName)
        assertTrue("expected stored private picture file to be deleted", file.delete())
        AvatarImageLoader.clearStoredAvatars()
        return PrivateContactAvatarLoader.source(reference, publishedFallbackUrl) to root
    }

    /** Waits until every request that the screen can lead to was made or turned down. */
    private fun settleComposeEffects() = composeRule.awaitPictureWork()

    private fun awaitComposeUrl(url: String) {
        composeRule.waitUntil(timeoutMillis = 3_000L) { url in fetchedUrls }
    }

    private suspend fun awaitUrl(url: String): Boolean =
        withTimeoutOrNull(3_000L) {
            while (url !in fetchedUrls) delay(10L)
            true
        } == true

    /** An accepted DM whose block list has not bound yet fails closed on remote avatar fetches until loaded. */
    @Test
    fun unboundBlockListMirrorSuppressesRemoteAvatarFetchUntilSnapshotLoads() {
        val state =
            runBlocking {
                val created = appStateWithUnwarmedInviterProfile(seedEmptyBlockList = false)
                created.warmProfilePresentationsBlocking(listOf(INVITER_HEX))
                AvatarImageLoader.clear()
                fetchedUrls.clear()
                created
            }
        chatLists += attachedChatList(state)
        val acceptedDm =
            chatItem(
                pendingConfirmation = false,
                groupName = "",
                groupAvatarUrl = null,
                otherMemberAccount = INVITER_HEX,
                memberCount = 2,
            )
        composeRule.setContent {
            ChatListItemAvatar(
                item = acceptedDm,
                appState = state,
                accountRef = ACCOUNT_REF,
                title = "Alice",
                size = 48.dp,
            )
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedUrls.toList())

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), accountRef = ACCOUNT_REF)
        }
        awaitComposeUrl(INVITER_PICTURE_URL)
    }

    /** The inviter's profile, opened from an unanswered invitation, requests no image until the user accepts. */
    @Test
    fun inviterProfileRequestsNoImageBeforeTheInviteIsAccepted() {
        val fixture = InvitedProfileFixture()
        val conversation = fixture.conversation()
        try {
            composeRule.setContent {
                fixture.Shell(conversation) { ConversationInvitePreview(fixture.state, conversation) }
            }
            composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
            composeRule.onNodeWithTag(PROFILE_SHEET_CONTENT_TAG).assertExists()
            settleComposeEffects()
            assertEquals(emptyList<String>(), fixture.requests.toList())

            composeRule.runOnIdle { conversation.applyGroupState(fixture.accepted()) }
            val images = setOf(InvitedProfileFixture.PICTURE_URL, InvitedProfileFixture.BANNER_URL)
            repeat(20) { if (fixture.requests.toSet() != images) settleComposeEffects() }
            assertEquals(images, fixture.requests.toSet())
        } finally {
            conversation.onCleared()
            fixture.close()
        }
    }

    /**
     * Populates the inviter's profile presentation in [WhiteNoiseAppState] so `appState.avatarUrl(INVITER_HEX)`
     * resolves synchronously, then clears any pre-warm traffic caused by seeding.
     */
    private fun appStateWithUnwarmedInviterProfile(
        gate: CompletableDeferred<Unit>? = null,
        seedEmptyBlockList: Boolean = true,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { accountIdHex ->
                gate?.await()
                if (accountIdHex.equals(INVITER_HEX, ignoreCase = true)) {
                    UserProfileMetadataFfi(
                        name = "alice",
                        displayName = "Alice",
                        about = null,
                        picture = INVITER_PICTURE_URL,
                        nip05 = null,
                        lud16 = null,
                    )
                } else {
                    null
                }
            },
            profileDisplayNameReader = { "Alice" },
            profileRefreshRequest = {},
        ).also { state ->
            if (seedEmptyBlockList) {
                state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
            }
        }

    private suspend fun warmedAppStateWithInviterProfile(): WhiteNoiseAppState {
        val state = appStateWithUnwarmedInviterProfile()
        state.warmProfilePresentationsBlocking(listOf(INVITER_HEX))
        AvatarImageLoader.clear()
        fetchedUrls.clear()
        return state
    }

    private fun chatItem(
        pendingConfirmation: Boolean,
        groupName: String = "Invited Group",
        groupAvatarUrl: String? = null,
        otherMemberAccount: String? = null,
        memberCount: Int = 3,
        selectedAvatarAsset: AvatarAssetFfi? = null,
        inviteConfirmationUnresolved: Boolean = false,
        latestSender: String? = null,
    ): ChatListItem =
        ChatListItem(
            group =
                ShotsFixtures
                    .group(
                        groupIdHex = GROUP_ID,
                        name = groupName,
                        admins = emptyList(),
                        nostrGroupIdHex = "22".repeat(32),
                    ).copy(
                        avatarUrl = groupAvatarUrl,
                        pendingConfirmation = pendingConfirmation,
                    ),
            latest =
                latestSender?.let { sender ->
                    AppMessageRecordFfi(
                        invalidated = false,
                        messageIdHex = "msg-latest",
                        direction = "received",
                        groupIdHex = GROUP_ID,
                        sender = sender,
                        plaintext = "hi",
                        contentTokens = EMPTY_MARKDOWN_DOCUMENT,
                        kind = 9uL,
                        tags = emptyList(),
                        sourceEpoch = 1uL,
                        retentionSeconds = null,
                        retentionExpiresAt = null,
                        recordedAt = 1uL,
                        receivedAt = 1uL,
                        sticker = null,
                    )
                },
            otherMemberAccount = otherMemberAccount,
            memberCount = memberCount,
            memberSnapshot = null,
            inviteConfirmationUnresolved = inviteConfirmationUnresolved,
            selectedAvatarAsset = selectedAvatarAsset,
        )

    private fun missingDurableAvatar() =
        AvatarAssetFfi(
            target = "profile:$INVITER_HEX",
            reference = null,
            availability = AvatarAvailabilityFfi.MISSING,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = 0uL,
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val ACCOUNT_ID = "aa".repeat(32)
        val INVITER_HEX = "bb".repeat(32)
        val UNBLOCKED_HEX = "cc".repeat(32)
        val GROUP_ID = "44".repeat(32)
        const val GROUP_AVATAR_URL = "https://profiles.example/pending-group.png"
        const val INVITER_PICTURE_URL = "https://profiles.example/inviter-alice.png"
        val TINY_PNG: ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.BLUE)
                        compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }.toByteArray()
    }
}
