package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AccountAttentionEntryFfi
import dev.ipf.marmotkit.AccountAttentionSnapshotFfi
import dev.ipf.marmotkit.AccountAttentionStateFfi
import dev.ipf.marmotkit.AccountAttentionTotalFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.whitenoise.android.ui.chats.ACTION_ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.ACTION_ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.chats.ACTION_SURVIVOR
import dev.ipf.whitenoise.android.ui.chats.ACTION_TARGET
import dev.ipf.whitenoise.android.ui.chats.OffWindowActionFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Which chat changes make the folders read MarmotKit again (#5946). [ACTION_SURVIVOR] is the one loaded chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatFolderRefreshTest {
    private val folderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val model = OffWindowActionFixture(TestScope(), Dispatchers.Main, nativeFolderReads = true)
    private var reads = 0
    private var attentionRevision = 0uL
    private var row = chatRow(ACTION_SURVIVOR).copy(hasUnread = true, unreadCount = 1uL)

    /** Keeps one folder current over one unread loaded chat, and forgets the reads its opening costs. */
    @Before
    fun openFolder() {
        model.chatListQueryIds = { _, _ ->
            reads += 1
            emptyList()
        }
        model.state.attachChatsController(model.controller)
        attention(unread = 1uL)
        show(row)
        watch(ChatFolderRule(pinnedOnly = true))
        settle()
        assertTrue("opening reads the folder", reads > 0)
        reads = 0
    }

    /** Ends the folder's collector and the controller's own work. */
    @After
    fun close() {
        folderScope.cancel()
        model.state.attachChatsController(null)
        model.controller.onCleared()
    }

    /** Ten messages in a chat that is already unread change no folder, so none is read. */
    @Test
    fun messagesInAnUnreadChatReadNoFolder() {
        repeat(10) { index -> receive(count = index + 2) }
        settle()
        assertEquals(0, reads)
        val item = model.controller.items.single()
        assertEquals(11uL, item.projection?.unreadCount)
    }

    /**
     * Messages streaming in for longer than the settle time read no folder, although the row is ahead of the totals
     * whenever the time runs out.
     */
    @Test
    fun streamingMessagesReadNoFolder() {
        repeat(30) { index ->
            receive(count = index + 2)
            pass(30)
        }
        settle()
        assertEquals(0, reads)
    }

    /** A message in a loaded chat that was marked unread by hand moves MarmotKit's totals and its row alike. */
    @Test
    fun aMessageInAChatMarkedUnreadReadsNoFolder() {
        row = row.copy(unreadCount = 0uL, manuallyMarkedUnread = true)
        show(row)
        attention(unread = 0uL, reminders = 1uL)
        settle()
        reads = 0
        receive(count = 1)
        settle()
        assertEquals(0, reads)
    }

    /** Every loaded-row change a folder can test or count reads the folders again. */
    @Test
    fun loadedChangesAFolderCanSeeReadAgain() {
        val changes =
            mapOf<String, (ChatListRowFfi) -> ChatListRowFfi>(
                "read" to { it.copy(hasUnread = false, unreadCount = 0uL) },
                "mention" to { it.copy(unreadMention = true, unreadMentionCount = 1uL) },
                "muted" to { it.copy(muted = true) },
                "pinned" to { it.copy(pinned = true, pinnedPosition = 0u) },
                "renamed" to { it.copy(title = "Renamed", groupName = "Renamed") },
                "archived" to { it.copy(archived = true) },
            )
        changes.forEach { (name, change) ->
            show(change(row))
            settle()
            assertTrue("$name reads the folders", reads > 0)
            show(row)
            settle()
            reads = 0
        }
    }

    /** A chat joining the loaded rows can match a folder, so the folders are read again. */
    @Test
    fun aChatEnteringTheLoadedRowsReadsAgain() {
        show(chatRow(ACTION_TARGET))
        settle()
        assertTrue(reads > 0)
    }

    /** A chat outside the loaded rows, read on another device, shows only in the account totals. */
    @Test
    fun anUnloadedChatReadElsewhereReadsAgain() {
        attention(unread = 4uL, conversations = 2uL)
        settle()
        assertTrue("three unread messages arrived outside the loaded rows", reads > 0)
        reads = 0
        attention(unread = 1uL)
        settle()
        assertTrue("they were read elsewhere", reads > 0)
    }

    /** An archive, mute or join outside the loaded rows is only announced as an event; a message there is not one. */
    @Test
    fun anUnloadedChatEventReadsAgainUnlessItIsAMessage() {
        projectionUpdated(ACTION_TARGET, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        projectionUpdated(ACTION_SURVIVOR, ChatListUpdateTriggerFfi.ARCHIVE_CHANGED)
        settle()
        assertEquals("the message moves the totals, and the loaded chat its own row", 0, reads)
        projectionUpdated(ACTION_TARGET, ChatListUpdateTriggerFfi.ARCHIVE_CHANGED)
        settle()
        assertTrue(reads > 0)
    }

    /** A chat archived outside the loaded rows is noticed while messages keep streaming into a loaded chat. */
    @Test
    fun anUnloadedChatEventShowsWhileMessagesStreamIn() {
        projectionUpdated(ACTION_TARGET, ChatListUpdateTriggerFfi.ARCHIVE_CHANGED)
        stream()
        assertTrue(reads > 0)
    }

    /** So is a chat read elsewhere, which moves only the account totals. */
    @Test
    fun anUnloadedChatReadElsewhereShowsWhileMessagesStreamIn() {
        attention(unread = 4uL, conversations = 2uL)
        settle()
        reads = 0
        attention(unread = 1uL)
        stream()
        assertTrue(reads > 0)
    }

    /**
     * A mute can run out with no row changing. The opened folder leaves out muted chats, so a message soon after a
     * read, which starts none itself, is caught up with within a minute even if no other follows.
     */
    @Test
    fun aMuteFolderCatchesUpWithTheLastMessage() {
        pass(10_000)
        receive(count = 2)
        settle()
        assertEquals("a message soon after a read starts none at once", 0, reads)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertTrue("the last message is caught up with", reads > 0)
        reads = 0
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
        assertEquals("a quiet list is not read again", 0, reads)
    }

    /** A folder that shows muted chats too has no expiry to catch up with. */
    @Test
    fun aFolderWithMutedChatsDoesNotCatchUp() {
        folderScope.coroutineContext.cancelChildren()
        watch(ChatFolderRule(pinnedOnly = true, includeMuted = true))
        settle()
        reads = 0
        receive(count = 2)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
        assertEquals(0, reads)
    }

    /** Starts keeping one folder with [rule] current. */
    private fun watch(rule: ChatFolderRule) {
        val query = requireNotNull(chatFolderQuery(rule, emptySet(), emptySet()))
        folderScope.launch { model.controller.keepFoldersCurrent(ACTION_ACCOUNT, mapOf("f" to query)) }
    }

    /** Messages arriving in the loaded chat for three seconds, never more than 50 ms apart. */
    private fun stream() =
        repeat(40) { index ->
            receive(count = index + 2)
            pass(30)
        }

    /** One message arriving in the loaded chat: its row first, then the account totals, as MarmotKit sends them. */
    private fun receive(count: Int) {
        val message = stateBChatPreview().copy(messageIdHex = "message-$count", timelineAt = count.toULong())
        row =
            row.copy(
                lastMessage = message,
                unreadCount = count.toULong(),
                activitySortAt = count.toULong(),
                updatedAt = count.toULong(),
            )
        show(row)
        pass(50)
        attention(unread = count.toULong())
    }

    /** Applies [value] as the loaded chat's newest row and publishes it. */
    private fun show(value: ChatListRowFfi) {
        model.controller.applyChatListRow(value)
        Snapshot.sendApplyNotifications()
    }

    /** Installs complete account totals. */
    private fun attention(
        unread: ULong,
        conversations: ULong = 1uL,
        reminders: ULong = 0uL,
    ) {
        val total = AccountAttentionTotalFfi(unread, 0uL, conversations, reminders)
        val entry = AccountAttentionEntryFfi(ACTION_ACCOUNT_ID, AccountAttentionStateFfi.Ready(total))
        attentionRevision += 1uL
        model.state.runtimeMirrors.attention.install(
            AccountAttentionSnapshotFfi("generation", attentionRevision, listOf(entry)),
        )
        Snapshot.sendApplyNotifications()
    }

    /** Delivers one MarmotKit projection event for [groupIdHex]. */
    private fun projectionUpdated(
        groupIdHex: String,
        trigger: ChatListUpdateTriggerFfi,
    ) = model.state.noteOffWindowChatEvent(
        MarmotEventFfi.ProjectionUpdated(
            RuntimeProjectionUpdateFfi(
                accountIdHex = ACTION_ACCOUNT_ID,
                accountLabel = ACTION_ACCOUNT,
                update = TimelineProjectionUpdateFfi(groupIdHex, emptyList(), emptyList(), null, trigger),
            ),
        ),
    )

    /** Runs everything due within two seconds. */
    private fun settle() = pass(2_000)

    /** Runs everything due within [millis], delivering state changes about once per frame, as the app does. */
    private fun pass(millis: Int) =
        repeat(millis / FRAME_MS) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS.toLong()))
            Snapshot.sendApplyNotifications()
        }

    private companion object {
        /** Divides every pause used here. */
        const val FRAME_MS = 10
    }
}
