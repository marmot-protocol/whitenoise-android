package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.PresentationVersionFfi
import dev.ipf.marmotkit.PresentedChatListSnapshotFfi
import dev.ipf.marmotkit.PresentedChatListUpdateFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.ui.chats.ChatsScreen
import dev.ipf.whitenoise.android.ui.chats.chatListFilterChipTag
import dev.ipf.whitenoise.android.ui.chats.loadedRowFolderPending
import dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.navigation.mainShellFolderEffects
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.ChatFolderManageItem
import dev.ipf.whitenoise.android.ui.settings.rememberChatFolderManageItems
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * A folder MarmotKit cannot query natively (people, participants, an advanced title, or one past the query limits)
 * can only filter the rows the app holds, so the chat list reads every chat while it is selected (#6387). The
 * fixture's account holds more chats than one bounded 200-row window, with the folder's only match beyond it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatFolderCompleteSourceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var store: ChatFolderPreferences

    /** Starts every case from an empty folder store. */
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        listOf("whitenoise.chat_folders", ChatFolderSecureStore.SECURE_PREFERENCES_NAME).forEach { name ->
            context
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
        store = ChatFolderPreferences(context).also { it.foldersFor(ACCOUNT) }
    }

    /** People, participant, advanced title and over-limit folders read every chat, as a non-Recent sort does. */
    @Test
    fun foldersWithoutANativeQueryReadEveryChat() {
        val people = folder("People", ChatFolderRule(includeMemberPubkeys = setOf("ab".repeat(32))))
        val participants = folder("Participants", smart(FolderField.PARTICIPANTS, FolderMode.ANY_OF, "ab".repeat(32)))
        val title = folder("Title", smart(FolderField.TITLE, FolderMode.CONTAINS, "needle"))
        val oversized = folder("Oversized", rule = null, manual = (0..500).map { "%064x".format(it) }.toSet())
        val sorted = folder("Sorted", ChatFolderRule(pinnedOnly = true), sort = ChatFolderSort.NAME)
        listOf(people, participants, title, oversized, sorted).forEach { id ->
            assertTrue("$id must read every chat", store.folderNeedsCompleteChatList(ACCOUNT, id, HYDRATED))
        }
    }

    /**
     * A folder MarmotKit can query keeps the bounded windows, and so does one that waits only for pending sends to
     * hydrate, so the list does not switch sources twice while an account binds.
     */
    @Test
    fun nativeFoldersKeepTheBoundedWindows() {
        val keyword = folder("Keyword", ChatFolderRule(keyword = "needle"))
        val pending = folder("Pending", smart(FolderField.PENDING_SEND, FolderMode.PRESENT))
        assertFalse(store.folderNeedsCompleteChatList(ACCOUNT, keyword, HYDRATED))
        assertFalse(store.folderNeedsCompleteChatList(ACCOUNT, pending, SmartFolderAccountFacts.UNKNOWN))
        assertFalse(store.folderNeedsCompleteChatList(ACCOUNT, "deleted-folder", HYDRATED))
        assertEquals(emptySet<String>(), store.loadedRowFolderIds(ACCOUNT, SmartFolderAccountFacts.UNKNOWN))
    }

    /**
     * Only a selected folder that asked for every chat waits on it: an empty title folder shows loading while the held
     * rows stop short, and a pending-send folder still waiting to hydrate, which asked for nothing, does not.
     */
    @Test
    fun onlyFoldersThatAskedForEveryChatWaitForIt() {
        CompleteSourceFixture(needles = setOf(240)).use { fixture ->
            val titleFolder = fixture.folder("Needle")
            val pending = fixture.pendingSendFolder()
            fixture.start()
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            assertTrue(loadedRowFolderPending(fixture.appState, fixture.controller, titleFolder, ownRead = false))
            assertFalse(loadedRowFolderPending(fixture.appState, fixture.controller, pending, ownRead = false))
            assertFalse(loadedRowFolderPending(fixture.appState, fixture.controller, titleFolder, ownRead = true))
        }
    }

    /**
     * Selecting a People folder whose only chat sits past the first 200 chats switches the controller from the
     * bounded windows to the complete list, so the chat loads instead of the folder staying empty, and clearing
     * the folder returns to bounded windows and releases the complete list once.
     */
    @Test
    fun emptyFolderLoadsItsMatchBeyondTheBoundedWindows() {
        CompleteSourceFixture(needles = setOf(240)).use { fixture ->
            val people = fixture.peopleFolder()
            fixture.start()
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            assertEquals(emptySet<String>(), fixture.folderMatches(people))
            assertTrue("the bounded rows stop short of the account's end", fixture.controller.heldRowsPartial())

            fixture.select(people)
            awaitCompleteSourceCondition { fixture.controller.items.size == TOTAL_ROWS }
            assertEquals(setOf(rowId(240)), fixture.folderMatches(people))
            assertFalse(fixture.controller.heldRowsPartial())

            fixture.select(null)
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            awaitCompleteSourceCondition { fixture.completeReleases.get() == 1 }
            assertTrue(fixture.controller.heldRowsPartial())
        }
    }

    /**
     * A sparse folder whose first window adds one match and whose next 200 chats add none still reaches its match
     * past them once selected, instead of stalling on the pages that matched nothing.
     */
    @Test
    fun sparseFolderReachesMatchesPastPagesThatMatchedNothing() {
        CompleteSourceFixture(needles = setOf(10, 240)).use { fixture ->
            val sparse = fixture.folder("Sparse")
            fixture.start()
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            assertEquals(setOf(rowId(10)), fixture.folderMatches(sparse))
            fixture.select(sparse)
            awaitCompleteSourceCondition { fixture.controller.items.size == TOTAL_ROWS }
            assertEquals(setOf(rowId(10), rowId(240)), fixture.folderMatches(sparse))
        }
    }

    /**
     * On Chats, the empty title folder keeps its chip while older chats are unloaded. Selecting it shows loading, not
     * an empty folder, until the complete list's rows are shown, and then shows its match past the first 200 chats.
     */
    @Test
    fun emptyFolderKeepsItsChipAndShowsLoadingUntilEveryChatIsShown() {
        CompleteSourceFixture(needles = setOf(240), holdComplete = true).use { fixture ->
            val titleFolder = fixture.folder("Needle")
            fixture.appState.attachChatsController(fixture.controller)
            fixture.start()
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            var selected by mutableStateOf<String?>(null)
            composeRule.setUiOtherContent {
                val folderState by fixture.appState.chatFolderPreferences.state
                    .collectAsState()
                mainShellFolderEffects(fixture.appState, fixture.controller, ACCOUNT, folderState, selected)
                ChatsScreen(
                    fixture.appState,
                    fixture.controller,
                    {},
                    { _, _, _, _ -> },
                    selectedFolderId = selected,
                    onSelectFolder = { selected = it },
                )
            }
            composeRule.onNodeWithTag(chatListFilterChipTag(titleFolder)).assertExists()
            composeRule.runOnIdle { selected = titleFolder }
            awaitOnScreen { fixture.completeOpens.get() == 1 }
            composeRule.onNodeWithTag(FULL_SCREEN_LOADING_TEST_TAG).assertExists()
            fixture.releaseComplete()
            awaitOnScreen { fixture.controller.items.size == TOTAL_ROWS }
            composeRule.onNodeWithTag("chat.row.${rowId(240)}").assertExists()
            composeRule.onNodeWithTag(FULL_SCREEN_LOADING_TEST_TAG).assertDoesNotExist()
        }
    }

    /**
     * Settings → Chat folders makes the list read every chat while it counts a loaded-row folder, shows that count as
     * a lower bound until every chat is held, then counts the folder's chat past the first 200 exactly, and releases
     * the complete list when it leaves.
     */
    @Test
    fun settingsCountsReadEveryChatWhileShown() {
        CompleteSourceFixture(needles = setOf(240), holdComplete = true).use { fixture ->
            val titleFolder = fixture.folder("Needle")
            fixture.appState.attachChatsController(fixture.controller)
            fixture.start()
            awaitCompleteSourceCondition { fixture.controller.items.size == BOUNDED_ROWS }
            var shown by mutableStateOf(true)
            var items: List<ChatFolderManageItem> = emptyList()
            composeRule.setUiOtherContent { if (shown) items = fixture.manageItems() }
            awaitOnScreen { fixture.completeOpens.get() == 1 }
            composeRule.runOnIdle {
                val row = items.single { it.id == titleFolder }
                assertTrue(row.countPartial)
                assertEquals(0, row.chatCount)
                val others = items.filter { it.id != titleFolder }
                assertTrue("native folders keep exact counts", others.none { it.countPartial })
            }
            fixture.releaseComplete()
            awaitOnScreen { fixture.controller.items.size == TOTAL_ROWS }
            // The complete rows are counted on a worker, and the count stays a lower bound until then.
            awaitOnScreen { !items.single { it.id == titleFolder }.countPartial }
            composeRule.runOnIdle { assertEquals(1, items.single { it.id == titleFolder }.chatCount) }
            composeRule.runOnIdle { shown = false }
            awaitOnScreen { fixture.controller.items.size == BOUNDED_ROWS }
            awaitOnScreen { fixture.completeReleases.get() == 1 }
        }
    }

    /** Settings opened before the first rows counts a held-row folder as a lower bound until every chat is held. */
    @Test
    fun settingsCountsStayLowerBoundsBeforeTheFirstRows() {
        CompleteSourceFixture(needles = setOf(240), holdComplete = true).use { fixture ->
            val titleFolder = fixture.folder("Needle")
            fixture.appState.attachChatsController(fixture.controller)
            var items: List<ChatFolderManageItem> = emptyList()
            composeRule.setUiOtherContent { items = fixture.manageItems() }
            composeRule.runOnIdle {
                assertNull(fixture.controller.presentedChatListFrame)
                assertTrue("no rows are held yet", items.single { it.id == titleFolder }.countPartial)
            }
            fixture.start()
            awaitOnScreen { fixture.completeOpens.get() == 1 }
            composeRule.runOnIdle { assertTrue(items.single { it.id == titleFolder }.countPartial) }
            fixture.releaseComplete()
            awaitOnScreen { fixture.controller.items.size == TOTAL_ROWS }
            // The complete rows are counted on a worker, and the count stays a lower bound until then.
            awaitOnScreen { !items.single { it.id == titleFolder }.countPartial }
            composeRule.runOnIdle { assertEquals(1, items.single { it.id == titleFolder }.chatCount) }
        }
    }

    /** Settings → Chat folders' rows for the fixture's account. */
    @Composable
    private fun CompleteSourceFixture.manageItems(): List<ChatFolderManageItem> {
        val storeState by appState.chatFolderPreferences.state.collectAsState()
        val folders = appState.chatFolderPreferences.foldersFor(ACCOUNT)
        val titles = GroupTitleCopy("", { "" }, "Group")
        return rememberChatFolderManageItems(appState, ACCOUNT, folders, storeState, 0, titles)
    }

    /** Lets the screen recompose and the main looper run until [condition] holds, then lets the screen catch up. */
    private fun awaitOnScreen(condition: () -> Boolean) {
        repeat(250) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (condition()) {
                composeRule.waitForIdle()
                return
            }
            Thread.sleep(10)
        }
        throw AssertionError("Screen condition did not hold")
    }

    /** Creates a folder with [rule], [manual] members and [sort], returning its ID. */
    private fun folder(
        name: String,
        rule: ChatFolderRule?,
        manual: Set<String> = emptySet(),
        sort: ChatFolderSort? = null,
    ): String =
        requireNotNull(
            store.commitFolderDraft(ACCOUNT, null, name, "", manual, rule, sort = sort),
        ).id

    /** A one-condition advanced rule on [field]. */
    private fun smart(
        field: FolderField,
        mode: FolderMode,
        vararg values: String,
    ): ChatFolderRule =
        ChatFolderRule(
            smartFilter =
                SmartFolderCodec.encode(
                    SmartFolderFilter.Group(
                        children = listOf(SmartFolderFilter.Condition(field, mode, values.toSet())),
                    ),
                ),
        )

    private companion object {
        val HYDRATED = SmartFolderAccountFacts.of(emptyList())
    }
}

/** A chat row; a needle's presentation names [PEER], as a chat with that person does. */
private fun row(
    id: String,
    needle: Boolean,
): PresentedChatRowFfi =
    presentedRow(id).let { row ->
        if (needle) row.copy(presentation = row.presentation.copy(peerId = PEER)) else row
    }

/** The person a People folder follows. */
private val PEER = "b".repeat(64)

/** The fixture account every case binds. */
private const val ACCOUNT = "complete-source-fixture"

/** Chats in the fixture account: more than one bounded 200-row window holds. */
private const val TOTAL_ROWS = 250

/** Rows the bounded active window opens with, as MarmotKit's first page does. */
private const val BOUNDED_ROWS = 50

/** The fixture's row ID at [index]; rows in a folder's needle set carry "needle" in their title. */
private fun rowId(
    index: Int,
    needles: Set<Int> = setOf(index),
): String = if (index in needles) "needle-%03d".format(index) else "chat-%03d".format(index)

/**
 * One account of [TOTAL_ROWS] chats over a real controller bind. The bounded active window holds the first
 * [BOUNDED_ROWS] and reports more after them; the complete list holds them all.
 */
private class CompleteSourceFixture(
    needles: Set<Int>,
    holdComplete: Boolean = false,
) : AutoCloseable {
    val completeReleases = AtomicInteger()
    val completeOpens = AtomicInteger()
    private val completeGate = CompletableDeferred<Unit>().apply { if (!holdComplete) complete(Unit) }
    private val rows: List<PresentedChatRowFfi> = (0 until TOTAL_ROWS).map { row(rowId(it, needles), it in needles) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val account = ACCOUNT
    private val subscriptions =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, view ->
                val held = if (view == ChatListViewFfi.CHATS) rows.take(BOUNDED_ROWS) else emptyList()
                BoundedWindow(view, held, hasMoreAfter = view == ChatListViewFfi.CHATS)
            },
            openChats = { _, _ -> IdleGroups() },
            openPresentedChatList = {
                completeOpens.incrementAndGet()
                completeGate.await()
                completeList()
            },
        )
    val appState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { "complete-source-fixture-id" },
            accounts =
                listOf(AccountSummaryFfi(account, "complete-source-fixture-id", true, false, false, true, false)),
            activeAccountRef = account,
        ).also { it.liveSubscriptionOverrides.chatList = subscriptions }
    val controller = ChatsController(appState, account, { Long.MAX_VALUE }) { _, _ -> emptyList() }

    /** Runs the production bind. */
    fun start() {
        scope.launch { controller.bind(account) }
    }

    private val store get() = appState.chatFolderPreferences

    /** Creates a title folder matching "needle" and a native pinned folder beside it, returning the title folder. */
    fun folder(name: String): String {
        store.foldersFor(account)
        val condition = SmartFolderFilter.Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("needle"))
        val needle =
            ChatFolderRule(smartFilter = SmartFolderCodec.encode(SmartFolderFilter.Group(children = listOf(condition))))
        store.commitFolderDraft(account, null, "Pinned", "", emptySet(), ChatFolderRule(pinnedOnly = true))
        return requireNotNull(store.commitFolderDraft(account, null, name, "", emptySet(), needle)).id
    }

    /** Creates a folder of chats with unsent messages, returning its ID. */
    fun pendingSendFolder(): String {
        store.foldersFor(account)
        val condition = SmartFolderFilter.Condition(FolderField.PENDING_SEND, FolderMode.PRESENT, emptySet())
        val filter = SmartFolderCodec.encode(SmartFolderFilter.Group(children = listOf(condition)))
        val rule = ChatFolderRule(smartFilter = filter)
        return requireNotNull(store.commitFolderDraft(account, null, "Unsent", "", emptySet(), rule)).id
    }

    /** Creates a People folder following [PEER], returning its ID. */
    fun peopleFolder(): String {
        store.foldersFor(account)
        val rule = ChatFolderRule(includeMemberPubkeys = setOf(PEER))
        return requireNotNull(store.commitFolderDraft(account, null, "Friend", "", emptySet(), rule)).id
    }

    /** Selects [folderId] the way the shell does: the folder decides whether the list reads every chat. */
    fun select(folderId: String?) {
        val facts = SmartFolderAccountFacts.of(emptyList())
        val complete = folderId?.let { store.folderNeedsCompleteChatList(account, it, facts) } == true
        controller.folderSource.complete.value = complete
    }

    /** Lets a held complete-list open finish. */
    fun releaseComplete() {
        completeGate.complete(Unit)
    }

    /** The folder's matches over the controller's held rows, as the chat list evaluates a loaded-row folder. */
    fun folderMatches(folderId: String): Set<String> =
        chatFolderChatIds(
            items = controller.items + controller.archivedItems,
            manualChatIds = store.membershipFor(account, folderId),
            rule = store.folderRule(account, folderId),
            activeAccountIdHex = null,
            isMuted = { false },
            displayTitle = { it.group.groupIdHex },
        )

    /** Clears the controller and its scope. */
    override fun close() {
        completeGate.complete(Unit)
        controller.onCleared()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The complete list through the production adapter, live until released. */
    private fun completeList(): ChatListWindowHandle {
        val ended = CompletableDeferred<Unit>()
        val update =
            PresentedChatListUpdateFfi(
                subscriptionGeneration = "complete-source-fixture",
                sequence = 1uL,
                snapshot = PresentedChatListSnapshotFfi(rows, PresentationVersionFfi(byteArrayOf(), 0uL)),
            )
        return PresentedChatListWindowHandle(
            snapshotOnce = { update },
            nextUpdate = {
                ended.await()
                null
            },
            release = {
                completeReleases.incrementAndGet()
                ended.complete(Unit)
            },
        )
    }
}

/** A bounded window that holds [held] rows, reports [hasMoreAfter], and stays live until closed. */
private class BoundedWindow(
    view: ChatListViewFfi,
    held: List<PresentedChatRowFfi>,
    hasMoreAfter: Boolean,
) : ChatListWindowHandle {
    private val ended = CompletableDeferred<Unit>()
    private val frame =
        ChatListWindowSnapshotFfi(
            subscriptionGeneration = "complete-source-fixture",
            sequence = 0uL,
            view = view,
            rows = held,
            hasMoreBefore = false,
            hasMoreAfter = hasMoreAfter,
            anchor = ChatListAnchorOutcomeFfi.Top,
        )

    /** The bounded first page. */
    override fun snapshot(): ChatListWindowSnapshotFfi = frame

    /** Stays live until closed. */
    override suspend fun next(): ChatListWindowSnapshotFfi? {
        ended.await()
        return null
    }

    /** Keeps the first page, as a window that cannot move without an anchor does. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ) = frame

    /** Keeps the first page. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ) = frame

    /** Keeps the first page. */
    override suspend fun returnToTop(sequence: ULong) = frame

    /** Ends the stream. */
    override fun close() {
        ended.complete(Unit)
    }
}

/** A group stream with no records that stays live until closed. */
private class IdleGroups : ChatsSubscriptionHandle {
    private val ended = CompletableDeferred<Unit>()

    /** No groups. */
    override fun snapshot(): List<AppGroupRecordFfi> = emptyList()

    /** Stays live until closed. */
    override suspend fun next(): AppGroupRecordFfi? {
        ended.await()
        return null
    }

    /** Ends the stream. */
    override fun close() {
        ended.complete(Unit)
    }
}

/** Advances Android's main dispatcher until [condition] holds. */
private fun awaitCompleteSourceCondition(condition: () -> Boolean) {
    repeat(250) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (condition()) return
        Thread.sleep(10)
    }
    throw AssertionError("Complete-source condition did not hold")
}
