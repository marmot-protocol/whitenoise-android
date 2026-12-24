package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Surface
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Settings pickers offer chats, and people from chats, that the loaded chat-list window does not hold. */
@RunWith(RobolectricTestRunner::class)
class SettingsAllChatsTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private var listReads = 0

    /** Stops controller scopes and removes the folders a test saved. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.chatFolderPreferences.clearAllForAccount(ACCOUNT_REF)
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** The folder form reads nothing; its chat picker then offers the older chat and can include it. */
    @Test
    fun folderChatPickerOffersAnOlderChatAndReadsOnlyWhenOpen() {
        val state = settingsState()
        renderFolder(state, folderId = null)
        composeRule.waitForIdle()
        assertEquals(0, listReads)

        folderNode("folder.includedChats").performClick()
        awaitTag("folder.choice.$OLDER")
        awaitTag("folder.choice.$LOADED")
        assertEquals(1, listReads)
        composeRule.onNodeWithTag("folder.choice.$OLDER").performClick()
        composeRule.waitForIdle()
        folderNode("folder.includedChats").assertTextContains("1")
    }

    /** An excluded older chat is listed as itself, not as an unavailable chat. */
    @Test
    fun anExcludedOlderChatIsListedAsItself() {
        val state = settingsState()
        val store = state.chatFolderPreferences
        val folderId = requireNotNull(store.createFolder(ACCOUNT_REF, "Work")).id
        assertTrue(store.excludeChat(ACCOUNT_REF, folderId, OLDER))
        renderFolder(state, folderId)

        folderNode("folder.excludedChats").performClick()
        awaitTag("folder.choice.$OLDER")
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithText(text(R.string.folder_excluded_unavailable_chat)).isEmpty()
        }
    }

    /** The notification profile's chat picker offers the older chat. */
    @Test
    fun notificationProfileOffersAnOlderChat() {
        renderNotificationProfile(settingsState())
        assertEquals(0, listReads)

        composeRule.onNodeWithTag("notification-profile.chats").performScrollTo().performClick()
        awaitTag("notification-profile.choice.$OLDER")
        awaitTag("notification-profile.choice.$LOADED")
    }

    /** The notification profile's people picker offers a member of the older chat once its members are read. */
    @Test
    fun notificationProfileOffersAPersonFromAnOlderChat() {
        val olderRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        renderNotificationProfile(settingsState(olderRoster = olderRoster::await))

        composeRule.onNodeWithTag("notification-profile.people").performScrollTo().performClick()
        awaitTag("notification-profile.person.$PEER_A")
        assertTrue(composeRule.onAllNodesWithTag("notification-profile.person.$PEER_B").isEmpty())
        olderRoster.complete(roster(PEER_B))
        awaitTag("notification-profile.person.$PEER_B")
    }

    /** A folder rule's People page offers a member of the older chat. */
    @Test
    fun folderPeopleConditionOffersAPersonFromAnOlderChat() {
        val state = settingsState()
        composeRule.setUiOtherContent {
            Surface {
                SmartFolderPeopleConditionPage(
                    initial = SmartFolderFilter.Condition(FolderField.PARTICIPANTS, FolderMode.ANY_OF),
                    people = FolderPeople(emptyList(), state) { null },
                    onDismiss = {},
                    onRemove = null,
                    onDone = {},
                )
            }
        }
        composeRule.waitUntil(WAIT_MS) {
            runCatching {
                composeRule.onNodeWithTag(SMART_FOLDER_PEOPLE_PAGE_TAG).assertExists()
                listReads == 1 && state.chatsController?.hasMemberSnapshot(OLDER) == true
            }.getOrDefault(false)
        }
        composeRule.waitForIdle()
        composeRule.onNode(hasTestTag("entity.choice.$PEER_B")).performScrollTo().assertExists()
    }

    /** A rule about someone outside the loaded chats is summarized with their name, not the start of their key. */
    @Test
    fun aRuleNamesAPersonOutsideTheLoadedChats() {
        val state = settingsState()
        val named = FolderPeople(emptyList(), state) { null }.named(listOf(PEER_B)).single()
        assertEquals(PEER_B, named.id)
        assertEquals(state.displayName(PEER_B), named.title)
    }

    /** A failed read keeps the loaded chats selectable. */
    @Test
    fun aFailedReadKeepsTheLoadedChats() {
        val state = settingsState(presented = { error("read failed") })
        assertEquals(listOf(LOADED), collectChats(state) { listReads > 0 })
    }

    /** While the chat list still belongs to the previous account, its older chats are not offered. */
    @Test
    fun anotherAccountsOlderChatsAreNotOffered() {
        val state = settingsState(activeAccountRef = OTHER_REF)
        assertEquals(listOf(LOADED), collectChats(state) { listReads > 0 })
    }

    /** Renders [rememberAllAccountChats] until [settled] and returns the ids it lists. */
    private fun collectChats(
        state: WhiteNoiseAppState,
        settled: () -> Boolean,
    ): List<String> {
        var latest = emptyList<ChatListItem>()
        composeRule.setContent { latest = rememberAllAccountChats(state) }
        composeRule.waitUntil(WAIT_MS) { settled() }
        composeRule.waitForIdle()
        return latest.map { it.group.groupIdHex }
    }

    /** Opens the folder editor, for a new folder when [folderId] is null. */
    private fun renderFolder(
        state: WhiteNoiseAppState,
        folderId: String?,
    ) {
        composeRule.setUiOtherContent {
            Surface { ChatFolderEditScreen(state, ACCOUNT_REF, folderId, onClose = {}) }
        }
        composeRule.waitForIdle()
    }

    /** Opens the editor for a new notification profile. */
    private fun renderNotificationProfile(state: WhiteNoiseAppState) {
        composeRule.setUiOtherContent {
            Surface { NotificationProfileEditScreen(state, profileId = null, onClose = {}) }
        }
        composeRule.waitForIdle()
    }

    /** Scrolls the folder editor to [tag] and returns that node. */
    private fun folderNode(tag: String): SemanticsNodeInteraction {
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag(tag))
        return composeRule.onNodeWithTag(tag)
    }

    /** Waits until a node with [tag] is on screen. */
    private fun awaitTag(tag: String) = composeRule.waitUntil(WAIT_MS) { !composeRule.onAllNodesWithTag(tag).isEmpty() }

    private fun SemanticsNodeInteractionCollection.isEmpty() = fetchSemanticsNodes().isEmpty()

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    /** One loaded group with [PEER_A] and one older group with [PEER_B] that only the complete list holds. */
    private fun settingsState(
        activeAccountRef: String = ACCOUNT_REF,
        olderRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_B) },
        presented: () -> List<PresentedChatRowFfi> = { listOf(presentedRow(LOADED), presentedRow(OLDER)) },
    ): WhiteNoiseAppState {
        val state =
            emptyAppState(
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, OTHER_HEX)),
                activeAccountRef = activeAccountRef,
            ).also(states::add)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listReads++
                    presented()
                },
            )
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(group(OLDER)),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, _ -> olderRoster() },
            ).also(controllers::add)
        controller.applyChatListRow(chatRow(LOADED))
        controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        // The list publishes after a delay on the main looper, which nothing advances here.
        controller.recompute(scheduleBackgroundEnrichment = false)
        assertEquals(listOf(LOADED), state.chatListItems.map { it.group.groupIdHex })
        return state
    }

    /** The account itself and [peer]. */
    private fun roster(peer: String) = listOf(member(ACCOUNT_HEX, local = true), member(peer, local = false))

    private companion object {
        const val WAIT_MS = 5_000L
        const val OTHER_REF = "bob"
        val OTHER_HEX = "b0".repeat(32)
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
    }
}
