package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.TINY_PNG
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.installBlockedSender
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleAgentItem
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.sampleOperation
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemRowContext
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLabAvatar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverview
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverviews
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberConversationSenderAvatarPicture
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionDetailsContent
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.SoleAdminDeletePicker
import dev.ipf.whitenoise.android.ui.group.TransferAdminSheet
import dev.ipf.whitenoise.android.ui.navigation.ReturnFixture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies group member roster/admin pickers, reaction details, and agent selector/overview avatars trigger zero
 * remote fetches for pending invites, blocked members, or an unbound block-list mirror.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class SecondaryAvatarBlockedZeroFetchGuardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedAvatarUrls = CopyOnWriteArrayList<String>()
    private val trackedControllers = mutableListOf<ConversationController>()
    private var activeFixture: MediaDownloadIntegrationFixture? = null

    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            TINY_PNG
        }
    }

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

    @Test
    fun groupMemberReactionAndAgentAvatarSurfacesBlockRemoteFetchWhenBlockedOrUnresolved() {
        val fixture = ZeroFetchGuardFixtures.newFixture().also { activeFixture = it }
        val state = fixture.state
        runBlocking { state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        AvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        val controllers = blockedAndPendingGroupControllers(state)
        val accepted = controllers.last()
        installBlockedSender(state)
        val blockedMember = AppGroupMemberRecordFfi(memberIdHex = SENDER_HEX, account = null, local = false)
        val overview = sampleAgentOverview()

        composeRule.setContent {
            WhiteNoiseTheme {
                controllers.forEach { controller ->
                    SecondaryAvatarSurfaces(state, controller, blockedMember, overview)
                }
                TransferAdminSheet(accepted, state, busy = false, onPick = {}, onDismiss = {})
                SoleAdminDeletePicker(listOf(blockedMember), state, onPick = {}, onDismiss = {})
            }
        }
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    @Test
    fun transferAdminSheetRendersBlockedCandidateWithoutRemoteAvatarFetch() {
        val fixture = ZeroFetchGuardFixtures.newFixture().also { activeFixture = it }
        val state = fixture.state
        runBlocking { state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        AvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        val accepted =
            ConversationController(
                appState = state,
                initialGroup = group(pending = false, name = "Team").copy(admins = listOf(ACCOUNT_ID)),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ).also { trackedControllers += it }
        installBlockedSender(state)
        assertTrue(accepted.transferAdminCandidates().any { it.memberIdHex == SENDER_HEX })

        composeRule.setContent {
            WhiteNoiseTheme {
                TransferAdminSheet(accepted, state, busy = false, onPick = {}, onDismiss = {})
            }
        }
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Mallory"), useUnmergedTree = true).assertExists()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /**
     * An agent whose picture MarmotKit already stores draws it on the first frame of every agent surface, the way a
     * message sender does, instead of waiting on its profile URL, which these surfaces then never fetch.
     */
    @Test
    fun agentSurfacesDrawTheStoredPictureOnTheirFirstFrameWithoutFetchingTheUrl() {
        val fixture = ZeroFetchGuardFixtures.newFixture().also { activeFixture = it }
        val state = fixture.state
        runBlocking { state.warmProfilePresentationsBlocking(listOf(SENDER_HEX)) }
        assertEquals(SENDER_PICTURE_URL, state.contactAvatarSource(SENDER_HEX, state.activeAccountRef))
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            error("the profile URL is unreachable")
        }
        fetchedAvatarUrls.clear()
        val controller = agentController(state)
        val asset = storedAgentAsset()
        installStoredAgentPicture(controller, asset)
        val cacheKey = pictureKey(asset, controller.boundAccountRef)
        cacheRowPicture(cacheKey, solidPicture(STORED_PICTURE_COLOR))
        assertNull(AvatarImageLoader.cachedImage(cacheKey))
        assertFalse(controller.automaticMediaBlockedFor(SENDER_HEX))

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { WhiteNoiseTheme { AgentSurfaces(state, controller) } }
        listOf(AGENT_ROW_TAG, OPERATION_ROW_TAG, OVERVIEW_TAG).forEach { tag ->
            val firstFrame = composeRule.onNode(hasTestTag(tag)).captureToImage()
            assertNotNull(
                "$tag draws the stored picture on its first frame",
                firstFrame.firstPixel(STORED_PICTURE_COLOR),
            )
            if (tag == OVERVIEW_TAG) {
                firstFrame
                    .asAndroidBitmap()
                    .captureRoboImage("src/test/snapshots/agent_overview_stored_avatar_first_frame.png")
            }
        }

        composeRule.mainClock.autoAdvance = true
        settleAvatarLoads()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** Hold the stored read to check the URL stays idle before and after the pixels arrive. */
    @Test
    fun agentSurfacesWaitForStoredBytesWithoutFetchingThePublicUrl() {
        val bytes = pictureBytes()
        val asset = storedAgentAsset(bytes.size.toULong())
        val releaseRead = CompletableDeferred<Unit>()
        val fixture =
            ReturnFixture(readAvatars = { references ->
                releaseRead.await()
                references.map { reference -> storedAvatarBytes(reference, bytes) }
            })
        val state = fixture.appState
        state.setAppInForeground(true)
        state.profiles.seedPresentationForTest(SENDER_HEX, ProfilePresentation("Mallory", SENDER_PICTURE_URL))
        assertEquals(SENDER_PICTURE_URL, state.contactAvatarSource(SENDER_HEX, state.activeAccountRef))
        val controller = agentController(state)
        installStoredAgentPicture(controller, asset)
        val key = pictureKey(asset, controller.boundAccountRef)

        try {
            composeRule.setContent { WhiteNoiseTheme { AgentSurfaces(state, controller) } }
            composeRule.waitUntil(10_000) { fixture.avatarReads.get() > 0 }
            settleAvatarLoads()
            assertNull(AvatarImageLoader.cachedImage(key))
            assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
        } finally {
            releaseRead.complete(Unit)
        }
        composeRule.waitUntil(10_000) { AvatarImageLoader.cachedImage(key) != null }
        settleAvatarLoads()
        val overview = composeRule.onNode(hasTestTag(OVERVIEW_TAG)).captureToImage()
        assertNotNull(overview.firstPixel(STORED_PICTURE_COLOR))
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /** An outgoing conversation keeps its own cached avatar even when the new account has another copy. */
    @Test
    fun aSenderPictureUsesTheExitingConversationsAccount() {
        val fixture = ZeroFetchGuardFixtures.newFixture().also { activeFixture = it }
        val state = fixture.state
        val controller = agentController(state, accountRef = "exiting-account")
        val asset = storedAgentAsset()
        installStoredAgentPicture(controller, asset)
        val outgoingPicture = solidPicture(STORED_PICTURE_COLOR)
        cacheRowPicture(pictureKey(asset, controller.boundAccountRef), outgoingPicture)
        cacheRowPicture(pictureKey(asset, state.activeAccountRef), ImageBitmap(PICTURE_EDGE, PICTURE_EDGE))
        val frames = mutableListOf<ImageBitmap?>()
        composeRule.setContent {
            val picture = rememberConversationSenderAvatarPicture(SENDER_HEX, controller, state, false, 32.dp)
            SideEffect { frames += picture }
        }
        composeRule.waitForIdle()
        assertSame(outgoingPicture, frames.first())
    }

    private fun agentController(
        state: WhiteNoiseAppState,
        accountRef: String? = null,
    ): ConversationController =
        ConversationController(
            appState = state,
            initialGroup = group(pending = false, name = "Team"),
            initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            accountRefOverride = accountRef,
        ).also { trackedControllers += it }

    private fun settleAvatarLoads() {
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }

    /** Encodes the known magenta pixels for the held native read. */
    private fun pictureBytes(): ByteArray {
        val bitmap = solidPicture(STORED_PICTURE_COLOR).asAndroidBitmap()
        return try {
            // Resolve the native buffer classes before the background decode uses them.
            bitmap.copyPixelsToBuffer(ByteBuffer.allocate(bitmap.byteCount))
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun storedAvatarBytes(
        reference: String,
        bytes: ByteArray,
    ): AvatarBytesFfi =
        AvatarBytesFfi(
            reference,
            AvatarAvailabilityFfi.READY,
            1uL,
            bytes.size.toULong(),
            false,
            bytes,
            "image/png",
            PICTURE_EDGE.toUInt(),
            PICTURE_EDGE.toUInt(),
        )

    private fun storedAgentAsset(byteCount: ULong = 64uL): AvatarAssetFfi =
        AvatarAssetFfi(
            target = "profile:$SENDER_HEX",
            reference = "stored-agent-picture",
            availability = AvatarAvailabilityFfi.READY,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = byteCount,
        )

    private fun pictureKey(
        asset: AvatarAssetFfi,
        accountRef: String?,
    ): String = checkNotNull(asset.cacheKey(checkNotNull(accountRef)))

    /** Seeds only the row cache, leaving the full pixels cold. */
    private fun cacheRowPicture(
        key: String,
        picture: ImageBitmap,
    ) {
        val entry = ChatRowAvatarPixels.Entry(picture, PICTURE_EDGE)
        check(ChatRowAvatarPixels.put(key, entry, ChatRowAvatarPixels.epoch()))
    }

    /** Installs the avatar selection in the same window that supplies the agent rows. */
    private fun installStoredAgentPicture(
        controller: ConversationController,
        asset: AvatarAssetFfi,
    ) {
        val identity =
            ConversationIdentityFfi(
                accountIdHex = SENDER_HEX,
                displayName = "Mallory",
                avatar = SelectedAvatarFfi.Placeholder(SENDER_HEX, PresentationSourceFfi.PEER_FALLBACK),
                hasCachedProfile = true,
                avatarAsset = asset,
            )
        controller.window.install(
            MarmotWindowTestFakes.conversationFrame("Team").copy(identities = mapOf(SENDER_HEX to identity)),
        )
    }

    @Composable
    private fun AgentSurfaces(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        Column {
            Box(Modifier.testTag(AGENT_ROW_TAG)) {
                AgentItemTimelineRow(
                    agentItem = sampleAgentItem(),
                    controller = controller,
                    appState = state,
                    context = AgentItemRowContext(showSenderName = true, readOnly = true, showSenderAvatar = true),
                )
            }
            Box(Modifier.testTag(OPERATION_ROW_TAG)) {
                AgentOperationTimelineRow(timelineMessage(SENDER_HEX), sampleOperation(), controller, state)
            }
            Box(Modifier.testTag(OVERVIEW_TAG)) {
                AgentOverviews(
                    overviews = listOf(sampleAgentOverview()),
                    appState = state,
                    controller = controller,
                    readOnly = true,
                    onOpenActivity = {},
                    selectedAgentHex = SENDER_HEX,
                )
            }
        }
    }

    private fun solidPicture(color: Int): ImageBitmap =
        Bitmap
            .createBitmap(PICTURE_EDGE, PICTURE_EDGE, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(color) }
            .asImageBitmap()

    /** The first pixel of exactly [color], or null when the capture never draws it. */
    private fun ImageBitmap.firstPixel(color: Int): Pair<Int, Int>? {
        val bitmap = asAndroidBitmap()
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == color) return x to y
            }
        }
        return null
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun SecondaryAvatarSurfaces(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        blockedMember: AppGroupMemberRecordFfi,
        overview: AgentOverview,
    ) {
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

    private fun blockedAndPendingGroupControllers(state: WhiteNoiseAppState): List<ConversationController> =
        listOf(
            ConversationController(
                appState = state,
                initialGroup = group(pending = true, name = "Pending Group"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ),
            ConversationController(
                appState = state,
                initialGroup = group(pending = true, name = "Unresolved Group"),
                initialInviteConfirmationUnresolved = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ),
            ConversationController(
                appState = state,
                initialGroup = group(pending = false, name = "Team").copy(admins = listOf(ACCOUNT_ID)),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            ),
        ).onEach { trackedControllers += it }

    private fun sampleAgentOverview(): AgentOverview {
        val sessionBody = AgentItemBody.Session(settings = emptyList(), title = "Session")
        return AgentOverview(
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
    }

    private companion object {
        const val AGENT_ROW_TAG = "agent-row"
        const val OPERATION_ROW_TAG = "operation-row"
        const val OVERVIEW_TAG = "agent-overview"
        const val PICTURE_EDGE = 64

        // Opaque magenta: no avatar palette, monogram or theme surface draws it.
        const val STORED_PICTURE_COLOR = 0xFFFF00FF.toInt()
    }
}
