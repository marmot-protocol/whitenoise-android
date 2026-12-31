package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureReference
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachChatListKnowing
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.preWarmNotificationAvatars
import dev.ipf.whitenoise.android.state.profileInvite
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.chats.awaitPictureWork
import dev.ipf.whitenoise.android.ui.common.HoldInvitePictures
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.testTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionDetailsContent
import dev.ipf.whitenoise.android.ui.group.GroupDetailsHeader
import dev.ipf.whitenoise.android.ui.profile.PersonProfileOwner
import dev.ipf.whitenoise.android.ui.profile.ProfileAvatar
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAvatar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
    private lateinit var avatars: AvatarRequestRecorder
    private lateinit var chats: ChatsController

    /** Loads the contact profile and records any fallback downloads. */
    @Before
    fun setUp() {
        clearLoaders()
        fixture = ZeroFetchGuardFixtures.newFixture()
        avatars = AvatarRequestRecorder(fixture.state)
        runBlocking { fixture.state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        clearLoaders()
        chats = fixture.state.attachChatListKnowing(group(pending = false, name = ""))
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            contactPicturePng(PUBLISHED_COLOR)
        }
    }

    /** Releases the controllers and the process-wide picture caches. */
    @After
    fun tearDown() {
        trackedControllers.forEach { runCatching { it.onCleared() } }
        chats.onCleared()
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
            contactPicturePng(STORED_COLOR),
            AvatarImageLoader.currentCacheLifetime(),
        )
        val direct = directChat(stored)
        val team = teamChat(stored)

        composeRule.setContent { WhiteNoiseTheme { Surfaces(fixture.state, direct, team, stored) } }
        settle()

        listOf(LIST_TAG, HEADER_TAG, BUBBLE_TAG).forEach { tag ->
            assertTrue("$tag draws the stored picture", composeRule.draws(tag, STORED_COLOR))
            assertFalse("$tag draws the published copy", composeRule.draws(tag, PUBLISHED_COLOR))
        }
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** The chat row can recover an earlier refusal on its own. */
    @Test
    fun chatRowRequestsBlockedPicture() = checkRecovery(LIST_TAG, AvatarAcquisitionStateFfi.BLOCKED)

    /** The chat row can recover an idle target after migration on its own. */
    @Test
    fun chatRowRequestsIdlePicture() = checkRecovery(LIST_TAG, AvatarAcquisitionStateFfi.IDLE)

    /** The header can recover an earlier refusal on its own. */
    @Test
    fun headerRequestsBlockedPicture() = checkRecovery(HEADER_TAG, AvatarAcquisitionStateFfi.BLOCKED)

    /** The header can recover an idle target after migration on its own. */
    @Test
    fun headerRequestsIdlePicture() = checkRecovery(HEADER_TAG, AvatarAcquisitionStateFfi.IDLE)

    /** The sender bubble can recover an earlier refusal on its own. */
    @Test
    fun senderBubbleRequestsBlockedPicture() = checkRecovery(BUBBLE_TAG, AvatarAcquisitionStateFfi.BLOCKED)

    /** The sender bubble can recover an idle target after migration on its own. */
    @Test
    fun senderBubbleRequestsIdlePicture() = checkRecovery(BUBBLE_TAG, AvatarAcquisitionStateFfi.IDLE)

    /** Supply the next revision only once the mounted surface has requested the target. */
    private fun checkRecovery(
        tag: String,
        acquisition: AvatarAcquisitionStateFfi,
    ) {
        val refused = asset(AvatarAvailabilityFfi.MISSING, null, acquisition)
        var selected by mutableStateOf(refused)
        val direct = if (tag == HEADER_TAG) directChat(refused) else null
        if (tag == BUBBLE_TAG) chats.foldGroupRecordForTest(group(pending = false, name = "Team"))
        val team = if (tag == BUBBLE_TAG) teamChat(refused) else null
        composeRule.setContent {
            WhiteNoiseTheme { Surfaces(fixture.state, direct, team, selected.takeIf { tag == LIST_TAG }) }
        }
        settle()
        assertFalse(composeRule.draws(tag, STORED_COLOR))
        assertEquals(setOf(fixture.state.activeAccountRef to listOf(refused.target)), avatars.passive.toSet())

        val ready = fixture.storedReply(refused, STORED_COLOR)
        composeRule.runOnIdle {
            selected = ready
            direct?.let { installHeader(it, ready) }
            team?.let { installTeamPicture(it, ready) }
        }
        settle()
        assertTrue("$tag adopted the recovered photo", composeRule.draws(tag, STORED_COLOR))
        assertTrue(avatars.taps.isEmpty())
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** All three surfaces name only the visible opaque target. A policy hold never enables a URL fetch. */
    @Test
    fun heldPictureRequestsOnlyTheNativeTarget() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val requests = avatars.passive
        val direct = directChat(held)
        val team = teamChat(held)
        composeRule.setContent { WhiteNoiseTheme { Surfaces(fixture.state, direct, team, held) } }
        settle()
        assertTrue(requests.isNotEmpty())
        assertTrue(avatars.taps.isEmpty())
        assertEquals(setOf(fixture.state.activeAccountRef to listOf(held.target)), requests.toSet())
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
        listOf(LIST_TAG, HEADER_TAG, BUBBLE_TAG).forEach { assertFalse(composeRule.draws(it, PUBLISHED_COLOR)) }
    }

    /** Notification warmup cannot bypass an MDK selection, even before any bytes are available. */
    @Test
    fun warmingADirectChatSkipsStoredAndHeldPictures() {
        composeRule.setContent {} // awaitPictureWork waits for a Compose root before checking the loaders.
        val stored = asset(AvatarAvailabilityFfi.READY, "stored-picture", AvatarAcquisitionStateFfi.IDLE)
        chats.preWarmNotificationAvatars(directRow(stored).withLatestMessage())
        settle()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        chats.preWarmNotificationAvatars(directRow(held).withLatestMessage())
        settle()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** A queued reply is not the picture. The next live revision must draw without a second click. */
    @Test
    fun oneDetailsTapUsesTheOpaqueSelectionAndTheNextFrameSurvivesReentry() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val ready = fixture.storedReply(held, STORED_COLOR)
        val direct = directChat(held)
        val taps = avatars.taps
        avatars.reply = held.copy(acquisition = AvatarAcquisitionStateFfi.QUEUED)
        var visible by mutableStateOf<ConversationController?>(direct)
        composeRule.setContent { WhiteNoiseTheme { visible?.let { Details(it) } } }
        settle()
        assertTrue(taps.isEmpty())
        composeRule.onNodeWithTag(DETAILS_TAG).assertIsEnabled().performClick()
        composeRule.awaitAvatarRequest { taps.isNotEmpty() }
        composeRule.runOnIdle { direct?.let { installHeader(it, ready) } }
        settle()
        assertTrue(composeRule.draws(DETAILS_TAG, STORED_COLOR))
        composeRule.runOnIdle { visible = null }
        composeRule.waitForIdle()
        // Recreate the controller with a cold process cache and only MDK’s retained selection.
        direct.onCleared()
        trackedControllers.remove(direct)
        clearLoaders()
        composeRule.runOnIdle { visible = directChat(ready) }
        settle()
        assertTrue(composeRule.draws(DETAILS_TAG, STORED_COLOR))
        assertEquals(listOf(direct.boundAccountRef to listOf(held.target)), taps.toList())
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A member's own target is used, even when the group also has a picture. */
    @Test
    fun memberProfileAdoptsAnImmediateReply() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val team = teamChat(held)
        val ready = fixture.storedReply(held, STORED_COLOR)
        var owner by mutableStateOf(PersonProfileOwner { true })
        var url by mutableStateOf("https://profiles.example/new.png")
        val taps = avatars.taps
        avatars.reply = ready
        var picture: ProfileAvatar? = null
        composeRule.setContent {
            HoldInvitePictures(fixture.state, team, team.profileInvite, SENDER_HEX) {
                picture = rememberProfileAvatar(fixture.state, owner, SENDER_HEX, url)
            }
        }
        settle()
        assertNull(picture?.url)
        assertNull(picture?.load)
        assertTrue(taps.isEmpty())
        composeRule.runOnIdle { url = SENDER_PICTURE_URL }
        val click = composeRule.runOnIdle { checkNotNull(picture?.load) }
        composeRule.runOnIdle { click() }
        composeRule.awaitAvatarRequest { picture?.image != null }
        val reader = composeRule.runOnIdle { checkNotNull(picture?.readBytes) }
        composeRule.runOnIdle { owner = PersonProfileOwner { true } }
        composeRule.runOnIdle { assertSame(reader, picture?.readBytes) }
        assertNull(picture?.url)
        assertNull(picture?.load)
        assertTrue(fetchedAvatarUrls.isEmpty())
        assertEquals(listOf(team.boundAccountRef to listOf(held.target)), taps.toList())
    }

    /** Opening message details and reactions is passive, even when a profile URL is already known. */
    @Test
    fun heldParticipantStaysUnderNativePolicyInDetailsAndReactions() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val team = teamChat(held)
        val state = fixture.state
        val pictures = ChatPictures(state, team.boundAccountRef, team.group.groupIdHex, team)
        var details by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalPicturePermission provides pictures) {
                    if (details) {
                        MessageDetailsScreen(
                            record = timelineMessage(SENDER_HEX).record,
                            status = MessageStatus.Received,
                            mine = false,
                            senderDisplayName = "Mallory",
                            senderNpub = "npub1probe",
                            senderAvatarUrl = messageDetailsSenderAvatarUrl(team, state, SENDER_HEX),
                            reactions = emptyList(),
                            recipients = emptyList(),
                            attachmentLabels = emptyList(),
                            onDismissRequest = {},
                            onCopy = {},
                            mentionDisplayName = null,
                        )
                    } else {
                        ReactionDetailsContent(listOf(ReactionParticipant(SENDER_HEX, "👍", 1uL)), state, null)
                    }
                }
            }
        }
        settle()
        assertTrue(avatars.passive.isNotEmpty())
        avatars.passive.clear()
        composeRule.runOnIdle { details = false }
        settle()
        assertEquals(setOf(team.boundAccountRef to listOf(held.target)), avatars.passive.toSet())
        assertTrue(avatars.taps.isEmpty())
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A private override stays local even if its file disappears while MDK holds the published picture. */
    @Test
    fun missingPrivateOverrideDoesNotBypassTheMemberHold() {
        val team = teamChat(asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY))
        val reference = ContactPictureReference("a".repeat(64), "b".repeat(64), "c".repeat(36) + ".enc")
        val source = PrivateContactAvatarLoader.source(reference, SENDER_PICTURE_URL)
        val owner = PersonProfileOwner { true }
        var picture: ProfileAvatar? = null
        composeRule.setContent {
            HoldInvitePictures(fixture.state, team, team.profileInvite, SENDER_HEX) {
                picture = rememberProfileAvatar(fixture.state, owner, SENDER_HEX, source)
            }
        }
        settle()
        assertEquals(PrivateContactAvatarLoader.source(reference, null), picture?.url)
        assertNull(picture?.load)
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A stale button cannot approve a picture for another account or after a block. */
    @Test
    fun profileTapExpiresOnBlockOrAccountChange() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val team = teamChat(held)
        val owner = PersonProfileOwner { true }
        val taps = avatars.taps
        var picture: ProfileAvatar? = null
        composeRule.setContent {
            HoldInvitePictures(fixture.state, team, team.profileInvite, SENDER_HEX) {
                picture = rememberProfileAvatar(fixture.state, owner, SENDER_HEX, SENDER_PICTURE_URL)
            }
        }
        val click = composeRule.runOnIdle { checkNotNull(picture?.load) }
        composeRule.runOnIdle {
            ZeroFetchGuardFixtures.installBlockedSender(fixture.state)
            click()
        }
        settle()
        assertNull(picture?.load)
        composeRule.runOnIdle {
            fixture.activateAccount("different-viewer")
            click()
        }
        settle()
        assertTrue(taps.isEmpty())
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A pending invite cannot offer a tap or ask for an acquisition, even with an explicit-capable runtime. */
    @Test
    fun pendingChatDoesNotRequestThePeerPicture() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val pending = directChat(held, pending = true)
        composeRule.setContent { WhiteNoiseTheme { Details(pending) } }
        settle()
        composeRule.onNodeWithTag(DETAILS_TAG).assertIsNotEnabled()
        assertTrue(avatars.passive.isEmpty())
        assertTrue(avatars.taps.isEmpty())
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A ready response for a different native target must never replace this selection. */
    @Test
    fun mismatchedTapReplyDoesNotReachTheViewer() {
        val held = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        val direct = directChat(held)
        val wrong = fixture.storedReply(held, STORED_COLOR).copy(target = "other-target")
        val taps = avatars.taps
        avatars.reply = wrong
        composeRule.setContent { WhiteNoiseTheme { Details(direct) } }
        composeRule.onNodeWithTag(DETAILS_TAG).performClick()
        composeRule.awaitAvatarRequest { taps.isNotEmpty() }
        settle()
        assertFalse(composeRule.draws(DETAILS_TAG, STORED_COLOR))
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    /** A retained Details callback expires before the controller itself clears. */
    @Test
    fun conversationTeardownInvalidatesDetailsTap() {
        val direct = directChat(asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_POLICY))
        var load: (() -> Unit)? = null
        composeRule.setContent { load = rememberConversationGroupAvatar(fixture.state, direct).loadHeldPicture }
        val click = composeRule.runOnIdle { checkNotNull(load) }
        runBlocking { direct.closeLiveSubscriptionsForAccountTeardown(checkNotNull(direct.boundAccountRef)) }
        assertFalse(direct.controllerCleared)
        composeRule.runOnIdle { click() }
        settle()
        assertTrue(avatars.taps.isEmpty())
    }

    /** A native block prevents both passive and deliberate acquisition. */
    @Test
    fun blockedAccountOffersNoAction() {
        val blocked = asset(AvatarAvailabilityFfi.MISSING, null, AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT)
        val direct = directChat(blocked)
        composeRule.setContent { WhiteNoiseTheme { Details(direct) } }
        settle()
        composeRule.onNodeWithTag(DETAILS_TAG).assertIsNotEnabled()
        assertTrue(avatars.passive.isEmpty())
        assertTrue(avatars.taps.isEmpty())
        assertTrue(fetchedAvatarUrls.isEmpty())
    }

    @Composable
    private fun Details(direct: ConversationController) {
        val photo = rememberConversationGroupAvatar(fixture.state, direct)
        GroupDetailsHeader(
            title = "Mallory",
            subtitle = "",
            description = "",
            seed = SENDER_HEX,
            pictureUrl = photo.pictureUrl,
            picture = photo.image,
            loadHeldPicture = photo.loadHeldPicture,
            archived = false,
        )
    }

    /** Mount only the requested production surfaces so shared targets cannot hide missing requests. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Surfaces(
        state: WhiteNoiseAppState,
        direct: ConversationController?,
        team: ConversationController?,
        asset: AvatarAssetFfi?,
    ) {
        Column {
            if (asset != null) {
                Box(Modifier.testTag(LIST_TAG)) {
                    ChatRow(directRow(asset), state, onClick = {}, onOpenProfile = {}, interactionsEnabled = false)
                }
            }
            if (direct != null) Header(state, direct)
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
    private fun directChat(
        asset: AvatarAssetFfi,
        pending: Boolean = false,
    ): ConversationController {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = pending, name = ""),
                initialIsDm = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            ).also { trackedControllers += it }
        installHeader(controller, asset)
        return controller
    }

    private fun installHeader(
        controller: ConversationController,
        asset: AvatarAssetFfi,
    ) {
        val frame = MarmotWindowTestFakes.conversationFrame("Mallory")
        val header = frame.header.copy(selected = peerPresentation(), memberCount = 2uL, avatarAsset = asset)
        controller.window.install(frame.copy(header = header))
    }

    /** An open named group where MDK reports [asset] for the contact. */
    private fun teamChat(asset: AvatarAssetFfi): ConversationController {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Team"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ).also { trackedControllers += it }
        installTeamPicture(controller, asset)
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

    /** Waits until every request that the screen can lead to was made or turned down. */
    private fun settle() = composeRule.awaitPictureWork()

    /** Drops every decoded picture held by the process. */
    private fun clearLoaders() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
    }

    private companion object {
        const val DETAILS_TAG = "chat_info.avatar"
        const val LIST_TAG = "contact-picture-list-row"
        const val HEADER_TAG = "conversation.header.avatar"
        const val BUBBLE_TAG = "contact-picture-group-message"
        const val STORED_COLOR = Color.GREEN
        const val PUBLISHED_COLOR = Color.MAGENTA
    }
}
