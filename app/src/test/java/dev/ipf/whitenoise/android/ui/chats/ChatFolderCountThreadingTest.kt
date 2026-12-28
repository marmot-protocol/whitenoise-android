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
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSecureStore
import dev.ipf.whitenoise.android.state.ChatListFrameMark
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LoadedFolderOwner
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.heldRowsMayMissChats
import dev.ipf.whitenoise.android.state.lifetimeWindows
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.ChatFolderManageItem
import dev.ipf.whitenoise.android.ui.settings.rememberChatFolderManageItems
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
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 1 }
        val later = MainWalkList(moreThanAPage() + List(2) { chat("unread$it", unread = true) })
        composeRule.runOnIdle { controller.items = later }
        awaitOnScreen { chips.singleOrNull { it.folderId == folder }?.trailingCount == 2 }
        assertEquals("rows read past the first page on the main thread", 0, later.mainReadsPastAPage.get())
    }

    /** A first worker result for older rows cannot replace the current first-page counts. */
    @Test
    fun firstWorkerResultKeepsNewerPageCountsVisible() {
        val folder = peopleFolder()
        val firstGate = CountDownLatch(1)
        val nextGate = CountDownLatch(1)
        val first = MainWalkList(listOf(chat("g1", unread = true)), firstGate)
        val next = MainWalkList(listOf(chat("g1", unread = true), chat("g2", unread = true)), nextGate)
        controller.items = first
        val seen = mutableListOf<Pair<Int, Int?>>()
        try {
            composeRule.setContent {
                val count = settingsItems().single { it.id == folder }.chatCount
                val chip = chipModels().singleOrNull { it.folderId == folder }
                seen += count to chip?.trailingCount
            }
            awaitOnScreen { first.workerWalks.get() > 0 && seen.lastOrNull() == 1 to 1 }
            composeRule.runOnIdle { controller.items = next }
            awaitOnScreen { seen.lastOrNull() == 2 to 2 }
            val newerPageFrame = composeRule.runOnIdle { seen.lastIndex }

            firstGate.countDown()
            awaitOnScreen { next.workerWalks.get() > 0 }
            composeRule.runOnIdle {
                assertTrue("older counts showed while waiting: $seen", seen.drop(newerPageFrame).all { it == 2 to 2 })
            }
            nextGate.countDown()
            val counts = controller.folderMembership.loadedCounts
            awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 2 }
            composeRule.runOnIdle { assertEquals(2 to 2, seen.last()) }
        } finally {
            firstGate.countDown()
            nextGate.countDown()
        }
    }

    /** An archive-only update leaves the first full People count ready to show on both surfaces. */
    @Test
    fun archiveUpdateKeepsTheFirstFullPeopleCount() {
        val folder = peopleFolder()
        val windows = runBlocking { lifetimeWindows().windows }
        controller.stagedChatListFrame = ChatListFrameMark(windows, revision = 1L)
        controller.recompute()
        assertFalse("the list is complete", controller.heldRowsMayMissChats())
        val strangers = List(PAGE + 1) { chat("s$it", peer = STRANGER) }
        val archived = chat("archive", peer = STRANGER).let { it.copy(group = it.group.copy(archived = true)) }
        controller.publishItemsForTest(strangers, listOf(archived))
        val counts = controller.folderMembership.loadedCounts
        var shown: Pair<Int, Int?> = 0 to null
        val firstGate = CountDownLatch(1)
        val nextGate = CountDownLatch(1)
        val filled = MainWalkList(strangers + chat("late", unread = true), firstGate)
        val newArchive =
            MainWalkList(
                listOf(archived.copy(projection = archived.projection?.copy(hasUnread = true, unreadCount = 1uL))),
                nextGate,
            )
        try {
            composeRule.setContent {
                val count = settingsItems().single { it.id == folder }.chatCount
                val chip = chipModels().singleOrNull { it.folderId == folder }
                shown = count to chip?.trailingCount
            }
            awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 0 && shown == 0 to null }
            composeRule.runOnIdle { controller.items = filled }
            awaitOnScreen { filled.workerWalks.get() > 0 }
            composeRule.runOnIdle { controller.publishItemsForTest(filled, newArchive) }
            composeRule.waitForIdle()

            firstGate.countDown()
            awaitOnScreen { newArchive.workerWalks.get() > 0 }
            composeRule.runOnIdle {
                assertEquals("first full People count while the next round is held", 1 to 1, shown)
            }
        } finally {
            firstGate.countDown()
            nextGate.countDown()
        }
    }

    /** A message in an archived chat cannot suppress a completed active People count in Unread. */
    @Test
    fun unreadFilterShowsPeopleCountWhileArchiveRefreshRuns() {
        val folder = peopleFolder()
        controller.onCleared()
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("unused window") },
                openChats = { _, _ -> error("unused groups") },
                presentedChatList = { _, _ -> emptyList() },
            )
        controller =
            ChatsController(
                appState,
                initialAccountRef = ACCOUNT,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        appState.attachChatsController(controller)
        val windows = runBlocking { lifetimeWindows().windows }
        controller.stagedChatListFrame = ChatListFrameMark(windows, revision = 1L)
        controller.recompute(scheduleBackgroundEnrichment = false)
        assertFalse("the list is complete", controller.heldRowsMayMissChats())
        val strangers = List(PAGE + 1) { chat("s$it", unread = true, peer = STRANGER).withRecentActivity() }
        val archived = archivedChat("archive")
        controller.publishItemsForTest(strangers, listOf(archived))
        val firstGate = CountDownLatch(1)
        val nextGate = CountDownLatch(1)
        val filled = MainWalkList(strangers + chat("late", unread = true), firstGate)
        val newArchive = MainWalkList(listOf(archivedChat("archive", unread = true)), nextGate)
        var projected = false
        var people: Int? = null
        try {
            composeRule.setContent {
                val store = appState.chatFolderPreferences.state.collectAsState()
                val unread = rememberChatListUnreadFilter(appState, controller, null, false, store, TITLES, true, null)
                projected = unread.completeSnapshot != null && unread.activeItems !== controller.items
                val chips = chipModels(unread.activeItems, unread.archivedItems)
                people = chips.singleOrNull { it.folderId == folder }?.trailingCount
            }
            awaitOnScreen { projected }
            awaitOnScreen { people == null }
            composeRule.runOnIdle { controller.items = filled }
            awaitOnScreen { filled.workerWalks.get() > 0 }
            composeRule.runOnIdle { controller.publishItemsForTest(filled, newArchive) }
            composeRule.waitForIdle()

            firstGate.countDown()
            awaitOnScreen { newArchive.workerWalks.get() > 0 }
            composeRule.runOnIdle { assertEquals("People count while the archive refresh is held", 1, people) }
        } finally {
            firstGate.countDown()
            nextGate.countDown()
        }
    }

    /** Growth in the archive cannot reveal an empty active Groups chip during a later active row update. */
    @Test
    fun emptyGroupsChipStaysHiddenAfterArchiveGrowth() {
        val archived = ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID
        val direct =
            List(PAGE + 1) {
                val row = chat("direct$it")
                row.copy(projection = row.projection?.copy(conversationKind = ChatConversationKindFfi.DIRECT))
            }
        val archive = listOf(archivedChat("archive"))
        controller.publishItemsForTest(direct, archive)
        val counts = controller.folderMembership.loadedCounts
        var groupsVisible = true
        val nextGate = CountDownLatch(1)
        val activeUpdate = MainWalkList(listOf(direct.first().withRecentActivity()) + direct.drop(1), nextGate)
        try {
            composeRule.setContent { groupsVisible = chipModels().any { it.folderId == GROUPS } }
            awaitOnScreen { counts.latest(owner())[GROUPS]?.count?.chats == 0 && !groupsVisible }
            composeRule.runOnIdle { controller.publishItemsForTest(direct, archive + archivedChat("second")) }
            awaitOnScreen { counts.latest(owner())[archived]?.count?.chats == 2 }

            composeRule.runOnIdle { controller.items = activeUpdate }
            awaitOnScreen { activeUpdate.workerWalks.get() > 0 }
            composeRule.runOnIdle { assertFalse("empty Groups chip while the active round is held", groupsVisible) }
        } finally {
            nextGate.countDown()
        }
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

    /** An unread filter that leaves no chat neither lifts the bound on the counted rows nor keeps counting them. */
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
        assertEquals("later rows read past the first page on the main thread", 0, later.mainReadsPastAPage.get())
    }

    /**
     * Rows that change far down a long list are not compared with the previous ones on the main thread, neither by the
     * chips nor by Settings, although lists with the same rows are equal.
     */
    @Test
    fun aLaterChangeIsNotSearchedForOnMain() {
        val folder = peopleFolder()
        val chats = moreThanAPage()
        controller.items = MainWalkList(chats, equalByRows = true)
        var chips: List<ChatFolderChipModel> = emptyList()
        var items: List<ChatFolderManageItem> = emptyList()
        composeRule.setContent {
            chips = chipModels()
            items = settingsItems()
        }
        awaitOnScreen { items.singleOrNull { it.id == folder }?.chatCount == chats.size }
        val later = MainWalkList(chats.dropLast(1) + chat("changed", unread = true), equalByRows = true)
        composeRule.runOnUiThread {
            // Publishing the list compares it once in the controller's own state, which is not what this counts.
            controller.items = later
            later.mainReadsPastAPage.set(0)
        }
        awaitOnScreen { chips.singleOrNull { it.folderId == folder }?.trailingCount == 1 }
        assertEquals("rows compared on the main thread", 0, later.mainReadsPastAPage.get())
    }

    /**
     * The unread filter's first frame counts its own rows even though every chat was counted before, so a folder with
     * only read chats leaves at once on an account whose chats all fit on the first page.
     */
    @Test
    fun theUnreadFiltersFirstFrameDoesNotUseUnfilteredCounts() {
        val folder = peopleFolder()
        val gate = CountDownLatch(1)
        controller.items = listOf(chat("g1"), chat("g2"))
        var matched by mutableStateOf<List<ChatListItem>?>(null)
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        composeRule.setContent {
            val chips = chipModels(matched ?: controller.items)
            seen += (matched != null) to chips.any { it.folderId == folder }
        }
        val unfiltered = controller.folderMembership.loadedCounts
        awaitOnScreen { unfiltered.latest(owner())[folder]?.count?.chats == 2 }
        composeRule.runOnIdle { matched = MainWalkList(listOf(chat("other", peer = STRANGER)), gate) }
        composeRule.waitForIdle()
        assertEquals("shown in the filter's first frame", false, seen.first { it.first }.second)
        gate.countDown()
    }

    /** A folder counted empty before shows in the first frame of the rows that fill it, while their round is held. */
    @Test
    fun anOlderEmptyCountHidesNoFolderThatNewRowsFill() {
        val folder = peopleFolder()
        val strangers = List(PAGE + 1) { chat("s$it", peer = STRANGER) }
        controller.items = strangers
        val counts = controller.folderMembership.loadedCounts
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        var filled = false
        composeRule.setContent {
            val shown = chipModels().any { it.folderId == folder }
            seen += (controller.items !== strangers) to shown
        }
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 0 }
        val gate = CountDownLatch(1)
        // One chat replaces another among the newest, then one is added far below the first page.
        for (rows in listOf(listOf(chat("new")) + strangers.drop(1), strangers + chat("old"))) {
            seen.clear()
            composeRule.runOnIdle { controller.items = MainWalkList(rows, gate.takeUnless { filled }) }
            composeRule.waitForIdle()
            assertTrue("$seen", seen.first { it.first }.second)
            filled = true
        }
        gate.countDown()
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 1 }
    }

    /** On a fully loaded list, a chat that joins outside a folder counted empty never shows that folder again. */
    @Test
    fun aNewChatElsewhereShowsNoEmptyFolderOfACompleteList() {
        val folder = peopleFolder()
        val windows = runBlocking { lifetimeWindows().windows }
        controller.stagedChatListFrame = ChatListFrameMark(windows, revision = 1L)
        controller.recompute()
        assertFalse("the list is complete", controller.heldRowsMayMissChats())
        val strangers = List(PAGE + 1) { chat("s$it", peer = STRANGER) }
        controller.items = strangers
        val counts = controller.folderMembership.loadedCounts
        val seen = mutableListOf<Boolean>()
        composeRule.setContent { seen += chipModels().any { it.folderId == folder } }
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 0 && !seen.last() }
        seen.clear()
        val gate = CountDownLatch(1)
        val grown = MainWalkList(listOf(chat("new", peer = STRANGER)) + strangers, gate)
        composeRule.runOnIdle { controller.items = grown }
        composeRule.waitForIdle()
        gate.countDown()
        awaitOnScreen { counts.latest(owner())[folder]?.let { it.input.rows.active === grown } == true }
        assertEquals("the empty folder's chip", setOf(false), seen.toSet())
        composeRule.runOnIdle { controller.items = grown + chat("late") }
        awaitOnScreen { seen.last() }
    }

    /** An unread folder for certain people shows while the worker is held, although its only match comes late. */
    @Test
    fun anUnreadPeopleFolderShowsBeforeItsLateMatchIsCounted() {
        val folder = peopleFolder(unreadOnly = true)
        val gate = CountDownLatch(1)
        controller.items =
            MainWalkList(List(PAGE + 50) { chat("s$it", peer = STRANGER) } + chat("late", unread = true), gate)
        val seen = mutableListOf<Boolean>()
        composeRule.setContent { seen += chipModels().any { it.folderId == folder } }
        composeRule.waitForIdle()
        assertTrue("$seen", seen.first())
        gate.countDown()
        awaitOnScreen {
            controller.folderMembership.loadedCounts
                .latest(owner())[folder]
                ?.count
                ?.chats == 1
        }
        assertTrue("$seen", seen.all { it })
    }

    /** A chat added by hand to an empty folder shows the folder at once, also from below the first page. */
    @Test
    fun aChatAddedByHandShowsItsEmptyFolderAtOnce() {
        val folder = peopleFolder()
        val gate = CountDownLatch(1)
        var held = false
        val rows = MainWalkList(List(PAGE + 50) { chat("a$it", peer = STRANGER) }, gate) { held }
        controller.items = rows
        var shown = true
        composeRule.setContent { shown = chipModels().any { it.folderId == folder } }
        val counts = controller.folderMembership.loadedCounts
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 0 && !shown }
        held = true
        val late = "a${PAGE + 40}"
        composeRule.runOnIdle { appState.chatFolderPreferences.setChatInFolder(ACCOUNT, folder, late, true) }
        composeRule.waitForIdle()
        assertTrue("shown while the worker is held", shown)
        gate.countDown()
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 1 }
        assertTrue("shown once counted", shown)
    }

    /** A title count still running after an account switch requests no profile, which would be for the new account. */
    @Test
    fun aRunningTitleCountRequestsNoProfileAfterASwitch() {
        val gate = CountDownLatch(1)
        val rows = showTitleFolderOverAnUnnamedChat(gate)
        composeRule.runOnIdle { appState.replaceActiveAccountForTest(OTHER) }
        composeRule.waitForIdle()
        gate.countDown()
        awaitOnScreen { rows.workerReads.get() >= rows.size }
        Thread.sleep(SETTLE_MILLIS)
        composeRule.waitForIdle()
        assertEquals("a refresh was started", false, profileRefreshStarted(STRANGER))
    }

    /** Without a switch, the names a title count misses are requested once it ends. */
    @Test
    fun aTitleCountRequestsMissingNamesForItsActiveAccount() {
        showTitleFolderOverAnUnnamedChat(CountDownLatch(0))
        awaitOnScreen { profileRefreshStarted(STRANGER) }
    }

    /** Shows the chips of a title folder over rows past the first page, the last one a direct chat without a name. */
    private fun showTitleFolderOverAnUnnamedChat(gate: CountDownLatch): MainWalkList {
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT)
        store.commitFolderDraft(ACCOUNT, null, "Title", "", emptySet(), ChatFolderRule(keyword = "zz"))
        // First, so the gate holds the count of this folder and not of one before it.
        store.reorderFolders(ACCOUNT, store.foldersFor(ACCOUNT).sortedByDescending { it.name == "Title" }.map { it.id })
        controller.boundAccountRef = ACCOUNT
        val unnamed =
            ChatListItem(
                group = UiOtherFixtures.groupRecord("dm", "nostr-dm").copy(name = ""),
                latest = null,
                otherMemberAccount = STRANGER,
                memberCount = 2,
                memberSnapshot = null,
                projection = UiOtherFixtures.chatListRow("dm", ""),
            )
        val rows = MainWalkList(moreThanAPage() + unnamed, gate)
        controller.items = rows
        composeRule.setContent { chipModels() }
        awaitOnScreen { rows.workerWalks.get() > 0 }
        return rows
    }

    /** Whether a profile refresh of [accountIdHex] was started, from the gate every refresh passes. */
    private fun profileRefreshStarted(accountIdHex: String): Boolean {
        val read = { owner: Any, name: String ->
            val field = owner.javaClass.getDeclaredField(name)
            field.apply { isAccessible = true }.get(owner)
        }
        val gate = checkNotNull(read(appState.profiles, "profileRefreshGate"))
        val running = read(gate, "inFlight") as Set<*>
        val cooling = read(gate, "retryAfterMillis") as Map<*, *>
        return synchronized(gate) {
            running.any { (it as Pair<*, *>).first == accountIdHex } || accountIdHex in cooling
        }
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
        // The first page shows the same numbers on main before any round ended, and has no previous counts to keep.
        val counts = controller.folderMembership.loadedCounts
        awaitOnScreen { counts.latest(owner())[folder]?.count?.chats == 1 && seen.lastOrNull() == 1 to 1 }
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
    private fun chipModels(
        matched: List<ChatListItem> = controller.items,
        archived: List<ChatListItem> = controller.archivedItems,
    ): List<ChatFolderChipModel> {
        val store by appState.chatFolderPreferences.state.collectAsState()
        val account = appState.activeAccountRef
        val folders = rememberSearchFolderContext(appState, controller, TITLES, account, matched, archived)
        return rememberChatFolderChipModels(appState, controller, folders, store, selectedFolderId = null)
    }

    /** The active account in the current runtime. */
    private fun owner() = LoadedFolderOwner(ACCOUNT, appState.runtimeGeneration)

    /** Creates a folder of every chat of [account] with [peer], which MarmotKit has no native query for. */
    private fun peopleFolder(
        account: String = ACCOUNT,
        peer: String = PEER,
        unreadOnly: Boolean = false,
    ): String {
        val store = appState.chatFolderPreferences
        store.foldersFor(account)
        val rule = ChatFolderRule(includeMemberPubkeys = setOf(peer), unreadOnly = unreadOnly)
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

        /** A retained chat in the archive window. */
        fun archivedChat(
            id: String,
            unread: Boolean = false,
        ): ChatListItem {
            val row = chat(id, unread, STRANGER)
            return row.copy(group = row.group.copy(archived = true))
        }

        /** Gives this row higher sort priority without moving it between windows. */
        fun ChatListItem.withRecentActivity(): ChatListItem = copy(projection = projection?.copy(activitySortAt = 2uL))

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
 * Rows that count each walk by thread, and hold a worker's walk while [held] until [workerGate] opens. Compared by
 * identity, so state writes do not walk them, unless they are [equalByRows] as the app's own lists are.
 */
private class MainWalkList(
    private val rows: List<ChatListItem>,
    private val workerGate: CountDownLatch? = null,
    private val equalByRows: Boolean = false,
    private val held: () -> Boolean = { true },
) : AbstractList<ChatListItem>() {
    val mainWalks = AtomicInteger()
    val mainReadsPastAPage = AtomicInteger()
    val workerWalks = AtomicInteger()
    val workerReads = AtomicInteger()
    override val size: Int get() = rows.size

    /** Reads one row, counting the start of a walk. */
    override fun get(index: Int): ChatListItem {
        if (Looper.getMainLooper().isCurrentThread) {
            if (index == 0) mainWalks.incrementAndGet()
            if (index >= PAGE) mainReadsPastAPage.incrementAndGet()
        } else {
            if (index == 0) workerWalks.incrementAndGet()
            workerReads.incrementAndGet()
            val gate = workerGate?.takeIf { held() }
            check(gate?.await(GATE_SECONDS, TimeUnit.SECONDS) ?: true) { "the gate never opened" }
        }
        return rows[index]
    }

    /** Identity, or every row in turn. */
    override fun equals(other: Any?): Boolean = this === other || equalByRows && super.equals(other)

    /** Never walks the rows. */
    override fun hashCode(): Int = if (equalByRows) size else System.identityHashCode(this)

    private companion object {
        const val GATE_SECONDS = 30L
    }
}
