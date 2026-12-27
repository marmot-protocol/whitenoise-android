package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSecureStore
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LoadedFolderOwner
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.ChatFolderManageItem
import dev.ipf.whitenoise.android.ui.settings.rememberChatFolderManageItems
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Settings counts and chat-list chips evaluate loaded rows on a worker, except an account's first page (#6474). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatFolderCountThreadingTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ChatsController

    /** Starts every case from an empty folder store and two accounts, the first one active. */
    @Before
    fun setUp() {
        listOf("whitenoise.chat_folders", ChatFolderSecureStore.SECURE_PREFERENCES_NAME).forEach { name ->
            context
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
        appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT, SELF), UiOtherFixtures.account(OTHER, OTHER_SELF)),
            )
        controller = ChatsController(appState)
        appState.attachChatsController(controller)
    }

    /** Releases the controller. */
    @After
    fun tearDown() = controller.onCleared()

    /** A Settings count over loaded rows never walks them past the first page on the main thread. */
    @Test
    fun settingsCountsNeverWalkRowsOnMain() {
        val folder = peopleFolder()
        val rows = MainWalkList(moreThanAPage())
        controller.items = rows
        var items: List<ChatFolderManageItem> = emptyList()
        composeRule.setContent { items = settingsItems() }
        awaitOnScreen { items.singleOrNull { it.id == folder }?.chatCount == rows.size }
        assertEquals("rows read past the first page on the main thread", 0, rows.mainReadsPastAPage.get())
    }

    /** A folder chip over loaded rows never walks them past the first page on the main thread. */
    @Test
    fun chipsNeverWalkRowsOnMain() {
        val folder = peopleFolder()
        val rows = MainWalkList(moreThanAPage() + chat("unread", unread = true))
        controller.items = rows
        var chips: List<ChatFolderChipModel> = emptyList()
        composeRule.setContent { chips = chipModels() }
        awaitOnScreen { chips.singleOrNull { it.folderId == folder }?.trailingCount == 1 }
        assertEquals("rows read past the first page on the main thread", 0, rows.mainReadsPastAPage.get())
    }

    /** The first frame with an account's first page of chats has their chips, and later rows are left to the worker. */
    @Test
    fun theFirstPagesChipsNeedNoWorker() {
        val folder = peopleFolder()
        val gate = CountDownLatch(1)
        var chips: List<ChatFolderChipModel> = emptyList()
        composeRule.setContent { chips = chipModels() }
        val counts = controller.folderMembership.loadedCounts
        awaitOnScreen { counts.latest(owner()).isNotEmpty() }
        composeRule.runOnIdle { controller.items = MainWalkList(listOf(chat("g1", unread = true)), gate) }
        composeRule.waitForIdle()
        assertEquals("chip while the worker is held", 1, chips.singleOrNull { it.folderId == folder }?.trailingCount)
        gate.countDown()
        awaitOnScreen { counts.hasCountedRows(owner()) }
        val later = MainWalkList(listOf(chat("g1", unread = true), chat("g2", unread = true)))
        composeRule.runOnIdle { controller.items = later }
        awaitOnScreen { chips.singleOrNull { it.folderId == folder }?.trailingCount == 2 }
        assertEquals("later rows walked on the main thread", 0, later.mainWalks.get())
    }

    /**
     * With more chats than the first page and the worker held, the first frame still has the chip of every populated
     * folder, also one whose only chat comes after that page, and so does the first frame after an account switch. A
     * folder that the worker then finds empty leaves.
     */
    @Test
    fun aLargeAccountsFirstFrameHasEveryPopulatedFolder() {
        val folders = listOf(ACCOUNT, OTHER).associateWith { peopleFolder(it) to peopleFolder(it, STRANGER) }
        val gate = CountDownLatch(1)
        val rows = { MainWalkList(List(PAGE + 50) { chat("g$it", peer = SELF) } + chat("late", unread = true), gate) }
        controller.boundAccountRef = ACCOUNT
        controller.items = rows()
        val seen = mutableListOf<Pair<String?, Set<String>>>()
        composeRule.setContent { seen += appState.activeAccountRef to chipModels().map { it.folderId }.toSet() }
        composeRule.waitForIdle()
        assertTrue("$ACCOUNT's first frame", folders.getValue(ACCOUNT).first in seen.first().second)
        val other = rows()
        composeRule.runOnIdle {
            controller.items = other
            controller.boundAccountRef = OTHER
            appState.replaceActiveAccountForTest(OTHER)
        }
        composeRule.waitForIdle()
        val switched = seen.first { it.first == OTHER }.second
        assertTrue("$OTHER's first frame", folders.getValue(OTHER).first in switched)
        gate.countDown()
        val (populated, empty) = folders.getValue(OTHER)
        awaitOnScreen { seen.last().second.let { populated in it && empty !in it } }
        assertEquals("rows read past the first page on the main thread", 0, other.mainReadsPastAPage.get())
    }

    /** An unread filter that leaves no chat neither lifts the bound on the counted rows nor keeps counting them here. */
    @Test
    fun anUnreadFilterWithNoMatchKeepsTheBound() {
        peopleFolder()
        val rows = MainWalkList(moreThanAPage())
        controller.items = rows
        composeRule.setContent { chipModels(matched = emptyList()) }
        awaitOnScreen { rows.workerWalks.get() > 0 }
        awaitOnScreen { rows.mainWalks.get() > 0 }
        Thread.sleep(SETTLE_MILLIS)
        composeRule.waitForIdle()
        assertEquals("rows read past the first page on the main thread", 0, rows.mainReadsPastAPage.get())
        val later = MainWalkList(moreThanAPage())
        composeRule.runOnIdle { controller.items = later }
        awaitOnScreen { later.workerWalks.get() > 0 }
        assertEquals("later rows walked on the main thread", 0, later.mainWalks.get())
    }

    /** While a new round runs, Settings and the chips keep the counts of the previous one. */
    @Test
    fun previousCountsStayUntilANewRoundEnds() {
        val folder = peopleFolder()
        controller.items = listOf(chat("g1", unread = true))
        val seen = mutableListOf<Pair<Int, Int?>>()
        composeRule.setContent {
            val settings = settingsItems().single { it.id == folder }
            val chip = chipModels().singleOrNull { it.folderId == folder }
            seen += settings.chatCount to chip?.trailingCount
        }
        awaitOnScreen { seen.lastOrNull() == 1 to 1 }
        seen.clear()
        val gate = CountDownLatch(1)
        val rows = MainWalkList(listOf(chat("g1", unread = true), chat("g2", unread = true)), gate)
        composeRule.runOnIdle { controller.items = rows }
        awaitOnScreen { rows.workerWalks.get() > 0 }
        composeRule.runOnIdle { assertTrue("only the previous counts show: $seen", seen.all { it == 1 to 1 }) }
        gate.countDown()
        awaitOnScreen { seen.lastOrNull() == 2 to 2 }
    }

    /** A count still running for one account shows neither during a switch nor after it, under a folder both have. */
    @Test
    fun aSwitchedAwayAccountsCountNeverShows() {
        val store = appState.chatFolderPreferences
        listOf(ACCOUNT, OTHER).forEach { account ->
            store.foldersFor(account)
            store.setFolderRule(account, GROUPS, ChatFolderRule(includeMemberPubkeys = setOf(PEER)))
        }
        controller.boundAccountRef = ACCOUNT
        val gate = CountDownLatch(1)
        val rows = MainWalkList(listOf(chat("g1", unread = true)), gate)
        controller.items = rows
        val seen = mutableListOf<Triple<String?, Int, Int?>>()
        composeRule.setContent {
            val settings = settingsItems().single { it.id == GROUPS }
            val chip = chipModels().singleOrNull { it.folderId == GROUPS }
            seen += Triple(appState.activeAccountRef, settings.chatCount, chip?.trailingCount)
        }
        awaitOnScreen { rows.workerWalks.get() > 0 }
        composeRule.runOnIdle { appState.replaceActiveAccountForTest(OTHER) }
        composeRule.waitForIdle()
        gate.countDown()
        composeRule.runOnIdle {
            controller.items = listOf(chat("g2"), chat("g3"))
            controller.boundAccountRef = OTHER
        }
        awaitOnScreen { seen.last() == Triple(OTHER, 2, 0) }
        val other = seen.filter { it.first == OTHER }
        assertTrue("the first account's count showed: $other", other.none { it.second == 1 || it.third == 1 })
    }

    /**
     * Reopening Settings shows the kept counts on its first frame without counting again, and reopening it after the
     * runtime was replaced shows only that nothing is counted yet, never the earlier runtime's count.
     */
    @Test
    fun reopeningReusesCountsOnlyWithinOneRuntime() {
        val folder = peopleFolder()
        val rows = MainWalkList(moreThanAPage())
        controller.items = rows
        var shown by mutableStateOf(true)
        val seen = mutableListOf<Pair<Int, Boolean>>()
        composeRule.setContent {
            if (shown) seen += settingsItems().single { it.id == folder }.let { it.chatCount to it.countPartial }
        }
        awaitOnScreen { seen.lastOrNull()?.first == rows.size }
        val exact = seen.last()
        val reopen = { change: () -> Unit ->
            composeRule.runOnIdle { shown = false }
            composeRule.waitForIdle()
            seen.clear()
            composeRule.runOnIdle {
                change()
                shown = true
            }
            composeRule.waitForIdle()
        }
        val walks = rows.workerWalks.get()
        reopen {}
        assertEquals("the first frame shows the kept count", exact, seen.first())
        Thread.sleep(SETTLE_MILLIS)
        composeRule.waitForIdle()
        assertEquals("unchanged rows are not walked again", walks, rows.workerWalks.get())

        reopen { appState.replaceRuntimeForTest() }
        assertEquals("only the first page is counted for the new runtime yet", 100 to true, seen.first())
        awaitOnScreen { seen.last() == exact }
    }

    /** Settings → Chat folders' rows for the active account. */
    @Composable
    private fun settingsItems(): List<ChatFolderManageItem> {
        val store by appState.chatFolderPreferences.state.collectAsState()
        val account = appState.activeAccountRef
        val folders = account?.let(appState.chatFolderPreferences::foldersFor).orEmpty()
        return rememberChatFolderManageItems(appState, account, folders, store, 0, TITLES)
    }

    /** The chat list's chips for the active account, with the active chats the unread filter [matched]. */
    @Composable
    private fun chipModels(matched: List<ChatListItem> = controller.items): List<ChatFolderChipModel> {
        val store by appState.chatFolderPreferences.state.collectAsState()
        val folders = rememberSearchFolderContext(appState, controller, TITLES, appState.activeAccountRef, matched)
        return rememberChatFolderChipModels(appState, controller, folders, store, selectedFolderId = null)
    }

    /** The active account in the current runtime. */
    private fun owner() = LoadedFolderOwner(ACCOUNT, appState.runtimeGeneration)

    /** Creates a folder of every chat of [account] with [peer], which MarmotKit has no native query for. */
    private fun peopleFolder(
        account: String = ACCOUNT,
        peer: String = PEER,
    ): String {
        val store = appState.chatFolderPreferences
        store.foldersFor(account)
        val rule = ChatFolderRule(includeMemberPubkeys = setOf(peer))
        return checkNotNull(store.commitFolderDraft(account, null, "People", "", emptySet(), rule)).id
    }

    /** Lets the screen recompose and the main looper run until [condition] holds. */
    private fun awaitOnScreen(condition: () -> Boolean) {
        repeat(500) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("screen condition did not hold", condition())
    }

    private companion object {
        const val ACCOUNT = "folder-count-account"
        const val OTHER = "other-folder-count-account"
        const val GROUPS = ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID

        /** Long enough for a wrongly started worker round to reach the rows. */
        const val SETTLE_MILLIS = 200L
        val SELF = "a".repeat(64)
        val PEER = "b".repeat(64)
        val OTHER_SELF = "c".repeat(64)
        val STRANGER = "d".repeat(64)
        val TITLES = GroupTitleCopy("", { "" }, "Group")

        /** More chats than the first page of the active and archived lists together. */
        fun moreThanAPage(): List<ChatListItem> = List(PAGE + 1) { chat("g$it") }

        /** A held group chat with [peer] in it. */
        fun chat(
            groupIdHex: String,
            unread: Boolean = false,
            peer: String = PEER,
        ): ChatListItem =
            ChatListItem(
                group = UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex"),
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = GroupMemberSnapshot(listOf(SELF, peer).map { StateRecords.groupMember(it) }),
                projection =
                    UiOtherFixtures
                        .chatListRow(groupIdHex, "Group $groupIdHex")
                        .copy(hasUnread = unread, unreadCount = if (unread) 1uL else 0uL),
            )
    }
}

/** The most chats an account's first frame may count on the main thread. */
private const val PAGE = 100

/** Publishes a new native runtime generation, as a restart does. */
@Suppress("UNCHECKED_CAST")
private fun WhiteNoiseAppState.replaceRuntimeForTest() {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
    val generation = field.apply { isAccessible = true }.get(this) as MutableState<Int>
    generation.value += 1
}

/**
 * Rows that count each walk by thread, and hold a worker's walk until [workerGate] opens. Compared by identity, so
 * state writes do not walk them.
 */
private class MainWalkList(
    private val rows: List<ChatListItem>,
    private val workerGate: CountDownLatch? = null,
) : AbstractList<ChatListItem>() {
    val mainWalks = AtomicInteger()
    val mainReadsPastAPage = AtomicInteger()
    val workerWalks = AtomicInteger()
    override val size: Int get() = rows.size

    /** Reads one row, counting the start of a walk. */
    override fun get(index: Int): ChatListItem {
        if (Looper.getMainLooper().isCurrentThread) {
            if (index == 0) mainWalks.incrementAndGet()
            if (index >= PAGE) mainReadsPastAPage.incrementAndGet()
        } else {
            if (index == 0) workerWalks.incrementAndGet()
            check(workerGate?.await(GATE_SECONDS, TimeUnit.SECONDS) ?: true) { "the gate never opened" }
        }
        return rows[index]
    }

    /** Identity only. */
    override fun equals(other: Any?): Boolean = this === other

    /** Identity only. */
    override fun hashCode(): Int = System.identityHashCode(this)

    private companion object {
        const val GATE_SECONDS = 30L
    }
}
