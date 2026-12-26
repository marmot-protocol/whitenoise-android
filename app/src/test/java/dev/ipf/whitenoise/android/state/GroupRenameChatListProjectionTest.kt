package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.applyChatListSearchAndFilter
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.core.chatRowTitle
import dev.ipf.whitenoise.android.ui.conversation.conversationLiveHeaderTitle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** #2696: a committed rename reaches every chat-list projection at once and no stale snapshot undoes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class GroupRenameChatListProjectionTest {
    /** The conversation and every chat-list projection show the new name before any subscription event. */
    @Test
    fun successfulRenameUpdatesEveryProjectionImmediately() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, "described"))
            assertEquals(NEW_NAME, conversation.group.name)
            assertEquals(NEW_NAME, conversation.title())
            flushChatListRecompute()
            val item = chats.items.single()
            assertEquals(NEW_NAME, chatListItemDisplayTitle(item, appState, GroupTitleCopy.Default))
            assertEquals(NEW_NAME, item.sanitizedNamedTitle)
            assertEquals(listOf(item.id), sortChatListItems(chats.items).map { it.id })
            assertEquals(
                listOf(item.id),
                searchDefaultCopy(chats.items, "Saturday", appState).map { it.id },
            )
            assertTrue(searchDefaultCopy(chats.items, OLD_NAME, appState).isEmpty())
            chats.onCleared()
        }

    /** While MDK holds a rename, only the drawn titles are new, and a snapshot from before it changes nothing. */
    @Test
    fun aHeldRenameIsShownWithoutTouchingTheConfirmedGroup() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val held = CompletableDeferred<Unit>()
            val conversation = conversationController(appState) { _, _, _, _ -> held.await() }
            conversation.openGroupEdit().run {
                name.setTextAndPlaceCursorAtEnd(NEW_NAME)
                description.setTextAndPlaceCursorAtEnd("described")
                conversation.saveGroupEdit(this)
            }
            flushChatListRecompute()
            conversation.applyGroupStateForTest(group(name = OLD_NAME))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            flushChatListRecompute()

            val item = chats.items.single()
            assertEquals(NEW_NAME, chatRowTitle(item, appState, GroupTitleCopy.Default))
            assertEquals(NEW_NAME, conversationLiveHeaderTitle(appState, conversation, GroupTitleCopy.Default))
            assertEquals("described", conversation.presentedDescription)
            assertEquals(OLD_NAME, conversation.group.name)
            assertEquals(OLD_NAME, item.group.name)

            held.completeExceptionally(IllegalStateException("refused"))
            flushChatListRecompute()
            assertEquals(OLD_NAME, chatRowTitle(chats.items.single(), appState, GroupTitleCopy.Default))
            assertEquals(OLD_NAME, conversationLiveHeaderTitle(appState, conversation, GroupTitleCopy.Default))
            assertEquals("", conversation.presentedDescription)
            chats.onCleared()
        }

    /** Erasing only the description sends an explicit empty description, the native clear, and keeps the name. */
    @Test
    fun clearingTheDescriptionSendsAnExplicitEmptyValue() =
        runBlocking {
            val appState = testAppState()
            val sent = mutableListOf<Pair<String?, String?>>()
            val conversation =
                conversationController(appState, description = "old details") { _, _, name, description ->
                    sent += name to description
                }
            assertTrue(conversation.updateGroupProfile(" $OLD_NAME ", "   "))
            assertEquals(listOf<Pair<String?, String?>>(null to ""), sent)
            assertEquals("", conversation.group.description)
            assertEquals(OLD_NAME, conversation.group.name)
        }

    /** A pre-clear snapshot in flight cannot restore the cleared description; a newer description still wins. */
    @Test
    fun staleSnapshotCannotRestoreAClearedDescription() =
        runBlocking {
            val appState = testAppState()
            val conversation = conversationController(appState, description = "old details")
            assertTrue(conversation.updateGroupProfile(OLD_NAME, ""))
            conversation.applyGroupStateForTest(group(name = OLD_NAME).copy(description = "old details"))
            assertEquals("", conversation.group.description)
            conversation.applyGroupStateForTest(group(name = OLD_NAME).copy(description = "newer details"))
            assertEquals("newer details", conversation.group.description)
        }

    /** A rename leaves the untouched description null, so MDK keeps the canonical one instead of this projection's. */
    @Test
    fun renameLeavesTheUntouchedDescriptionToNativeState() =
        runBlocking {
            val appState = testAppState()
            val sent = mutableListOf<Pair<String?, String?>>()
            val conversation =
                conversationController(appState) { _, _, name, description -> sent += name to description }
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            assertEquals(listOf<Pair<String?, String?>>(NEW_NAME to null), sent)
        }

    /** Erasing both fields clears both: MDK accepts an empty group name and description. */
    @Test
    fun clearingBothFieldsSendsTwoExplicitClears() =
        runBlocking {
            val appState = testAppState()
            val sent = mutableListOf<Pair<String?, String?>>()
            val conversation =
                conversationController(appState, description = "old details") { _, _, name, description ->
                    sent += name to description
                }
            assertTrue(conversation.updateGroupProfile("", ""))
            assertEquals(listOf<Pair<String?, String?>>("" to ""), sent)
            assertEquals("", conversation.group.name)
            assertEquals("", conversation.group.description)
        }

    /** A rename leaves a description another admin changed while the editor was open. */
    @Test
    fun renameKeepsADescriptionChangedWhileTheEditorWasOpen() =
        runBlocking {
            val appState = testAppState()
            val sent = mutableListOf<Pair<String?, String?>>()
            val conversation =
                conversationController(appState, description = "set by another admin") { _, _, name, description ->
                    sent += name to description
                }
            assertTrue(conversation.updateGroupProfile(NEW_NAME, "", openedName = OLD_NAME, openedDescription = ""))
            assertEquals(listOf<Pair<String?, String?>>(NEW_NAME to null), sent)
            assertEquals("set by another admin", conversation.group.description)
        }

    /** Saving without a change makes no native call. */
    @Test
    fun unchangedProfileMakesNoNativeCall() =
        runBlocking {
            val appState = testAppState()
            var calls = 0
            val conversation = conversationController(appState, description = "same") { _, _, _, _ -> calls += 1 }
            assertTrue(conversation.updateGroupProfile(OLD_NAME, "same"))
            assertEquals(0, calls)
        }

    /** A folder scoped to this chat, and the archived list, both carry the new name. */
    @Test
    fun renameReachesFolderAndArchivedProjections() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            flushChatListRecompute()
            val folderScoped =
                applyChatListSearchAndFilter(
                    source = chats.items,
                    rawQuery = "",
                    appState = appState,
                    titleCopy = GroupTitleCopy.Default,
                    messageCopy = MessageTextCopy.Default,
                    folderChatIds = setOf(GROUP_ID.lowercase()),
                )
            assertEquals(NEW_NAME, chatListItemDisplayTitle(folderScoped.single(), appState, GroupTitleCopy.Default))
            chats.applyChatListRow(row(groupName = NEW_NAME).copy(archived = true))
            flushChatListRecompute()
            assertEquals(
                NEW_NAME,
                chatListItemDisplayTitle(chats.archivedItems.single(), appState, GroupTitleCopy.Default),
            )
            chats.onCleared()
        }

    /** A roster has no profile fields of its own and must not acknowledge an edit before native readback. */
    @Test
    fun memberAndManagementRefreshKeepLocalProfileUntilANewerRemoteEdit() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val self = listOf(ACCOUNT_ID)
            val fixture = testGroupMutationResult(self, self, ACCOUNT_ID, ACCOUNT_REF)
            val old = group(OLD_NAME).copy(description = "Old details")
            val mlsState = fixture.details.mlsState.copy(groupIdHex = GROUP_ID)
            val details = fixture.details.copy(group = old, mlsState = mlsState)
            var snapshot = GroupConversationSnapshotFfi(details, fixture.managementState)
            val conversation =
                ConversationController(
                    appState = appState,
                    initialGroup = old,
                    groupProfileUpdater = { _, _, _, _ -> },
                    groupSnapshotReader = { _, _ -> snapshot },
                    groupRosterReader = { _, _ ->
                        GroupRosterFfi(
                            groupIdHex = GROUP_ID,
                            members = details.members,
                            epoch = 1uL,
                            rosterRevision = 1uL,
                            selfMembership = old.selfMembership,
                            memberCount = 1u,
                            lifecycleState = details.mlsState.lifecycleState,
                        )
                    },
                )
            assertTrue(conversation.updateGroupProfile(NEW_NAME, "New details"))
            conversation.refreshMembers()
            assertTrue(conversation.membersVerified)
            assertTrue(conversation.refreshManagementState())
            assertProfile(conversation, chats, NEW_NAME, "New details")
            assertEquals(snapshot.managementState, conversation.managementState)

            val saved = conversation.group
            snapshot = snapshot.copy(details = details.copy(group = saved))
            assertTrue(conversation.refreshManagementState())
            conversation.applyGroupStateForTest(old)
            conversation.refreshMembers()
            assertProfile(conversation, chats, NEW_NAME, "New details")

            // After stream agreement even an intentional remote revert must win.
            conversation.applyGroupStateForTest(saved)
            conversation.applyGroupStateForTest(old)
            conversation.refreshMembers()
            assertProfile(conversation, chats, OLD_NAME, "Old details")

            // A different remote edit can also supersede a fresh save before stream agreement.
            assertTrue(conversation.updateGroupProfile(NEW_NAME, "New details"))
            val remote = old.copy(name = REMOTE_NAME, description = "Remote details")
            snapshot = snapshot.copy(details = details.copy(group = remote))
            assertTrue(conversation.refreshManagementState())
            assertProfile(conversation, chats, REMOTE_NAME, "Remote details")
            chats.onCleared()
        }

    /** Checks both surfaces after the chat list has projected the latest conversation update. */
    private fun assertProfile(
        conversation: ConversationController,
        chats: ChatsController,
        name: String,
        description: String,
    ) {
        flushChatListRecompute()
        assertEquals(name, conversation.group.name)
        assertEquals(description, conversation.group.description)
        val projected = chats.items.single().group
        assertEquals(name, projected.name)
        assertEquals(description, projected.description)
    }

    /** A pre-rename snapshot still in flight cannot restore the old name in either surface. */
    @Test
    fun staleSubscriptionSnapshotCannotUndoTheRename() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            conversation.applyGroupStateForTest(group(name = OLD_NAME))
            flushChatListRecompute()
            assertEquals(NEW_NAME, conversation.group.name)
            assertEquals(NEW_NAME, chatListItemDisplayTitle(chats.items.single(), appState, GroupTitleCopy.Default))
            chats.onCleared()
        }

    /** When the save's own update arrives before the save returns, another admin's change back is still shown. */
    @Test
    fun remoteChangeBackAfterTheSaveWasAlreadyDeliveredIsShown() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val old = group(OLD_NAME).copy(description = "Old details")
            val saved = group(NEW_NAME).copy(description = "New details")
            lateinit var conversation: ConversationController
            conversation =
                conversationController(appState, description = old.description) { _, _, _, _ ->
                    conversation.applyGroupStateForTest(saved)
                }
            conversation.applyGroupStateForTest(old)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, "New details"))
            assertProfile(conversation, chats, NEW_NAME, "New details")

            chats.applyChatListRow(row(groupName = NEW_NAME))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            chats.foldGroupRecordForTest(old)
            conversation.applyGroupStateForTest(old)
            assertProfile(conversation, chats, OLD_NAME, "Old details")
            chats.onCleared()
        }

    /** A genuinely newer authoritative name still replaces the local one. */
    @Test
    fun newerAuthoritativeRenameStillWins() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            chats.applyChatListRow(row(groupName = REMOTE_NAME))
            conversation.applyGroupStateForTest(group(name = REMOTE_NAME))
            flushChatListRecompute()
            assertEquals(REMOTE_NAME, conversation.group.name)
            assertEquals(REMOTE_NAME, chatListItemDisplayTitle(chats.items.single(), appState, GroupTitleCopy.Default))
            chats.onCleared()
        }

    /** A rejected commit keeps the old name everywhere and emits no local chat-list update. */
    @Test
    fun failedRenameLeavesThePriorName() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState) { _, _, _, _ -> error("rejected") }
            assertFalse(conversation.updateGroupProfile(NEW_NAME, ""))
            flushChatListRecompute()
            assertEquals(OLD_NAME, conversation.group.name)
            assertEquals(OLD_NAME, chatListItemDisplayTitle(chats.items.single(), appState, GroupTitleCopy.Default))
            chats.onCleared()
        }

    /** Clearing the name drops the old title from the row, search and sort, even against a stale snapshot. */
    @Test
    fun clearedNameLeavesEveryChatListProjection() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            flushChatListRecompute()
            assertClearedEverywhere(chats, appState)
            chats.onCleared()
        }

    /** The subscription may fold the cleared record before the local projection runs. */
    @Test
    fun clearStillLandsWhenTheSubscriptionFoldsFirst() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            chats.foldGroupRecordForTest(group(name = ""))
            assertTrue(conversation.updateGroupProfile("", ""))
            flushChatListRecompute()
            assertClearedEverywhere(chats, appState)
            chats.onCleared()
        }

    /** A group snapshot still carrying the old name cannot restore it under the cleared row. */
    @Test
    fun staleGroupRecordCannotRestoreAClearedName() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.foldGroupRecordForTest(group(name = OLD_NAME))
            flushChatListRecompute()
            assertClearedEverywhere(chats, appState)
            chats.onCleared()
        }

    /** The chat-list row agreeing with the clear does not let a later pre-clear group record back in. */
    @Test
    fun staleGroupRecordAfterAnAgreeingRowCannotRestoreAClearedName() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.applyChatListRow(row(groupName = ""))
            chats.foldGroupRecordForTest(group(name = OLD_NAME))
            flushChatListRecompute()
            assertClearedEverywhere(chats, appState)
            chats.onCleared()
        }

    /** A clear delivered during the commit still fences a later pre-clear group record. */
    @Test
    fun clearDeliveredDuringTheCommitIsStillFenced() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            lateinit var conversation: ConversationController
            conversation =
                conversationController(appState) { _, _, _, _ ->
                    conversation.applyGroupStateForTest(group(name = ""))
                    chats.applyChatListRow(row(groupName = ""))
                    chats.foldGroupRecordForTest(group(name = ""))
                }
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.foldGroupRecordForTest(group(name = OLD_NAME))
            flushChatListRecompute()
            assertClearedEverywhere(chats, appState)
            chats.onCleared()
        }

    /** After both streams deliver the clear, a later restore of the old name is shown. */
    @Test
    fun remoteRestoreAfterBothStreamsAgreeIsShown() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.applyChatListRow(row(groupName = ""))
            chats.foldGroupRecordForTest(group(name = ""))
            chats.foldGroupRecordForTest(group(name = OLD_NAME))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            flushChatListRecompute()
            val item = chats.items.single()
            assertEquals(OLD_NAME, item.group.name)
            chats.onCleared()
        }

    /** A newer name on the group-record stream ends a clear's fence, so a later rename back is shown. */
    @Test
    fun newerGroupRecordEndsTheClearFence() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile("", ""))
            chats.applyChatListRow(row(groupName = ""))
            chats.foldGroupRecordForTest(group(name = NEW_NAME))
            chats.foldGroupRecordForTest(group(name = OLD_NAME))
            flushChatListRecompute()
            val item = chats.items.single()
            assertEquals(OLD_NAME, item.group.name)
            chats.onCleared()
        }

    /** A description-only save does not fence a name the subscription changed during the commit. */
    @Test
    fun descriptionSaveLeavesANameChangedDuringTheCommitUnfenced() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            lateinit var conversation: ConversationController
            conversation =
                conversationController(appState) { _, _, _, _ ->
                    conversation.applyGroupStateForTest(group(name = ""))
                }
            assertTrue(conversation.updateGroupProfile(OLD_NAME, "described"))
            chats.applyChatListRow(row(groupName = ""))
            chats.applyChatListRow(row(groupName = OLD_NAME))
            flushChatListRecompute()
            val item = chats.items.single()
            assertEquals(OLD_NAME, item.group.name)
            chats.onCleared()
        }

    /** A rejected clear leaves the existing description in place. */
    @Test
    fun failedClearLeavesTheDescription() =
        runBlocking {
            val appState = testAppState()
            val conversation =
                conversationController(
                    appState,
                    description = "Weekly plans",
                    updater = { _, _, _, _ -> error("rejected") },
                )
            assertFalse(conversation.updateGroupProfile(OLD_NAME, ""))
            assertEquals("Weekly plans", conversation.group.description)
        }

    /** The immediate patch is scoped to the account that renamed the group. */
    @Test
    fun renameDoesNotReachAnotherAccountsChatList() =
        runBlocking {
            val appState = testAppState()
            val otherAccountChats = seededChats(appState, accountRef = OTHER_ACCOUNT_REF)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            flushChatListRecompute()
            assertEquals(
                OLD_NAME,
                chatListItemDisplayTitle(otherAccountChats.items.single(), appState, GroupTitleCopy.Default),
            )
            otherAccountChats.onCleared()
        }

    /** After a restart the durable name restores normally and no stale row is resurrected. */
    @Test
    fun coldStartRestoresTheCommittedName() =
        runBlocking {
            val appState = testAppState()
            val chats = seededChats(appState)
            val conversation = conversationController(appState)
            assertTrue(conversation.updateGroupProfile(NEW_NAME, ""))
            chats.onCleared()
            val restarted = seededChats(appState, groupName = NEW_NAME)
            assertEquals(NEW_NAME, chatListItemDisplayTitle(restarted.items.single(), appState, GroupTitleCopy.Default))
            restarted.onCleared()
        }

    /** The single chat row no longer shows, titles or matches [OLD_NAME]. */
    private fun assertClearedEverywhere(
        chats: ChatsController,
        appState: WhiteNoiseAppState,
    ) {
        val item = chats.items.single()
        assertTrue(item.group.name.isBlank())
        assertEquals(null, item.sanitizedNamedTitle)
        assertTrue(chatListItemDisplayTitle(item, appState, GroupTitleCopy.Default) != OLD_NAME)
        assertTrue(searchDefaultCopy(chats.items, OLD_NAME, appState).isEmpty())
    }

    /** Searches [items] for [query] with the default English title and message copy. */
    private fun searchDefaultCopy(
        items: List<ChatListItem>,
        query: String,
        appState: WhiteNoiseAppState,
    ): List<ChatListItem> {
        val messageCopy = MessageTextCopy.Default
        return applyChatListSearchAndFilter(items, query, appState, GroupTitleCopy.Default, messageCopy)
    }

    /** Runs the chat list's one-frame recompute debounce so its projection is current. */
    private fun flushChatListRecompute() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RECOMPUTE_FLUSH_MS))
    }

    /** A chat list bound to [accountRef], already showing this group under its old name. */
    private fun seededChats(
        appState: WhiteNoiseAppState,
        accountRef: String = ACCOUNT_REF,
        groupName: String = OLD_NAME,
    ): ChatsController {
        val controller =
            ChatsController(
                appState = appState,
                initialAccountRef = accountRef,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        appState.attachChatsController(controller)
        controller.setChatListVisible(false)
        controller.applyChatListRow(row(groupName = groupName))
        controller.applyLocalGroupUpdate(group(name = groupName))
        controller.setChatListVisible(true)
        return controller
    }

    /** A conversation on this group whose profile commit is answered by [updater]. */
    private fun conversationController(
        appState: WhiteNoiseAppState,
        description: String = "",
        updater: suspend (String, String, String?, String?) -> Unit = { _, _, _, _ -> },
    ) = ConversationController(
        appState = appState,
        initialGroup = group(name = OLD_NAME).copy(description = description),
        groupProfileUpdater = updater,
    )

    /** One signed-in account plus a second label the rename must not reach. */
    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(StateBMemoryDrafts()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(account(ACCOUNT_REF, ACCOUNT_ID), account(OTHER_ACCOUNT_REF, OTHER_ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private fun account(
        label: String,
        accountIdHex: String,
    ) = stateBAccount(label, accountIdHex)

    /** An authoritative chat-list row whose prepared title matches its group name. */
    private fun row(groupName: String) =
        stateBChatRow().copy(
            groupIdHex = GROUP_ID,
            title = groupName,
            groupName = groupName,
            conversationCreatedAt = 1uL,
            activitySortAt = 1uL,
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    private fun group(name: String) =
        stateBGroupRecord().copy(
            groupIdHex = GROUP_ID,
            profilePresent = true,
            name = name,
            admins = listOf(ACCOUNT_ID),
            relays = emptyList(),
            nostrGroupIdHex = "03".repeat(32),
        )

    private companion object {
        const val RECOMPUTE_FLUSH_MS = 64L
        const val ACCOUNT_REF = "personal"
        const val OTHER_ACCOUNT_REF = "work"
        const val OLD_NAME = "Weekend plans"
        const val NEW_NAME = "Saturday hike"
        const val REMOTE_NAME = "Renamed elsewhere"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val OTHER_ACCOUNT_ID = "05" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
