package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.preWarmNotificationAvatars
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.testTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** #6081: one contact's published picture in the chat list, the chat header and a group message, stored and on hold. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ContactPictureSurfacesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedAvatarUrls = CopyOnWriteArrayList<String>()
    private val trackedControllers = mutableListOf<ConversationController>()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Loads the contact's profile, then answers every picture download with [PUBLISHED_COLOR] and records it. */
    @Before
    fun setUp() {
        clearLoaders()
        fixture = ZeroFetchGuardFixtures.newFixture()
        runBlocking { fixture.state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        clearLoaders()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            solidPng(PUBLISHED_COLOR)
        }
    }

    /** Releases the controllers and the process-wide picture caches. */
    @After
    fun tearDown() {
        trackedControllers.forEach { runCatching { it.onCleared() } }
        fixture.close()
        clearLoaders()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** A stored picture is the one drawn in all three places, and the contact's picture host is never contacted. */
    @Test
    fun storedPictureIsDrawnOnEverySurfaceWithoutContactingItsHost() {
        val stored = asset(AvatarAvailabilityFfi.READY, "stored-picture", AvatarAcquisitionStateFfi.IDLE)
        AvatarImageLoader.decodeAndCache(
            checkNotNull(stored.cacheKey(checkNotNull(fixture.state.activeAccountRef))),
            solidPng(STORED_COLOR),
            AvatarImageLoader.currentCacheLifetime(),
        )
        val direct = directChat(stored)
        val team = teamChat(stored)

        composeRule.setContent { WhiteNoiseTheme { Surfaces(fixture.state, direct, team, stored) } }
        settle()

        listOf(LIST_TAG, HEADER_TAG, BUBBLE_TAG).forEach { tag ->
            assertTrue("$tag draws the stored picture", draws(tag, STORED_COLOR))
            assertFalse("$tag draws the published copy", draws(tag, PUBLISHED_COLOR))
        }
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /**
     * A picture MDK holds leaves the chat list and header on initials and contacts nobody. A group message still loads
     * the published address, which marmot-protocol/mdk#4888 has to settle before it can go.
     */
    @Test
    fun heldPictureKeepsListAndHeaderOnInitialsWhileAGroupMessageLoadsItsAddress() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val direct = directChat(held)
        val team = teamChat(held)
        var showBubble by mutableStateOf(false)

        composeRule.setContent {
            WhiteNoiseTheme { Surfaces(fixture.state, direct, team.takeIf { showBubble }, held) }
        }
        settle()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle { showBubble = true }
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            draws(BUBBLE_TAG, PUBLISHED_COLOR)
        }
        settle()
        assertEquals(listOf(SENDER_PICTURE_URL), fetchedAvatarUrls.toList())
        assertFalse(draws(LIST_TAG, PUBLISHED_COLOR))
        assertFalse(draws(HEADER_TAG, PUBLISHED_COLOR))
    }

    /** Warming a direct chat for its next notification downloads a held picture's address, never a stored one's. */
    @Test
    fun warmingADirectChatSkipsAStoredPicture() {
        val state = fixture.state
        val account = requireNotNull(state.activeAccountRef)
        val controller = ChatsController(state, account, memberSnapshotLoader = { _, _ -> emptyList() })
        try {
            val stored = asset(AvatarAvailabilityFfi.READY, "stored-picture", AvatarAcquisitionStateFfi.IDLE)
            controller.preWarmNotificationAvatars(directRow(stored).withLatestMessage())
            settle()
            assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

            val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
            controller.preWarmNotificationAvatars(directRow(held).withLatestMessage())
            composeRule.waitUntil(WAIT_MS) { fetchedAvatarUrls.isNotEmpty() }
            assertEquals(listOf(SENDER_PICTURE_URL), fetchedAvatarUrls.toList())
        } finally {
            controller.onCleared()
        }
    }

    /** The production chat row, chat header and group sender picture for one contact; no [team] leaves the last out. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Surfaces(
        state: WhiteNoiseAppState,
        direct: ConversationController,
        team: ConversationController?,
        asset: AvatarAssetFfi,
    ) {
        Column {
            Box(Modifier.testTag(LIST_TAG)) {
                ChatRow(directRow(asset), state, onClick = {}, onOpenProfile = {}, interactionsEnabled = false)
            }
            Header(state, direct)
            if (team != null) {
                Row(Modifier.testTag(BUBBLE_TAG)) {
                    ConversationMessageSenderAvatarSlot(
                        showSenderAvatar = true,
                        sender = SENDER_HEX,
                        controller = team,
                        appState = state,
                        enabled = true,
                        alignToBubbleBottom = false,
                        rowOwnsSemantics = false,
                        onClick = {},
                    )
                }
            }
        }
    }

    /** The production conversation header with inert actions. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Header(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) = ConversationTopBar(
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

    /** The chat-list row of the contact's direct chat, with MDK's [asset] for it. */
    private fun directRow(asset: AvatarAssetFfi) =
        ChatListItem(
            group = group(pending = false, name = ""),
            latest = null,
            otherMemberAccount = SENDER_HEX,
            memberCount = 2,
            memberSnapshot = membersSnapshot(SENDER_HEX),
            selectedPresentation = peerPresentation(),
            selectedAvatarAsset = asset,
        )

    /** This row once the contact has sent a message, which is what warms their picture. */
    private fun ChatListItem.withLatestMessage() = copy(latest = timelineMessage(SENDER_HEX).record)

    /** The contact's open direct chat, whose window header carries MDK's [asset]. */
    private fun directChat(asset: AvatarAssetFfi): ConversationController {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = ""),
                initialIsDm = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            ).also { trackedControllers += it }
        val frame = MarmotWindowTestFakes.conversationFrame("Mallory")
        val header = frame.header.copy(selected = peerPresentation(), memberCount = 2uL, avatarAsset = asset)
        controller.window.install(frame.copy(header = header))
        return controller
    }

    /** An open named group where MDK reports [asset] for the contact. */
    private fun teamChat(asset: AvatarAssetFfi): ConversationController {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Team"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ).also { trackedControllers += it }
        val identity =
            ConversationIdentityFfi(
                accountIdHex = SENDER_HEX,
                displayName = "Mallory",
                avatar = SelectedAvatarFfi.RemoteImage(SENDER_PICTURE_URL, "picture-key"),
                hasCachedProfile = true,
                avatarAsset = asset,
            )
        val frame = MarmotWindowTestFakes.conversationFrame("Team")
        controller.window.install(frame.copy(identities = mapOf(SENDER_HEX to identity)))
        return controller
    }

    /** MDK's selection of the contact's published picture for their direct chat. */
    private fun peerPresentation() =
        ConversationPresentationFfi(
            title = PresentationTextFfi.Literal("Mallory"),
            avatar = SelectedAvatarFfi.RemoteImage(SENDER_PICTURE_URL, "picture-key"),
            titleSource = PresentationSourceFfi.PEER_PROFILE,
            avatarSource = PresentationSourceFfi.PEER_PROFILE,
            peerId = SENDER_HEX,
            resolution = PresentationResolutionFfi.CACHED,
        )

    /** MDK's picture record for the contact. */
    private fun asset(
        availability: AvatarAvailabilityFfi,
        reference: String?,
        acquisition: AvatarAcquisitionStateFfi,
    ) = AvatarAssetFfi("profile:$SENDER_HEX", reference, availability, acquisition, 1uL, 64uL)

    /** True when the node tagged [tag] draws a pixel of exactly [color]. */
    private fun draws(
        tag: String,
        color: Int,
    ): Boolean {
        val bitmap = composeRule.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.any { it == color }
    }

    /** Lets composition and any picture load it started finish. */
    private fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }

    /** Drops every decoded picture held by the process. */
    private fun clearLoaders() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
    }

    /** A lossless single-colour picture. */
    private fun solidPng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private companion object {
        const val LIST_TAG = "contact-picture-list-row"
        const val HEADER_TAG = "conversation.header.avatar"
        const val BUBBLE_TAG = "contact-picture-group-message"
        const val STORED_COLOR = Color.GREEN
        const val PUBLISHED_COLOR = Color.MAGENTA
        const val WAIT_MS = 5_000L
    }
}
