package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachChatListKnowing
import dev.ipf.whitenoise.android.state.foldDeparture
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar
import dev.ipf.whitenoise.android.ui.conversation.ConversationTopBar
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.testTitleCopy
import dev.ipf.whitenoise.android.ui.group.GroupDetailsHeader
import dev.ipf.whitenoise.android.ui.profile.PersonProfileOwner
import dev.ipf.whitenoise.android.ui.profile.rememberOpenedProfileAvatar
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies #6567 across all three DM avatar surfaces: Chats ([ChatRowAvatar]), DM header
 * ([ConversationTopBar]), and View Chat Details ([rememberConversationGroupAvatar] / [GroupDetailsHeader]).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class OpenedPeerPictureSurfacesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedUrls = CopyOnWriteArrayList<String>()
    private val trackedControllers = mutableListOf<ConversationController>()
    private var chats: ChatsController? = null

    /** Release synthetic controllers, caches, and test fetch hooks. */
    @After
    fun tearDown() {
        trackedControllers.forEach { runCatching { it.onCleared() } }
        trackedControllers.clear()
        chats?.onCleared()
        chats = null
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** Opening the peer profile reveals HELD_FOR_POLICY, BLOCKED, and RETRY_SCHEDULED photos across all surfaces. */
    @Test
    fun openedProfilePictureAppearsOnChatListHeaderAndDetailsForHeldAndBlockedAcquisitions() {
        val state = viewerWithSyntheticProfile()
        val initialRow = directRow(missingAsset(AvatarAcquisitionStateFfi.BLOCKED))
        chats = state.attachChatListKnowing(initialRow.group)
        val rowState = mutableStateOf(initialRow)
        val controllerState = mutableStateOf(directController(state, missingAsset(AvatarAcquisitionStateFfi.BLOCKED)))
        val opened = mutableStateOf(false)
        val owner = PersonProfileOwner { true }

        composeRule.setContent {
            WhiteNoiseTheme {
                AllThreeSurfaces(state, rowState.value, controllerState.value)
                if (opened.value) rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
            }
        }
        composeRule.awaitPictureWork()
        assertFalse(draws(ROW_TAG, PHOTO_COLOR))
        assertFalse(draws(HEADER_TAG, PHOTO_COLOR))
        assertFalse(draws(DETAILS_TAG, PHOTO_COLOR))
        assertEquals(emptyList<String>(), fetchedUrls.toList())

        composeRule.runOnIdle { opened.value = true }
        awaitOpenedProfile(state)

        listOf(
            AvatarAcquisitionStateFfi.BLOCKED,
            AvatarAcquisitionStateFfi.HELD_FOR_POLICY,
            AvatarAcquisitionStateFfi.RETRY_SCHEDULED,
            AvatarAcquisitionStateFfi.IDLE,
        ).forEach { acquisition ->
            val asset = missingAsset(acquisition)
            composeRule.runOnIdle {
                rowState.value = directRow(asset)
                controllerState.value = directController(state, asset)
            }
            composeRule.awaitPictureWork()
            assertTrue("Chat row should render opened photo for $acquisition", draws(ROW_TAG, PHOTO_COLOR))
            assertTrue("DM header should render opened photo for $acquisition", draws(HEADER_TAG, PHOTO_COLOR))
            assertTrue("Chat details should render opened photo for $acquisition", draws(DETAILS_TAG, PHOTO_COLOR))
        }
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** Blocked acquisitions, pending invites, named groups, and changed URLs fail closed on header and details. */
    @Test
    fun headerAndDetailsFailClosedForBlockedPendingNamedAndChangedUrls() {
        val state = viewerWithSyntheticProfile()
        val blockedAsset = missingAsset(AvatarAcquisitionStateFfi.BLOCKED)
        chats = state.attachChatListKnowing(directRow(blockedAsset).group)
        val controllerState = mutableStateOf(directController(state, blockedAsset))
        val owner = PersonProfileOwner { true }

        composeRule.setContent {
            WhiteNoiseTheme {
                HeaderAndDetails(state, controllerState.value)
                rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
            }
        }
        composeRule.waitUntil(WAIT_MS) { state.profiles.openedPeerAvatars[PEER] != null }
        assertHeaderAndDetails(expected = true)

        val heldForBlocked = missingAsset(AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT)
        composeRule.runOnIdle { controllerState.value = directController(state, heldForBlocked) }
        assertHeaderAndDetails(expected = false)

        composeRule.runOnIdle { controllerState.value = directController(state, blockedAsset, pending = true) }
        assertHeaderAndDetails(expected = false)

        composeRule.runOnIdle {
            controllerState.value = directController(state, blockedAsset, name = "Team", isDm = false)
        }
        assertHeaderAndDetails(expected = false)

        composeRule.runOnIdle {
            controllerState.value = directController(state, blockedAsset, url = "https://profiles.example/new.png")
        }
        assertHeaderAndDetails(expected = false)

        // Unnamed 2-person chat owning its own group image fails closed even if header.selected lags as PEER_PROFILE.
        composeRule.runOnIdle {
            controllerState.value = directController(state, blockedAsset, imageHashHex = "ee".repeat(32))
        }
        assertHeaderAndDetails(expected = false)
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** Runtime blocks, private contact overrides, and cache clears retire opened peer photos on header and details. */
    @Test
    fun headerAndDetailsFailClosedForRuntimeBlockPrivateOverrideAndCacheClear() {
        val state = viewerWithSyntheticProfile()
        val blockedAsset = missingAsset(AvatarAcquisitionStateFfi.BLOCKED)
        chats = state.attachChatListKnowing(directRow(blockedAsset).group)
        val controller = directController(state, blockedAsset)
        val owner = PersonProfileOwner { true }

        composeRule.setContent {
            WhiteNoiseTheme {
                HeaderAndDetails(state, controller)
                rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
            }
        }
        composeRule.waitUntil(WAIT_MS) { state.profiles.openedPeerAvatars[PEER] != null }
        assertHeaderAndDetails(expected = true)

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER, false, 1L))),
                accountRef = ACCOUNT_REF,
            )
        }
        assertHeaderAndDetails(expected = false)

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), accountRef = ACCOUNT_REF)
        }
        assertHeaderAndDetails(expected = true)

        val replace = ContactPictureChange.Replace(OVERRIDE_PNG)
        assertTrue(runBlocking { state.saveContactPrivateDetails(ACCOUNT_REF, PEER, "Alice", "", replace) { true } })
        assertHeaderAndDetails(expected = false)

        val clear = ContactPictureChange.Clear
        assertTrue(runBlocking { state.saveContactPrivateDetails(ACCOUNT_REF, PEER, "Alice", "", clear) { true } })
        assertHeaderAndDetails(expected = true)

        composeRule.runOnIdle { AvatarImageLoader.clear() }
        AvatarImageLoader.decodeAndCache(PHOTO_URL, PHOTO_PNG, AvatarImageLoader.currentCacheLifetime())
        assertHeaderAndDetails(expected = false)
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** Before the conversation header hydrates, the DM header reuses the chat row's opened peer picture. */
    @Test
    fun headerShowsOpenedPeerPictureOnFirstFrameBeforeHeaderHydrates() {
        val state = viewerWithSyntheticProfile()
        val blockedAsset = missingAsset(AvatarAcquisitionStateFfi.BLOCKED)
        val row = directRow(blockedAsset)
        chats =
            state.attachChatListKnowing(row.group).also { controller ->
                controller.selectedAvatarAssetsByGroup += row.group.groupIdHex to blockedAsset
                controller.selectedPresentationsByGroup += row.group.groupIdHex to peerPresentation()
                controller.applyChatListRow(
                    StateRecords
                        .chatListRow(groupIdHex = row.group.groupIdHex, title = "Alice")
                        .copy(conversationKind = ChatConversationKindFfi.DIRECT),
                )
                controller.recompute(scheduleBackgroundEnrichment = false)
            }
        val unhydratedController =
            ConversationController(
                appState = state,
                initialGroup = row.group,
                initialIsDm = true,
                initialMemberSnapshot = membersSnapshot(PEER),
            ).also { trackedControllers += it }
        val owner = PersonProfileOwner { true }

        composeRule.setContent {
            WhiteNoiseTheme {
                HeaderAndDetails(state, unhydratedController, freezeRoutePresentation = true)
                rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
            }
        }
        awaitOpenedProfile(state)

        assertTrue("Frozen header must reuse opened photo from chat row", draws(HEADER_TAG, PHOTO_COLOR))
        assertTrue(
            "Details must reuse opened photo from chat row before header hydrates",
            draws(DETAILS_TAG, PHOTO_COLOR),
        )
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** Reporting a leave only to the chat list hides the opened peer photo on header and details immediately. */
    @Test
    fun chatListLeaveHidesOpenedPeerPictureOnHeaderAndDetailsWhileControllerStillReportsJoined() {
        val state = viewerWithSyntheticProfile()
        val blockedAsset = missingAsset(AvatarAcquisitionStateFfi.BLOCKED)
        val row = directRow(blockedAsset)
        val listController = state.attachChatListKnowing(row.group).also { chats = it }
        val controller = directController(state, blockedAsset)
        val owner = PersonProfileOwner { true }

        composeRule.setContent {
            WhiteNoiseTheme {
                HeaderAndDetails(state, controller)
                rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
            }
        }
        awaitOpenedProfile(state)
        assertHeaderAndDetails(expected = true)

        // In-flight leave reported only through LeavingChats hides both surfaces while controller still reports joined.
        composeRule.runOnIdle { state.attachedChatList.leavingChats.count(ACCOUNT_REF, row.group.groupIdHex, 1) }
        assertHeaderAndDetails(expected = false)

        composeRule.runOnIdle { state.attachedChatList.leavingChats.count(ACCOUNT_REF, row.group.groupIdHex, -1) }
        assertHeaderAndDetails(expected = true)

        // Recorded leave folded only into the chat list hides both surfaces while controller.group stays joined.
        val leftRow =
            StateRecords
                .chatListRow(groupIdHex = row.group.groupIdHex, title = "Alice")
                .copy(conversationKind = ChatConversationKindFfi.DIRECT, selfMembership = SelfMembershipFfi.LEFT)
        composeRule.runOnIdle { listController.foldDeparture(leftRow) }
        assertEquals(SelfMembershipFfi.MEMBER, controller.group.selfMembership)
        assertHeaderAndDetails(expected = false)
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** Renders the chat-list row, conversation header, and chat details header together for one DM. */
    @Composable
    @Suppress("FunctionNaming")
    private fun AllThreeSurfaces(
        state: WhiteNoiseAppState,
        row: ChatListItem,
        controller: ConversationController,
    ) {
        Column {
            Box(Modifier.testTag(ROW_TAG)) {
                ChatRowAvatar(state, row, "Alice", ACCOUNT_REF, PEER, true, true, false) {}
            }
            HeaderAndDetails(state, controller)
        }
    }

    /** Renders the production conversation header and chat details header for [controller]. */
    @Composable
    @Suppress("FunctionNaming")
    private fun HeaderAndDetails(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        freezeRoutePresentation: Boolean = false,
    ) {
        Column {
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
                freezeRoutePresentation = freezeRoutePresentation,
                openDetailsDescription = "Details",
                onOpenDetails = {},
                onBack = {},
            )
            val avatar = rememberConversationGroupAvatar(state, controller)
            GroupDetailsHeader(
                title = "Alice",
                subtitle = "Direct message",
                description = "",
                seed = PEER,
                pictureUrl = avatar.pictureUrl,
                picture = avatar.image,
                archived = false,
                profileOwner = avatar.profileOwner,
                appState = state,
            )
        }
    }

    /** Provides an unblocked viewer and a recording fetcher returning [PHOTO_PNG]. */
    private fun viewerWithSyntheticProfile(): WhiteNoiseAppState {
        val state = ShotsFixtures.singleAccountAppState(ACCOUNT_REF, SELF_HEX)
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            PHOTO_PNG
        }
        state.profiles.npubs.put(PEER, "npub-alice")
        return state
    }

    /** Builds a conversation controller whose window header carries [asset] and [url]. */
    @Suppress("LongParameterList")
    private fun directController(
        state: WhiteNoiseAppState,
        asset: AvatarAssetFfi,
        pending: Boolean = false,
        name: String = "",
        isDm: Boolean = true,
        url: String = PHOTO_URL,
        imageHashHex: String? = null,
    ): ConversationController {
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group(pending = pending, name = name).copy(imageHashHex = imageHashHex),
                initialIsDm = isDm,
                initialMemberSnapshot = membersSnapshot(PEER),
            ).also { trackedControllers += it }
        val frame = MarmotWindowTestFakes.conversationFrame("Alice")
        val header =
            frame.header.copy(
                selected = peerPresentation(url),
                memberCount = 2uL,
                avatarAsset = asset,
            )
        controller.window.install(frame.copy(header = header))
        return controller
    }

    /** Builds a chat-list row for the accepted DM carrying [asset] and [url]. */
    private fun directRow(
        asset: AvatarAssetFfi,
        url: String = PHOTO_URL,
    ): ChatListItem =
        ChatListItem(
            group = group(pending = false, name = ""),
            latest = null,
            otherMemberAccount = PEER,
            memberCount = 2,
            memberSnapshot = membersSnapshot(PEER),
            selectedAvatarAsset = asset,
            selectedPresentation = peerPresentation(url),
        )

    /** Builds a missing MDK avatar asset with the given [acquisition] state. */
    private fun missingAsset(acquisition: AvatarAcquisitionStateFfi): AvatarAssetFfi =
        AvatarAssetFfi(
            target = "profile:$PEER",
            reference = null,
            availability = AvatarAvailabilityFfi.MISSING,
            acquisition = acquisition,
            contentRevision = 1uL,
            byteCount = 0uL,
        )

    /** Builds a peer-sourced conversation presentation referencing [url]. */
    private fun peerPresentation(url: String = PHOTO_URL): ConversationPresentationFfi =
        ConversationPresentationFfi(
            title = PresentationTextFfi.Literal("Alice"),
            avatar = SelectedAvatarFfi.RemoteImage(url, "peer"),
            titleSource = PresentationSourceFfi.PEER_PROFILE,
            avatarSource = PresentationSourceFfi.PEER_PROFILE,
            peerId = PEER,
            resolution = PresentationResolutionFfi.FALLBACK,
        )

    /** Pumps Robolectric's main looper until the opened profile avatar is recorded and settled. */
    private fun awaitOpenedProfile(state: WhiteNoiseAppState) {
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            state.profiles.openedPeerAvatars[PEER] != null
        }
        composeRule.awaitPictureWork()
    }

    /** Settles picture work and asserts whether both header and details render [PHOTO_COLOR]. */
    private fun assertHeaderAndDetails(expected: Boolean) {
        composeRule.awaitPictureWork()
        assertEquals(expected, draws(HEADER_TAG, PHOTO_COLOR))
        assertEquals(expected, draws(DETAILS_TAG, PHOTO_COLOR))
    }

    /** True when the rendered node tagged [tag] contains at least one pixel matching [color]. */
    private fun draws(
        tag: String,
        color: Int,
    ): Boolean {
        val bitmap = composeRule.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.any { it == color }
    }

    private companion object {
        const val ACCOUNT_REF = "viewer"
        val SELF_HEX = "aa".repeat(32)
        val PEER = ZeroFetchGuardFixtures.SENDER_HEX
        const val PHOTO_URL = "https://blossom.primal.net/alice-avatar.png"
        const val PHOTO_COLOR = Color.BLUE
        const val OVERRIDE_COLOR = Color.RED
        const val ROW_TAG = "opened-peer-row"
        const val HEADER_TAG = "conversation.header.avatar"
        const val DETAILS_TAG = "chat_info.avatar"
        const val WAIT_MS = 5_000L
        val PHOTO_PNG: ByteArray = solidPng(PHOTO_COLOR)
        val OVERRIDE_PNG: ByteArray = solidPng(OVERRIDE_COLOR)

        /** Builds a solid single-color PNG byte array for avatar test assertions. */
        private fun solidPng(color: Int): ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(color)
                        compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }.toByteArray()
    }
}
