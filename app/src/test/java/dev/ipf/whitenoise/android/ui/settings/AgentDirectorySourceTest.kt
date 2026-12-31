package dev.ipf.whitenoise.android.ui.settings

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.KnownAgentAccountsStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentHistoryScan
import dev.ipf.whitenoise.android.state.forgetAccountRuntimeMirrors
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.noteOffWindowChange
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.state.rememberAgentSender
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.startGroupSyncEvents
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.ProvideLookalikeRows
import dev.ipf.whitenoise.android.ui.common.rememberKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentTranscriptHarness
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Where the agents in Settings come from: stored history, chats that could be read, and published pictures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass")
class AgentDirectorySourceTest {
    @get:Rule val composeRule = createComposeRule()

    private val timeline = FakeAgentTimeline()
    private val rosters = HashMap<String, List<AppGroupMemberRecordFfi>>()
    private val fetchedUrls = CopyOnWriteArrayList<String>()

    /** Chats whose next read of their members fails. */
    private val failingRosters = CopyOnWriteArraySet<String>()
    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ChatsController

    /** The complete chat list, or null while reading it fails. */
    @Volatile
    private var completeList: List<String>? = emptyList()

    /** Holds the complete chat list back until it completes, when set. */
    @Volatile
    private var listArrival: CompletableDeferred<Unit>? = null

    /** Titles in the complete chat list that differ from the chat's id. */
    private val titles = ConcurrentHashMap<String, String>()

    /** Names of people that are on the device but not loaded. */
    private var storedNames = emptyMap<String, String>()

    /** Agents other tests in this process came across must not be known here. */
    @Before
    fun forgetAgents() = AgentSenderRegistry.clearForTest()

    /** Ends the jobs and process-wide state each test starts. */
    @After
    fun release() {
        controller.onCleared()
        state.runtimeMirrors.blocks.stop()
        state.mutationsScope.cancel()
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        AgentSenderRegistry.clearForTest()
    }

    /** An agent that wrote before this device looked for agents is found by what it sent; a person is not. */
    @Test
    fun anAgentInStoredHistoryIsFoundWithoutANewMessage() {
        val chat = "c1".repeat(32)
        timeline.put(AgentHistoryRows().session("first", at = 100))
        timeline.put(AgentHistoryRows(PERSON).messages(count = 1, from = 200).single())
        openAgents(chat to listOf(AGENT, PERSON))

        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { probes().any { it.sender == PERSON } }
        settle()
        composeRule.onNodeWithTag(row(PERSON)).assertDoesNotExist()
        // Listing the agent starts the look anew, which may repeat a read that had not finished.
        assertEquals("a found agent is looked at once", 1, probes().count { it.sender == AGENT })
        assertTrue("looking for agents never pages back", probes().all { it.beforeMessageId == null })
    }

    /** An agent's first item that arrives late, behind messages already looked through, still lists it. */
    @Test
    fun anItemThatArrivesBehindReadMessagesIsFound() {
        openListWithOneMessage("da".repeat(32))
        composeRule.onNodeWithTag(row(AGENT)).assertDoesNotExist()
        val events = state.runtimeMirrors.groupSync.events
        runBlocking { state.startGroupSyncEvents(timeline.eventRuntime()) }
        try {
            // The start of the events is a reason to look again, which must not be what finds the item.
            composeRule.waitUntil(WAIT_MS) {
                composeRule.waitForIdle()
                probes().size >= 2
            }
            settle()
            timeline.put(AgentHistoryRows().session("late", at = 100).copy(groupIdHex = "da".repeat(32)), index = 0)
            awaitRow(AGENT)
        } finally {
            runBlocking { events.close() }
        }
    }

    /** An item that arrives while the events are interrupted is found once they are back, in an unchanged chat too. */
    @Test
    fun anItemThatArrivesWhileEventsAreInterruptedIsFound() {
        val chat = "dc".repeat(32)
        openListWithOneMessage(chat)
        val events = state.runtimeMirrors.groupSync.events
        runBlocking { state.startGroupSyncEvents(timeline.eventRuntime()) }
        try {
            composeRule.waitUntil(WAIT_MS) {
                composeRule.waitForIdle()
                probes().size >= 2
            }
            settle()
            timeline.endStreams()
            timeline.put(AgentHistoryRows().session("missed", at = 100).copy(groupIdHex = chat), index = 0)
            assertEquals("nobody heard of the item", 0, timeline.openStreams)
            awaitRow(AGENT)
        } finally {
            runBlocking { events.close() }
        }
    }

    /** Agents only in a direct chat are listed while the block list cannot be read, however old the chat is. */
    @Test
    fun agentsInDirectChatsAreListedWithoutABlockList() {
        rosters[DIRECT_CHAT] = roster(PERSON)
        completeList = listOf(LOADED_DIRECT_CHAT, DIRECT_CHAT)
        openAgents(
            LOADED_DIRECT_CHAT to listOf(AGENT),
            older = DIRECT_CHAT,
            setUp = {
                knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS)
                runtimeMirrors.blocks.bind(ACCOUNT) { error("read failed") }
            },
        )
        composeRule.waitUntil(WAIT_MS) { !state.runtimeMirrors.blocks.available }
        awaitRow(AGENT)
        awaitRow(PERSON)
    }

    /** A direct chat with an agent the user blocked does not list that agent. */
    @Test
    fun aBlockedAgentIsNotListedForItsDirectChat() {
        rosters[DIRECT_CHAT] = roster(PERSON)
        completeList = listOf(LOADED_DIRECT_CHAT, DIRECT_CHAT)
        val blocked = BlockedUserFfi(AGENT, isPrivate = false, createdAtMs = 1L)
        openAgents(
            LOADED_DIRECT_CHAT to listOf(AGENT),
            older = DIRECT_CHAT,
            setUp = {
                knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS)
                runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, listOf(blocked)))
            },
        )
        awaitRow(PERSON)
        settle()
        composeRule.onNodeWithTag(row(AGENT)).assertDoesNotExist()
    }

    /** The look holds chats of its account, so it goes with the account's other memory when the account ends. */
    @Test
    fun theLookOfAnEndedAccountIsForgotten() {
        openListWithOneMessage("db".repeat(32))
        val kept = state.agentHistoryScan(ACCOUNT)
        assertSame(kept, state.agentHistoryScan(ACCOUNT))
        state.forgetAccountRuntimeMirrors(ACCOUNT)
        assertNotSame(kept, state.agentHistoryScan(ACCOUNT))
    }

    /** On a fresh install an agent is found by its only item, however much it wrote since. */
    @Test
    fun anAgentThatWroteALotSinceItsOnlyItemIsFound() {
        val chat = "c1".repeat(32)
        timeline.put(AgentHistoryRows().session("first", at = 100))
        AgentHistoryRows().messages(count = 60, from = 200).forEach(timeline::put)
        openAgents(chat to listOf(AGENT))
        awaitRow(AGENT)
    }

    /** A person whose whole history was read is found once its first item arrives, while the list is still open. */
    @Test
    fun aPersonThatBecomesAnAgentIsFoundWhileTheListIsOpen() {
        val chat = "c1".repeat(32)
        openListWithOneMessage(chat)
        composeRule.onNodeWithTag(row(AGENT)).assertDoesNotExist()

        timeline.put(AgentHistoryRows().session("first", at = 300))
        composeRule.runOnIdle {
            controller.applyChatListRow(presentedRow(chat).row.copy(activitySortAt = 300uL, updatedAt = 300uL))
        }
        awaitRow(AGENT)
    }

    /** The list tells nobody that a person is no agent, so the first item counts for the next notification. */
    @Test
    fun aLookThatFoundNothingDoesNotHoldBackTheNextNotification() {
        // The process remembers senders, so this chat is in no other test.
        val chat = "ce".repeat(32)
        openListWithOneMessage(chat)
        val message = stateBNotificationUpdate()
        val reply =
            message.copy(
                accountRef = ACCOUNT,
                groupIdHex = chat,
                sender = message.sender.copy(accountIdHex = AGENT),
            )

        timeline.put(AgentHistoryRows().session("first", at = 300))
        runBlocking { state.rememberAgentSender(reply) }
        assertTrue("the reply goes to the channel for agents", AgentSenderRegistry.isAgent(reply))
    }

    /** An agent is found behind any number of people, without a new message and without opening the list again. */
    @Test
    fun anAgentBehindManyPeopleIsFound() {
        val people = List(MANY_PEOPLE) { "%064x".format(it + 1) }
        val smaller = "c7".repeat(32)
        val larger = "cb".repeat(32)
        rosters[larger] = roster(*people.toTypedArray(), AGENT)
        completeList = listOf(smaller, larger)
        timeline.put(AgentHistoryRows().session("first", at = 100))
        openAgents(smaller to people, older = larger)

        awaitRow(AGENT)
        val before = probes().mapNotNull { it.sender }.takeWhile { it != AGENT }
        assertEquals("everyone in the smaller chat is looked at first", people.toSet(), before.toSet())
    }

    /** The loaded chats do not wait for the complete list. While that one cannot be read, Retry is offered. */
    @Test
    fun aFailedListKeepsTheAgentsOfLoadedChatsAndOffersRetry() {
        val loaded = "c2".repeat(32)
        val older = "c3".repeat(32)
        rosters[older] = roster(PERSON)
        completeList = null
        openAgents(
            loaded to listOf(AGENT),
            older = older,
            setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) },
        )

        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { exists(RETRY) }
        composeRule.onNodeWithTag(row(PERSON)).assertDoesNotExist()

        completeList = listOf(loaded, older)
        composeRule.onNodeWithTag(RETRY).assertIsDisplayed().performClick()
        awaitRow(PERSON)
        composeRule.waitUntil(WAIT_MS) { !exists(RETRY) }
        composeRule.onNodeWithTag(row(AGENT)).assertExists()
    }

    /** A chat whose first read of its members failed is read again when the list opens, before the next slow retry. */
    @Test
    fun aLoadedChatIsReadAgainWhileTheListFails() {
        val loaded = "c6".repeat(32)
        completeList = null
        failingRosters += loaded
        openAgents(
            loaded to listOf(AGENT),
            setUp = {
                knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS)
                controller.requestMemberSnapshots(listOf(loaded))
                composeRule.waitUntil(WAIT_MS) {
                    shadowOf(Looper.getMainLooper()).idle()
                    loaded !in failingRosters && !controller.memberFetches.isInFlight(loaded)
                }
                assertFalse("the first read failed", controller.hasMemberSnapshot(loaded))
            },
        )

        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { exists(RETRY) }
    }

    /** An unknown agent whose messages could not be read is looked for again by Retry alone, without a new message. */
    @Test
    fun aFailedLookForAgentsOffersRetryAndGoesOn() {
        val chat = "d1".repeat(32)
        completeList = listOf(chat)
        timeline.put(AgentHistoryRows().session("first", at = 100))
        timeline.failingSenders += AGENT
        openAgents(chat to listOf(AGENT))
        composeRule.waitUntil(WAIT_MS) { exists(RETRY) }
        composeRule.onNodeWithTag(row(AGENT)).assertDoesNotExist()

        timeline.failingSenders -= AGENT
        composeRule.onNodeWithTag(RETRY).performClick()
        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { !exists(RETRY) }
    }

    /** Opening the list again reads only what arrived meanwhile, not the history of everyone once more. */
    @Test
    fun openingTheListAgainGoesOnWithTheLook() {
        val chat = "d2".repeat(32)
        completeList = listOf(chat)
        timeline.put(AgentHistoryRows(PERSON).messages(count = 1, from = 200).single())
        var open by mutableStateOf(true)
        openAgents(chat to listOf(AGENT, PERSON)) { if (open) AgentList() }
        composeRule.waitUntil(WAIT_MS) { probes().size == 2 }
        settle()

        composeRule.runOnIdle { open = false }
        composeRule.waitForIdle()
        timeline.put(AgentHistoryRows().session("first", at = 300))
        composeRule.runOnIdle {
            controller.applyChatListRow(presentedRow(chat).row.copy(activitySortAt = 300uL, updatedAt = 300uL))
            open = true
        }
        awaitRow(AGENT)
        settle()
        val read = probes().mapNotNull { it.sender }.sorted()
        assertEquals("everyone's own history is read once", listOf(AGENT, PERSON), read)
    }

    /** The badges remember a limited number of agents. The list has everyone it found. */
    @Test
    fun moreAgentsThanTheBadgesRememberAreAllListed() {
        val agents = List(KnownAgentAccountsStore.MAX_ENTRIES_PER_ACCOUNT + 1) { "%064x".format(it + 1) }
        agents.forEachIndexed { index, agent -> timeline.put(AgentHistoryRows(agent).session("s$index", at = 100)) }
        val listed = AtomicReference<List<String>>(emptyList())
        openAgents("d3".repeat(32) to agents) {
            val directory = rememberAgentDirectory(state, findMore = true)
            SideEffect { listed.set(directory.agents.orEmpty().map { it.accountIdHex }) }
        }
        composeRule.waitUntil(MANY_AGENTS_WAIT_MS) { listed.get().size == agents.size }
        assertEquals(agents.toSet(), listed.get().toSet())
    }

    /** The page of an agent the badges no longer remember still has its chats, as after a restart. */
    @Test
    fun theAgentsPageDoesNotNeedTheBadge() {
        val chat = "d4".repeat(32)
        openAgents(chat to listOf(AGENT)) { AgentPage() }
        composeRule.waitUntil(WAIT_MS) { exists(chatRow(chat)) }
    }

    /** The list asks for the picture the agent published. */
    @Test
    fun aPublishedPictureIsShownInTheList() {
        openAgents("c4".repeat(32) to listOf(AGENT), setUp = { publishPicture() })
        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { PICTURE in fetchedUrls }
    }

    /** The agent's page asks for the same picture when it opens on its own, as after a restart. */
    @Test
    fun aPublishedPictureIsShownOnTheAgentsPage() {
        openAgents("c5".repeat(32) to listOf(AGENT), setUp = { publishPicture() }) {
            AgentDetailsRoute(state, AGENT, onOpenChat = {}, onBack = {})
        }
        composeRule.waitUntil(WAIT_MS) { PICTURE in fetchedUrls }
    }

    /** A chat whose rights could not be read says so, and the page's Retry reads them again. */
    @Test
    fun aFailedReadOfRightsIsShownAndTriedAgain() {
        val chat = "ca".repeat(32)
        completeList = listOf(chat)
        timeline.failingSenders += AGENT
        openAgents(chat to listOf(AGENT), setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) }) {
            AgentDetailsRoute(state, AGENT, onOpenChat = {}, onBack = {})
        }
        composeRule.waitUntil(WAIT_MS) { shows("Unavailable") && exists(RETRY) }

        timeline.failingSenders -= AGENT
        composeRule.onNodeWithTag(RETRY).performClick()
        composeRule.waitUntil(WAIT_MS) { shows("Not reported") && !exists(RETRY) }
        assertFalse(shows("Unavailable"))
    }

    /** A shared chat beyond the loaded ones that is renamed on another device gets its new name on the open page. */
    @Test
    fun aRenamedOlderChatGetsItsNewNameOnTheOpenPage() {
        val chat = "ca".repeat(32)
        val older = "cb".repeat(32)
        rosters[older] = roster(AGENT)
        titles[older] = "Night shift"
        completeList = listOf(chat, older)
        openAgents(chat to listOf(AGENT), setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) }) {
            AgentPage()
        }
        composeRule.waitUntil(WAIT_MS) { shows("Night shift") }
        settle()

        titles[older] = "Release checks"
        composeRule.runOnIdle { controller.noteOffWindowChange(older) }
        composeRule.waitUntil(WAIT_MS) { shows("Release checks") }
        assertFalse(shows("Night shift"))
    }

    /** Retry at the end of a long page also reads the rights in the failed chats above it, which are off screen. */
    @Test
    fun retryReadsTheRightsInChatsThatAreOffScreen() {
        val chats = List(MANY_CHATS) { "%02x".format(0x10 + it).repeat(32) }
        chats.forEach { rosters[it] = roster(AGENT) }
        completeList = chats
        timeline.failingSenders += AGENT
        openAgents(chats.first() to listOf(AGENT), setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) }) {
            AgentPage()
        }
        composeRule.waitUntil(WAIT_MS) { shows("Unavailable") }
        settle()
        val top = chats.first { exists(chatRow(it)) }
        composeRule.onNodeWithTag("agent_details.list").performScrollToNode(hasTestTag(RETRY))
        settle()
        assertFalse("the first chat is off screen", exists(chatRow(top)))

        timeline.failingSenders -= AGENT
        val before = timeline.queries.size
        composeRule.onNodeWithTag(RETRY).performClick()
        composeRule.waitUntil(WAIT_MS) { timeline.queries.drop(before).any { it.groupIdHex == top } }
        composeRule.waitUntil(WAIT_MS) { !exists(RETRY) }
        assertFalse(exists(chatRow(top)))
    }

    /** A tap before the agent's public key is known opens its profile once the key is there, never an empty one. */
    @Test
    fun anEarlyTapOpensTheProfileOnceItsKeyIsKnown() {
        val arrival = CountDownLatch(1)
        val chat = "d2".repeat(32)
        openAgents(chat to listOf(PERSON), setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) }) {
            LaunchedEffect(Unit) {
                timeline.publicKeyOf = { id ->
                    arrival.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    "npub1${id.take(8)}"
                }
            }
            AgentDetailsRoute(state, PERSON, onOpenChat = {}, onBack = {})
        }
        composeRule.onNodeWithTag("agent_details.identity").performClick()
        settle()
        assertNull("nothing to show yet", state.pendingProfileNpub)

        arrival.countDown()
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            state.pendingProfileNpub != null
        }
        assertEquals("npub1${PERSON.take(8)}", state.pendingProfileNpub)
    }

    /** The profile that opens from an agent's page shows the badge, also when the badges had forgotten the agent. */
    @Test
    fun theProfileOfAnAgentTheBadgesForgotShowsItsBadge() {
        var profile by mutableStateOf(false)
        openAgents("dd".repeat(32) to listOf(AGENT)) {
            if (profile) {
                ProfileSheet(state, AGENT, onOpenGroup = { _, _ -> }, onStartGroup = {}, onDismiss = {})
            } else {
                AgentPage()
            }
        }
        composeRule.onNodeWithTag("agent_details.identity").performClick()
        composeRule.runOnIdle { profile = true }
        val badge = RuntimeEnvironment.getApplication().getString(R.string.agent_account_badge_label)
        composeRule.waitUntil(WAIT_MS) { !exists("agent_details.identity") && shows(badge) }
    }

    /** While the complete list cannot be read, another direct chat may say that a stopped agent runs again. */
    @Test
    fun aFailedChatListLeavesTheStateOpenInTheList() {
        completeList = null
        openStoppedAgent { AgentList() }
        composeRule.waitUntil(WAIT_MS) { exists(RETRY) }
        awaitReportOf(LOADED_DIRECT_CHAT)
        assertFalse(shows(OFFLINE))

        completeList = listOf(LOADED_DIRECT_CHAT, DIRECT_CHAT)
        composeRule.onNodeWithTag(RETRY).performClick()
        awaitReportOf(DIRECT_CHAT)
        assertFalse("the newer report counts", shows(OFFLINE))
    }

    /** The agent's own page waits for the same chats. */
    @Test
    fun aFailedChatListLeavesTheStateOpenOnThePage() {
        completeList = null
        openStoppedAgent { AgentPage() }
        composeRule.waitUntil(WAIT_MS) { exists(RETRY) }
        awaitReportOf(LOADED_DIRECT_CHAT)
        assertFalse(shows(OFFLINE))
    }

    /** A chat list that is only late leaves the state open too, and afterwards the newer report counts. */
    @Test
    fun aLateChatListLeavesTheStateOpenInTheList() = aLateChatListLeavesTheStateOpen { AgentList() }

    /** The agent's own page waits just as long. */
    @Test
    fun aLateChatListLeavesTheStateOpenOnThePage() = aLateChatListLeavesTheStateOpen { AgentPage() }

    /** Without another direct chat the complete list settles that the agent is offline. */
    @Test
    fun aStoppedAgentIsOfflineOnceTheChatListIsComplete() {
        completeList = listOf(LOADED_DIRECT_CHAT)
        openStoppedAgent { AgentList() }
        composeRule.waitUntil(WAIT_MS) { shows(OFFLINE) }
    }

    /** Another chat with the agent may hold a newer report, so the row makes no claim until that chat is read. */
    @Test
    fun anotherDirectChatTakesOfflineBackBeforeItIsRead() {
        completeList = listOf(LOADED_DIRECT_CHAT)
        openStoppedAgent { AgentList() }
        composeRule.waitUntil(WAIT_MS) { shows(OFFLINE) }

        val answer = CountDownLatch(1)
        timeline.heldSenders[AGENT] = answer
        composeRule.runOnIdle { controller.applyChatListRow(listedRow(DIRECT_CHAT).row) }
        composeRule.waitUntil(WAIT_MS) { !shows(OFFLINE) }
        answer.countDown()
        awaitReportOf(DIRECT_CHAT)
        assertFalse("the newer report counts", shows(OFFLINE))
    }

    /** An open list notices that a stopped agent was started again. */
    @Test
    fun anAgentThatRunsAgainIsNoLongerOfflineInTheList() = anAgentThatRunsAgainIsNoLongerOffline { AgentList() }

    /** The agent's own page notices it as well. */
    @Test
    fun anAgentThatRunsAgainIsNoLongerOfflineOnItsPage() = anAgentThatRunsAgainIsNoLongerOffline { AgentPage() }

    /** Keeps [content] open while a stopped agent reports that it runs. */
    private fun anAgentThatRunsAgainIsNoLongerOffline(content: @Composable () -> Unit) {
        completeList = listOf(LOADED_DIRECT_CHAT)
        openStoppedAgent(content)
        composeRule.waitUntil(WAIT_MS) { shows(OFFLINE) }

        val now = (System.currentTimeMillis() / 1_000).toInt()
        timeline.put(AgentHistoryRows().notice("running", at = now).copy(groupIdHex = LOADED_DIRECT_CHAT))
        composeRule.mainClock.advanceTimeBy(AGENT_READ_INTERVAL_MS)
        composeRule.waitUntil(WAIT_MS) { !shows(OFFLINE) }
    }

    /** Shows [content] before and after the complete list arrives, which holds a newer report than the loaded chat. */
    private fun aLateChatListLeavesTheStateOpen(content: @Composable () -> Unit) {
        val arrival = CompletableDeferred<Unit>()
        listArrival = arrival
        completeList = listOf(LOADED_DIRECT_CHAT, DIRECT_CHAT)
        openStoppedAgent(content)
        awaitReportOf(LOADED_DIRECT_CHAT)
        assertFalse(shows(OFFLINE))

        arrival.complete(Unit)
        awaitReportOf(DIRECT_CHAT)
        assertFalse("the newer report counts", shows(OFFLINE))
    }

    /** An accepted direct chat that the loaded part of the chat list does not hold still counts as trust. */
    @Test
    fun anAgentWithAnOlderDirectChatIsNotWarnedAboutInTheList() {
        openNamesakes { AgentList() }
        awaitRow(AGENT)
        composeRule.waitUntil(WAIT_MS) { warnings() > 0 }
        settle()
        assertEquals("only the agent without a direct chat is warned about", 1, warnings())
    }

    /** The agent's own page follows the same rule. */
    @Test
    fun anAgentWithAnOlderDirectChatIsNotWarnedAboutOnItsPage() {
        openNamesakes { AgentDetailsRoute(state, AGENT, onOpenChat = {}, onBack = {}) }
        composeRule.waitUntil(WAIT_MS) { exists("agent_details.chat.$DIRECT_CHAT") }
        composeRule.waitUntil(WAIT_MS) { warnings() == 0 }
        settle()
        assertEquals(0, warnings())
    }

    /** An agent's profile follows it as well, and still warns about the agent the user has no direct chat with. */
    @Test
    fun anAgentWithAnOlderDirectChatIsNotWarnedAboutInItsProfile() {
        var person by mutableStateOf(COPY)
        openNamesakes {
            ProfileSheet(state, person, onOpenGroup = { _, _ -> }, onStartGroup = {}, onDismiss = {})
        }
        composeRule.waitUntil(WAIT_MS) { warnings() == 1 }

        composeRule.runOnIdle { person = AGENT }
        composeRule.waitUntil(WAIT_MS) { warnings() == 0 }
        settle()
        assertEquals(0, warnings())
    }

    /** An unreadable block list takes no trust away in the profile either, as the agent is listed all the same. */
    @Test
    fun anAgentWithAnOlderDirectChatIsNotWarnedAboutInItsProfileWithoutABlockList() {
        var person by mutableStateOf(COPY)
        openNamesakes(blocksReadable = false) {
            ProfileSheet(state, person, onOpenGroup = { _, _ -> }, onStartGroup = {}, onDismiss = {})
        }
        composeRule.waitUntil(WAIT_MS) { !state.runtimeMirrors.blocks.available && warnings() == 1 }

        composeRule.runOnIdle { person = AGENT }
        composeRule.waitUntil(WAIT_MS) { warnings() == 0 }
        settle()
        assertEquals(0, warnings())
    }

    /**
     * Shows [content] for three agents with one name. The user marked [PERSON]; [COPY] is only in a group with it, and
     * [AGENT] only in a direct chat that the complete list holds.
     */
    private fun openNamesakes(
        blocksReadable: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        val group = "c8".repeat(32)
        rosters[DIRECT_CHAT] = roster(AGENT)
        completeList = listOf(group, DIRECT_CHAT)
        openAgents(
            group to listOf(PERSON, COPY),
            older = DIRECT_CHAT,
            setUp = {
                if (!blocksReadable) runtimeMirrors.blocks.bind(ACCOUNT) { error("read failed") }
                val all = AGENTS + COPY
                knownAgentAccountsStore.rememberAll(ACCOUNT, all)
                all.forEach {
                    profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(it, null, "Claude", null))
                    profiles.nostrEntityAccountIds.put(it, it, rememberMisses = false)
                }
                myAgentsStore.setMine(checkNotNull(settingOwner()), PERSON, mine = true)
            },
        ) { WithLookalikes(content) }
    }

    /**
     * The user marked [PERSON] and shares no chat with it any more, so nothing on screen loads its name. [COPY], who
     * has the same name, is warned about all the same.
     */
    @Test
    fun aCopyOfAMarkedAgentWithoutASharedChatIsWarnedAbout() {
        storedNames = mapOf(PERSON to "Claude", COPY to "Claude")
        openAgents(
            "cf".repeat(32) to listOf(COPY),
            setUp = {
                knownAgentAccountsStore.rememberAll(ACCOUNT, setOf(COPY))
                listOf(PERSON, COPY).forEach { profiles.nostrEntityAccountIds.put(it, it, rememberMisses = false) }
                myAgentsStore.setMine(checkNotNull(settingOwner()), PERSON, mine = true)
            },
        ) { WithLookalikes { AgentList() } }
        composeRule.waitUntil(WAIT_MS) { warnings() == 1 }
    }

    /** Shows [content] with lookalike warnings for a user who follows nobody. */
    @Composable
    private fun WithLookalikes(content: @Composable () -> Unit) {
        val nobody = FollowedPeople.of(emptyList(), AgentRecordingFixtures.VIEWER_ID, ACCOUNT)
        CompositionLocalProvider(LocalFollowedPeople provides nobody) { ProvideLookalikeRows(state, content = content) }
    }

    /** How many rows carry the lookalike warning. */
    private fun warnings(): Int = count("Similar name")

    /** Whether [text] is on screen. */
    private fun shows(text: String) = count(text) > 0

    /** How many nodes say [text], alone or in a longer line. */
    private fun count(text: String): Int {
        val nodes = composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
        return nodes.fetchSemanticsNodes().size
    }

    /** Opens the list for [chat] with a person who sent one ordinary message, and waits until it was looked at. */
    private fun openListWithOneMessage(chat: String) {
        timeline.put(AgentHistoryRows().messages(count = 1, from = 200).single())
        openAgents(chat to listOf(AGENT))
        composeRule.waitUntil(WAIT_MS) { probes().size == 1 }
        settle()
    }

    /**
     * Shows [content] for a known agent that said in the loaded direct chat that it stopped, and later in the other
     * direct chat that it runs.
     */
    private fun openStoppedAgent(content: @Composable () -> Unit) {
        val now = (System.currentTimeMillis() / 1_000).toInt()
        timeline.separateChats = true
        timeline.put(AgentHistoryRows().notice("stopped", at = now - 60).copy(groupIdHex = LOADED_DIRECT_CHAT))
        timeline.put(AgentHistoryRows().notice("running", at = now).copy(groupIdHex = DIRECT_CHAT))
        rosters[DIRECT_CHAT] = roster(AGENT)
        openAgents(
            LOADED_DIRECT_CHAT to listOf(AGENT),
            older = DIRECT_CHAT,
            setUp = { knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS) },
            content = content,
        )
    }

    /** Waits until what the agent said in [chat] was looked up and shown. */
    private fun awaitReportOf(chat: String) {
        composeRule.waitUntil(WAIT_MS) { timeline.queries.any { it.groupIdHex == chat && it.sender == AGENT } }
        settle()
    }

    /** Lets work outside the main thread that already started show its result. */
    private fun settle() {
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
    }

    /** The reads that look for agents; the row of a found one reads its rights with larger pages. */
    private fun probes() = timeline.queries.filter { it.limit == 50u }

    /** Lets the known agent have a published picture, and records what is fetched. */
    private fun WhiteNoiseAppState.publishPicture() {
        knownAgentAccountsStore.rememberAll(ACCOUNT, AGENTS)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(AGENT, null, "Claude", PICTURE))
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            TINY_PNG
        }
    }

    /**
     * Shows [content], by default the list of agents, for an account with one [loaded] chat and its other members, and
     * an [older] chat that only the complete list holds.
     */
    private fun openAgents(
        loaded: Pair<String, List<String>>,
        older: String? = null,
        setUp: WhiteNoiseAppState.() -> Unit = {},
        content: @Composable () -> Unit = { AgentList() },
    ) {
        rosters[loaded.first] = roster(*loaded.second.toTypedArray())
        state = AgentTranscriptHarness().appState("Claude", timeline.marmot(), stored = storedNames)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listArrival?.await()
                    checkNotNull(completeList) { "read failed" }.map(::listedRow)
                },
            )
        controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT,
                        AgentRecordingFixtures.VIEWER_ID,
                        emptyList(),
                        listOfNotNull(older).map(::group),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotRetryDelay = { RETRY_DELAY_MS },
                memberSnapshotLoader = { _, id ->
                    check(!failingRosters.remove(id)) { "read failed" }
                    rosters.getValue(id)
                },
            )
        controller.applyChatListRow(listedRow(loaded.first).row)
        state.attachChatsController(controller)
        state.setUp()
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides rememberKnownAgentAccounts(state)) {
                WhiteNoiseTheme { content() }
            }
        }
    }

    /** A row of the chat list, where only [DIRECT_CHAT] and [LOADED_DIRECT_CHAT] are direct chats. */
    private fun listedRow(id: String): PresentedChatRowFfi {
        val title = titles[id] ?: id
        val plain = presentedRow(id)
        val listed =
            plain.copy(
                row = plain.row.copy(title = title, groupName = title),
                presentation = plain.presentation.copy(title = PresentationTextFfi.Literal(title)),
            )
        if (id != DIRECT_CHAT && id != LOADED_DIRECT_CHAT) return listed
        return listed.copy(row = listed.row.copy(conversationKind = ChatConversationKindFfi.DIRECT))
    }

    /** Only the agents of the AI agents page. */
    @Composable
    private fun AgentList() = AgentsFirstList(rememberAgentsSection(state) {}, rememberLazyListState()) {}

    /** Only the agent's own page. */
    @Composable
    private fun AgentPage() = AgentDetailsRoute(state, AGENT, onOpenChat = {}, onBack = {})

    /** Waits until the list shows [person]. */
    private fun awaitRow(person: String) = composeRule.waitUntil(WAIT_MS) { exists(row(person)) }

    /** Whether a node with [tag] is on screen. */
    private fun exists(tag: String) = composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    /** The tag of the row for [chat] on an agent's page. */
    private fun chatRow(chat: String) = "agent_details.chat.$chat"

    /** The tag of [person]'s row. */
    private fun row(person: String) = "ai_agents.agent.$person"

    /** The user and [others]. */
    private fun roster(vararg others: String): List<AppGroupMemberRecordFfi> {
        val self = member(AgentRecordingFixtures.VIEWER_ID, local = true)
        return listOf(self) + others.map { member(it, local = false) }
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val MANY_AGENTS_WAIT_MS = 60_000L
        const val SETTLE_MS = 500L
        const val MANY_PEOPLE = 45
        const val MANY_CHATS = 20

        /** Longer than any test waits, so only the list itself can read a failed chat again. */
        const val RETRY_DELAY_MS = 3_600_000L
        const val ACCOUNT = "alice"
        const val RETRY = "agents.retry"
        const val PICTURE = "https://profiles.example/claude.png"
        val AGENT = AgentRecordingFixtures.AGENT_ID

        /** Not a person the harness names, because that name would replace the one a test gives. */
        val PERSON = "55".repeat(32)
        val COPY = "44".repeat(32)
        val AGENTS = setOf(AGENT, PERSON)
        val DIRECT_CHAT = "c9".repeat(32)
        val LOADED_DIRECT_CHAT = "cd".repeat(32)
        const val OFFLINE = "Offline"

        /** A picture the loader can decode. */
        val TINY_PNG: ByteArray =
            ByteArrayOutputStream()
                .also {
                    Bitmap
                        .createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }.toByteArray()
    }
}
