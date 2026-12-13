package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.TINY_PNG
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.installBlockedSender
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLabAvatar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverview
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentOverviews
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionDetailsContent
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.SoleAdminDeletePicker
import dev.ipf.whitenoise.android.ui.group.TransferAdminSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
}
