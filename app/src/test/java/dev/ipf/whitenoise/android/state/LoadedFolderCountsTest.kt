package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** One chat list's evaluated folder counts: reuse, retention, coalescing and the account and runtime fence (#6474). */
@OptIn(ExperimentalCoroutinesApi::class)
class LoadedFolderCountsTest {
    private val evaluated = mutableListOf<String>()

    /** Equal inputs are never evaluated twice, and an edited folder is counted again without the others. */
    @Test
    fun onlyFoldersWhoseInputsChangedAreCountedAgain() =
        runTest {
            val counts = LoadedFolderCounts(StandardTestDispatcher(testScheduler))
            val rows = rows("red one", "red two", "blue")
            val first = mapOf("red" to keyword(rows, "red"), "blue" to keyword(rows, "blue"))
            counts.update(request(OWNER, "first", first))
            assertEquals(mapOf("red" to 2, "blue" to 1), counts.latest(OWNER).mapValues { it.value.count.chats })
            evaluated.clear()

            counts.update(request(OWNER, "same", mapOf("red" to keyword(rows, "red"), "blue" to keyword(rows, "blue"))))
            assertEquals(emptyList<String>(), evaluated)

            counts.update(request(OWNER, "edited", first + ("blue" to keyword(rows, "one"))))
            assertEquals("one folder walks the three rows once", List(3) { "edited" }, evaluated)
            assertEquals(mapOf("red" to 2, "blue" to 1), counts.latest(OWNER).mapValues { it.value.count.chats })
        }

    /** A legacy count reads one archive window, while an advanced count reads both and honors the unread subset. */
    @Test
    fun countInputsFollowTheFoldersMatchingAndCountedRows() {
        val active = rows("red").active
        val archived = archivedRows(1)
        val all = LoadedFolderRows(active, archived, null)
        val activeChanged = LoadedFolderRows(rows("blue").active, archived, null)
        val archiveChanged = LoadedFolderRows(active, archivedRows(2), null)
        val countedActiveChanged = LoadedFolderRows(active, archived, null, countedActive = emptyList())
        val legacy = keyword(all, "red")
        val archivedOnly = legacy.copy(rule = ChatFolderRule(archivedOnly = true))
        val filter =
            """
            {"version":1,"root":{"kind":"group","all":true,"not":false,"children":[
              {"kind":"condition","field":"TYPE","mode":"GROUP","values":[],"not":false}
            ]}}
            """.trimIndent()
        val advanced = legacy.copy(rule = ChatFolderRule(smartFilter = filter))

        assertTrue(legacy.sameCountInputs(legacy.copy(rows = archiveChanged)))
        assertFalse(legacy.sameCountInputs(legacy.copy(rows = activeChanged)))
        assertFalse(legacy.sameCountInputs(legacy.copy(rows = countedActiveChanged)))
        assertTrue(archivedOnly.sameCountInputs(archivedOnly.copy(rows = activeChanged)))
        assertFalse(archivedOnly.sameCountInputs(archivedOnly.copy(rows = archiveChanged)))
        assertFalse(advanced.sameCountInputs(advanced.copy(rows = activeChanged)))
        assertFalse(advanced.sameCountInputs(advanced.copy(rows = archiveChanged)))
    }

    /** The previous counts stay readable while a round runs, and a cancelled round publishes nothing. */
    @Test
    fun previousCountsStayUntilARoundEnds() =
        runTest {
            val worker = HeldWorker()
            val counts = LoadedFolderCounts(worker)
            val start = { name: String, titles: Array<String> ->
                launch { counts.update(request(OWNER, name, mapOf("red" to keyword(rows(*titles), "red")))) }
                    .also { runCurrent() }
            }
            val shown = { counts.latest(OWNER)["red"]?.count?.chats }
            start("one", arrayOf("red"))
            assertEquals("nothing is counted yet", null, shown())
            worker.runHeld()
            runCurrent()
            assertEquals(1, shown())

            val cancelled = start("two", arrayOf("red", "red too"))
            assertEquals("the previous count stays while the round runs", 1, shown())
            cancelled.cancel()
            worker.runHeld()
            runCurrent()
            assertEquals("a cancelled round publishes nothing", 1, shown())

            start("three", arrayOf("red", "red too"))
            worker.runHeld()
            runCurrent()
            assertEquals(2, shown())
        }

    /** Counts answer only for the account and runtime they were evaluated for, and are not reused by another. */
    @Test
    fun countsOfAnotherAccountOrRuntimeAreNeverRead() =
        runTest {
            val counts = LoadedFolderCounts(StandardTestDispatcher(testScheduler))
            val folders = mapOf("red" to keyword(rows("red"), "red"))
            counts.update(request(OWNER, "first", folders))
            val restarted = OWNER.copy(runtimeGeneration = OWNER.runtimeGeneration + 1)
            val others = listOf(OWNER.copy(accountRef = "other"), restarted)
            others.forEach { assertTrue("$it must read nothing", counts.latest(it).isEmpty()) }
            evaluated.clear()
            counts.update(request(restarted, "restarted", folders))
            assertEquals("the earlier runtime's evaluation is not reused", listOf("restarted"), evaluated)
            assertTrue(counts.latest(OWNER).isEmpty())
        }

    /** Requests that arrive while a round runs fold into one more round, with the newest request. */
    @Test
    fun requestsDuringARoundFoldIntoOneMoreRound() =
        runTest {
            val worker = HeldWorker()
            val counts = LoadedFolderCounts(worker)
            val requests = MutableSharedFlow<LoadedFolderRequest>(extraBufferCapacity = 8)
            var current: LoadedFolderRequest? = null
            backgroundScope.launch { counts.follow(requests) { current } }
            runCurrent()
            (0..5).forEach { index ->
                val request = request(OWNER, "$index", mapOf("red" to keyword(rows("red $index"), "red")))
                current = request
                requests.emit(request)
                runCurrent()
            }
            repeat(3) {
                worker.runHeld()
                runCurrent()
            }
            assertEquals(listOf("0", "5"), evaluated)
        }

    /**
     * The caller counts at most a page of rows, some of each list, and says which counts that leaves unproven. Fewer
     * rows, and folders MarmotKit counted, are exact at once.
     */
    @Test
    fun theFirstPageIsBoundedAndSaysSo() {
        val active = rows(*Array(150) { "red" }).active
        val archived = rows(*Array(80) { "red" }).active
        val count = { rows: LoadedFolderRows ->
            evaluated.clear()
            request(OWNER, "page", mapOf("red" to keyword(rows, "red"))).firstPageCount("red")
        }
        val all = LoadedFolderRows(active, archived, null)
        assertEquals(LoadedFolderCount(50, 0, lowerBound = true, firstPageOnly = true), count(all))
        assertTrue("${evaluated.size} rows matched", evaluated.size <= 100)
        assertEquals(LoadedFolderCount(80, 0), count(LoadedFolderRows(archived, emptyList(), null)))
        val unmatched = LoadedFolderRows(emptyList(), emptyList(), null, active, archived)
        assertEquals(LoadedFolderCount(0, 0, lowerBound = true, firstPageOnly = true), count(unmatched))
        val native = keyword(all, "red").copy(native = LoadedFolderCount(230, 4))
        assertEquals(LoadedFolderCount(230, 4), request(OWNER, "n", mapOf("red" to native)).firstPageCount("red"))
    }

    /**
     * Folders that are usually empty do not flash on a large account: every archived chat fits on the page, and the
     * page holds the newest chats, where unread ones are. An unread folder that asks for more than that is kept.
     */
    @Test
    fun emptyArchivedAndUnreadFoldersAreNotKeptByTheFirstPage() {
        val active = rows(*Array(150) { "red" }).active
        val count = { rule: ChatFolderRule, archived: Int, folder: String, manual: Set<String> ->
            val rows = LoadedFolderRows(active, archivedRows(archived), null)
            val input = keyword(rows, "red").copy(rule = rule, manualChatIds = manual)
            request(OWNER, "page", mapOf(folder to input)).firstPageCount(folder)
        }
        val archivedRule = ChatFolderRule(archivedOnly = true, includeMuted = true)
        assertEquals(LoadedFolderCount(0, 0), count(archivedRule, 0, "red", emptySet()))
        assertEquals(LoadedFolderCount(20, 0), count(archivedRule, 20, "red", emptySet()))
        val unread = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        val unreadRule = ChatFolderPreferences.defaultRuleFor(SystemFolderKind.UNREAD)
        assertEquals(LoadedFolderCount(0, 0, lowerBound = true), count(unreadRule, 0, unread, emptySet()))
        val unproven = LoadedFolderCount(0, 0, lowerBound = true, firstPageOnly = true)
        val named = unreadRule.copy(keyword = "blue")
        assertEquals("a folder of its own", unproven, count(named, 0, "red", emptySet()))
        assertEquals("Unread, narrowed to a title", unproven, count(named, 0, unread, emptySet()))
        assertEquals("Unread with a chat added by hand", unproven, count(unreadRule, 0, unread, setOf("late")))
    }

    /** A request whose title reads are recorded as [name]. */
    private fun request(
        owner: LoadedFolderOwner,
        name: String,
        folders: Map<String, LoadedFolderInput>,
    ) = LoadedFolderRequest(owner, folders) { item ->
        evaluated += name
        item.projection?.title.orEmpty()
    }

    /** A folder of the chats in [rows] whose title contains [keyword]. */
    private fun keyword(
        rows: LoadedFolderRows,
        keyword: String,
    ) = LoadedFolderInput(
        rows = rows,
        rule = ChatFolderRule(keyword = keyword),
        manualChatIds = emptySet(),
        excludedChatIds = emptySet(),
        accountFacts = SmartFolderAccountFacts.UNKNOWN,
    )

    /** Loaded active chats with these [titles]. */
    private fun rows(vararg titles: String): LoadedFolderRows {
        val chats =
            titles.mapIndexed { index, title ->
                ChatListItem(
                    group = UiOtherFixtures.groupRecord("g$index", "nostr-g$index"),
                    latest = null,
                    otherMemberAccount = null,
                    memberCount = 2,
                    memberSnapshot = null,
                    projection = UiOtherFixtures.chatListRow("g$index", title),
                )
            }
        return LoadedFolderRows(chats, emptyList(), accountIdHex = null)
    }

    /** [count] loaded archived chats. */
    private fun archivedRows(count: Int): List<ChatListItem> {
        val chats = rows(*Array(count) { "red" }).active
        return chats.map { it.copy(group = it.group.copy(archived = true)) }
    }

    private companion object {
        val OWNER = LoadedFolderOwner("folder-count-account", runtimeGeneration = 1)
    }
}

/** A worker that holds its work until [runHeld]. */
private class HeldWorker : CoroutineDispatcher() {
    private val held = ArrayDeque<Runnable>()

    /** Holds [block]. */
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        held += block
    }

    /** Runs everything held so far. */
    fun runHeld() {
        while (held.isNotEmpty()) held.removeFirst().run()
    }
}
