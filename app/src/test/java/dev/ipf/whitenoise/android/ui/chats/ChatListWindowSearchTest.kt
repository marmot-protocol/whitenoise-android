package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.AccountChatTitles
import dev.ipf.whitenoise.android.core.ChatListSearchIndex
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.localeInvariantFold
import dev.ipf.whitenoise.android.core.projectChatListSearchSections
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Typing in search compares each query with titles and previews that were prepared once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatListWindowSearchTest {
    @get:Rule val composeRule = createComposeRule()

    private var query by mutableStateOf("")
    private var profiles by mutableIntStateOf(0)
    private var chats by mutableStateOf(clubAndMarket(), referentialEqualityPolicy())
    private var filters by mutableStateOf(GlobalSearchState())
    private var titleCopy by mutableStateOf(TITLE_COPY)
    private var shown = emptyList<String>()
    private var complete: List<String>? = null

    /** An empty query prepares nothing, further keys prepare nothing new, and results still follow each key. */
    @Test
    fun typingPreparesTheChatsOnce() {
        show()
        assertEquals(listOf("01", "02"), shown)
        assertEquals("an empty query needs no titles", 0, chats.walks)

        type("mar", expected = listOf("01", "02"))
        type("marm", expected = listOf("01"))
        type("marmx", expected = emptyList())
        type("market", expected = listOf("02"))
        assertEquals("four queries share one preparation", 1, chats.walks)
    }

    /** A profile or nickname change and a new list each prepare the chats again. */
    @Test
    fun changedProfilesAndChatsArePreparedAgain() {
        show()
        type("mar", expected = listOf("01", "02"))
        composeRule.runOnIdle { profiles += 1 }
        composeRule.waitForIdle()
        assertEquals("a profile change can rename a chat", 2, chats.walks)

        composeRule.runOnIdle { chats = CountedChats(listOf(chat("01", "Renamed"), chat("02", "Market day"))) }
        composeRule.waitForIdle()
        assertEquals(listOf("02"), shown)
        assertEquals(1, chats.walks)
    }

    /** A message filter without a query leaves no chat, so nothing is prepared for it. */
    @Test
    fun aMessageFilterWithoutAQueryPreparesNothing() {
        val index = ChatListSearchIndex({ chats }, titles(appState()), MessageTextCopy.Default)
        val sections = projectChatListSearchSections(index, rawQuery = " ", folderChatIds = null, messageOnly = true)
        assertEquals(emptyList<ChatListItem>(), sections.groups)
        assertEquals(0, chats.walks)
    }

    /** Names for unnamed chats come from the app's language, so another language prepares the chats again. */
    @Test
    fun aNewLanguagePreparesTheChatsAgain() {
        show()
        type("mar", expected = listOf("01", "02"))
        composeRule.runOnIdle { titleCopy = GroupTitleCopy("", { "" }, "Gruppe") }
        composeRule.waitForIdle()
        assertEquals(2, chats.walks)
    }

    /** The account-wide search prepares its chats once as well, and again for a new profile revision or chat filter. */
    @Test
    fun accountWideTypingPreparesTheChatsOnce() {
        showAccountWide()
        typeAccountWide("mar", expected = listOf("01", "02"))
        typeAccountWide("marm", expected = listOf("01"))
        typeAccountWide("market", expected = listOf("02"))
        assertEquals("three queries share one preparation", 1, chats.walks)

        composeRule.runOnIdle { profiles += 1 }
        await("a profile change can rename a chat") { chats.walks == 2 }

        composeRule.runOnIdle { filters = GlobalSearchState(chatTypeFilters = setOf(GlobalSearchChatType.GROUPS)) }
        await("a new filter prepares the chats it leaves") { chats.walks == 3 && complete == listOf("02") }

        composeRule.runOnIdle { filters = GlobalSearchState(chatTypeFilters = setOf(GlobalSearchChatType.DIRECT)) }
        await("no chat is direct") { complete == emptyList<String>() }
    }

    /** A contact name whose lookup failed is asked for again while typing, once its cooldown is over. */
    @Test
    fun typingAsksAgainForAContactNameThatFailedToLoad() {
        var name: String? = null
        val asked = AtomicInteger()
        val appState = appState(storedName = { name }, asked = asked)
        chats = CountedChats(listOf(chat("01", "Marmot club"), unnamedDirectChat("03")))
        showAccountWide(appState)
        typeAccountWide("mar", expected = listOf("01"))
        await("the first lookup fails") { cooldowns(appState).containsKey(PEER) }
        typeAccountWide("al", expected = emptyList())
        assertEquals("a cooling name is left alone", 1, asked.get())

        name = "Alice"
        cooldowns(appState).clear()
        typeAccountWide("ali", expected = listOf("03"))
        assertEquals(2, asked.get())
    }

    /** Clearing the field looks up no name, even one that may be tried again; the next key does. */
    @Test
    fun clearingTheFieldAsksForNoName() {
        val asked = AtomicInteger()
        val appState = appState(storedName = { null }, asked = asked)
        chats = CountedChats(listOf(chat("01", "Marmot club"), unnamedDirectChat("03")))
        show(appState)
        type("mar", expected = listOf("01"))
        await("the first lookup fails") { cooldowns(appState).containsKey(PEER) }

        cooldowns(appState).clear()
        type("", expected = listOf("01", "03"))
        assertTrue("clearing starts no lookup", cooldowns(appState).isEmpty())
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
        assertEquals("clearing starts no lookup", 1, asked.get())
        type("marm", expected = listOf("01"))
        await("the next key asks again") { asked.get() == 2 }
    }

    /** A contact named only by a notification is found by the stored profile name, without a relay lookup. */
    @Test
    fun aStoredNameReplacesTheNameFromANotification() {
        val asked = AtomicInteger()
        val appState = appState(storedName = { "Alice" }, asked = asked)
        appState.profiles.recordNotificationDisplayNameHint(PEER, "Bob")
        chats = CountedChats(listOf(chat("01", "Marmot club"), unnamedDirectChat("03")))
        showAccountWide(appState)
        typeAccountWide("alice", expected = listOf("03"))
        typeAccountWide("bob", expected = emptyList())
        assertEquals("the stored profile is enough", 0, asked.get())
    }

    /** A name that is already known is read while the chats are prepared and by no further key. */
    @Test
    fun typingReadsAKnownContactNameOnce() {
        val appState = appState()
        val chats = listOf(unnamedDirectChat("03"))
        val index = ChatListSearchIndex({ chats }, titles(appState), MessageTextCopy.Default)
        appState.profiles.seedPresentationForTest(PEER, ProfilePresentation.Empty.copy(displayName = "Alice"))

        /** What one key reads, apart from the current account and runtime. */
        fun namesRead(): Set<Any> {
            val everything =
                statesReadBy {
                    assertEquals("Alice", index.candidates.single().displayTitle)
                    index.requestMissingNames("ali")
                }
            return everything - statesReadBy { listOf(appState.activeAccountRef, appState.runtimeGeneration) }
        }
        assertTrue("preparing reads the name", namesRead().isNotEmpty())
        assertEquals("a further key reads no name", emptySet<Any>(), namesRead())
    }

    /** Clearing the field takes the scope away; typing again finds the same chats already prepared. */
    @Test
    fun clearingTheFieldKeepsThePreparedChats() {
        showAccountWide()
        typeAccountWide("marm", expected = listOf("01"))
        clearAccountWide()
        typeAccountWide("market", expected = listOf("02"))
        assertEquals("the same chats are not prepared again", 1, chats.walks)

        clearAccountWide()
        chats = CountedChats(listOf(chat("01", "Renamed"), chat("02", "Market day")))
        typeAccountWide("renamed", expected = listOf("01"))
        assertEquals("a changed list is prepared", 1, chats.walks)
    }

    /** Typing again after a clear can bring equal rows in new lists; only the first key compares them. */
    @Test
    fun equalRowsInNewListsAreComparedOnce() {
        showAccountWide()
        typeAccountWide("marm", expected = listOf("01"))
        clearAccountWide()
        val before = chats
        chats = clubAndMarket()
        typeAccountWide("market", expected = listOf("02"))
        assertEquals("the equal rows are not prepared again", 0, chats.walks)

        fun comparisons() = before.comparisons + chats.comparisons
        val first = comparisons()
        assertTrue("the first key compares the lists", first > 0)
        typeAccountWide("mar", expected = listOf("01", "02"))
        typeAccountWide("marmot", expected = listOf("01"))
        assertEquals("further keys compare no list", first, comparisons())
    }

    /** An open search keeps one title revision whether its field is empty or not; the plain list follows none. */
    @Test
    fun anOpenSearchKeepsItsTitleRevisionWhileTheFieldIsEmpty() {
        val appState = appState()

        fun revision(
            searchOpen: Boolean,
            searchActive: Boolean,
            sort: ChatFolderSort? = null,
        ) = appState.preparedTitleRevision(searchOpen, searchActive, sort)
        assertEquals(appState.profileRevisionForCompose, revision(searchOpen = true, searchActive = true))
        assertEquals(appState.profileRevisionForCompose, revision(searchOpen = true, searchActive = false))
        assertEquals(appState.profileRevisionForCompose, revision(false, false, ChatFolderSort.NAME))
        assertEquals(Unit, revision(searchOpen = false, searchActive = false))
    }

    /** Empties the account-wide search, which then has no scope and no sections. */
    private fun clearAccountWide() {
        composeRule.runOnIdle { query = "" }
        await("an empty field has no sections") { complete == null }
    }

    /** Enters [text] in the account-wide search and waits for the chats its background work leaves. */
    private fun typeAccountWide(
        text: String,
        expected: List<String>,
    ) {
        composeRule.runOnIdle { query = text }
        await("$text leaves $expected") { complete == expected }
    }

    /** Waits for background work in real time; the test clock of `waitUntil` can run out before that work ends. */
    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        repeat(WAIT_STEPS) {
            composeRule.waitForIdle()
            if (condition()) return
            Thread.sleep(WAIT_STEP_MS)
        }
        fail(what)
    }

    /** Composes the account-wide search over [chats] with the current [query] and [filters]. */
    private fun showAccountWide(appState: WhiteNoiseAppState = appState()) {
        val fence =
            GlobalSearchScopeFence(
                controller = controller(appState),
                activeAccountRef = appState.activeAccountRef,
                runtimeGeneration = appState.runtimeGeneration,
                homeFolderId = null,
                folderFilters = emptySet(),
                folderStore = null,
            )
        composeRule.setContent {
            // As on the screen, an empty field without filters has no scope and the next key resolves a new one.
            val searched = query.isNotEmpty() || filters.hasActiveFilters
            // Keyed by identity, so the lists are compared only by the code under test.
            val scope =
                remember(System.identityHashCode(chats), searched) {
                    if (searched) GlobalSearchCompleteScope(fence, chats, chats, folderChatIds = null) else null
                }
            complete =
                rememberCompleteChatSearchSections(
                    appState = appState,
                    scope = scope,
                    state = filters,
                    rawQuery = query,
                    normalizedQuery = localeInvariantFold(query),
                    titleCopy = titleCopy,
                    profileRevision = profiles to appState.profileRevisionForCompose,
                    messageOnly = false,
                    searchActive = false,
                )?.groups?.let { groups -> groups.indices.map { groups[it].group.groupIdHex } }
        }
    }

    /** Enters [text] and checks the chats it leaves. */
    private fun type(
        text: String,
        expected: List<String>,
    ) {
        composeRule.runOnIdle { query = text }
        composeRule.waitForIdle()
        assertEquals(text, expected, shown)
    }

    /** Composes the search over [chats] with the current [query]. */
    private fun show(appState: WhiteNoiseAppState = appState()) {
        val controller = controller(appState)
        composeRule.setContent {
            val groups =
                rememberWindowChatSearchSections(
                    controller = controller,
                    scopedSourceList = chats,
                    trimmedQuery = query,
                    normalizedSearchQuery = localeInvariantFold(query),
                    effectiveFolderChatIds = null,
                    groupTitleCopy = titleCopy,
                    profileRev = profiles to appState.profileRevisionForCompose,
                    messageSearchConstraints = null,
                    measured = false,
                ).groups
            // By index, because an empty query returns the counted list itself.
            shown = groups.indices.map { groups[it].group.groupIdHex }
        }
        composeRule.waitForIdle()
    }

    /** App state without an account; the searches get their chats from the test. */
    private fun appState(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return UiOtherFixtures.appState(context, activeAccountRef = null)
    }

    /** App state without an account. Stored profiles hold [storedName]; relay lookups fail and count in [asked]. */
    private fun appState(
        storedName: () -> String?,
        asked: AtomicInteger,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext<Context>(),
        draftStore = DraftStore(NoOpDraftPersistence),
        accountIdHexResolver = { null },
        accounts = emptyList(),
        activeAccountRef = null,
        profileReader = { null },
        profileDisplayNameReader = { storedName() },
        profileRefreshRequest = { asked.incrementAndGet() },
    )

    /** A chat list for the searches, which bring their own chats. */
    private fun controller(appState: WhiteNoiseAppState) = ChatsController(appState)

    /** The titles of [appState]'s current account. */
    private fun titles(appState: WhiteNoiseAppState): AccountChatTitles {
        val generation = appState.runtimeGeneration
        return AccountChatTitles(appState, appState.activeAccountRef, generation, TITLE_COPY)
    }

    /** Two named chats in a list of their own. */
    private fun clubAndMarket() = CountedChats(listOf(chat("01", "Marmot club"), chat("02", "Market day")))

    /** A named group chat without messages. */
    private fun chat(
        id: String,
        name: String,
    ) = ChatListItem(
        group = StateRecords.groupRecord(groupIdHex = id, nostrGroupIdHex = id, name = name),
        latest = null,
        otherMemberAccount = null,
        memberCount = 3,
        memberSnapshot = null,
        projection = StateRecords.chatListRow(groupIdHex = id, title = name, groupName = name),
    )

    /** A chat with one other person, which is named after [PEER]. */
    private fun unnamedDirectChat(id: String) =
        ChatListItem(
            group = StateRecords.groupRecord(groupIdHex = id, nostrGroupIdHex = id, name = ""),
            latest = null,
            otherMemberAccount = PEER,
            memberCount = 2,
            memberSnapshot = null,
        )

    /** The snapshot states that [block] reads. */
    private fun statesReadBy(block: () -> Unit): Set<Any> {
        val states = mutableSetOf<Any>()
        Snapshot.observe(readObserver = { states += it }, block = block)
        return states
    }

    /** The names that wait before they are asked for again, and until when. */
    private fun cooldowns(appState: WhiteNoiseAppState): MutableMap<*, *> {
        fun Any.field(name: String): Any {
            val field = javaClass.getDeclaredField(name)
            return requireNotNull(field.apply { isAccessible = true }.get(this))
        }
        return appState.field("profiles").field("profileRefreshGate").field("retryAfterMillis") as MutableMap<*, *>
    }

    /**
     * Counts how often the whole list is walked, which only preparing the titles and previews does, and how often its
     * rows are compared with those of another list.
     */
    private class CountedChats(
        private val items: List<ChatListItem>,
    ) : AbstractList<ChatListItem>() {
        @Volatile
        var walks = 0
            private set

        @Volatile
        var comparisons = 0
            private set
        override val size: Int get() = items.size

        override fun get(index: Int): ChatListItem = items[index]

        override fun iterator(): Iterator<ChatListItem> = items.iterator().also { walks += 1 }

        override fun equals(other: Any?): Boolean {
            if (this === other || other !is CountedChats) return this === other
            comparisons += 1
            return items == other.items
        }

        override fun hashCode(): Int = items.hashCode()
    }

    private companion object {
        const val WAIT_STEPS = 500
        const val WAIT_STEP_MS = 10L
        const val SETTLE_MS = 200L
        val PEER = "b".repeat(64)
        val TITLE_COPY = GroupTitleCopy("", { "" }, "Group")
    }
}
