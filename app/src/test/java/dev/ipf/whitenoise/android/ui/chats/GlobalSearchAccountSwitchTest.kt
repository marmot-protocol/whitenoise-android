package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * An account-wide search reads chat titles on a worker, which an account switch does not stop. The names it misses
 * belong to the previous account's contacts, so they are never asked for through the next account's relays (#6552).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class GlobalSearchAccountSwitchTest {
    @get:Rule val composeRule = createComposeRule()

    /** Every contact whose name was asked for, with the account that was active then. */
    private val asked = ConcurrentLinkedQueue<Pair<String?, String>>()
    private val titles = HeldTitles()
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ChatsController

    /** Lets a held worker end and releases the controller. */
    @After
    fun tearDown() {
        titles.release.countDown()
        controller.onCleared()
    }

    /** The search results ask for no contact of the previous account when the switch comes while titles are read. */
    @Test
    fun searchResultsAskForNoNameAfterASwitch() {
        prepare()
        showResults()
        switchWhileTitlesAreRead()
        assertEquals(emptyList<Pair<String?, String>>(), asked.toList())
    }

    /** Without a switch, the search results ask for the name they miss. */
    @Test
    fun searchResultsAskForAMissingName() {
        prepare()
        titles.release.countDown()
        showResults()
        await("the missing name is asked for") { asked.toList() == listOf(ACCOUNT to PEER) }
    }

    /** A folder filter that matches titles asks for no contact of the previous account after a switch either. */
    @Test
    fun aTitleFolderAsksForNoNameAfterASwitch() {
        prepare()
        showTitleFolderScope()
        switchWhileTitlesAreRead()
        assertEquals(emptyList<Pair<String?, String>>(), asked.toList())
    }

    /** Without a switch, a folder filter that matches titles asks for the name it misses. */
    @Test
    fun aTitleFolderAsksForAMissingName() {
        prepare()
        titles.release.countDown()
        showTitleFolderScope()
        await("the missing name is asked for") { asked.toList() == listOf(ACCOUNT to PEER) }
    }

    /** Creates two accounts and a list whose only direct chat has a contact without a known name. */
    private fun prepare() {
        appState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT, SELF), UiOtherFixtures.account(OTHER, OTHER_SELF)),
                activeAccountRef = ACCOUNT,
                profileReader = { null },
                profileDisplayNameReader = { null },
                profileRefreshRequest = { asked += appState.activeAccountRef to it },
            )
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("unused window") },
                openChats = { _, _ -> error("unused groups") },
                presentedChatList = { _, _ -> emptyList() },
            )
        controller =
            ChatsController(
                appState = appState,
                initialAccountRef = ACCOUNT,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        // A worker is held at the invite that leads the list, and reads the last group only after the contact's chat.
        controller.items = listOf(chat("01", invite = true), chat("02", peer = PEER), chat("03", members = LAST))
    }

    /** Composes the account-wide results for a query that no chat matches. */
    private fun showResults() {
        val fence = GlobalSearchScopeFence(controller, ACCOUNT, appState.runtimeGeneration, null, emptySet(), null)
        val scope = GlobalSearchCompleteScope(fence, controller.items, controller.items, folderChatIds = null)
        composeRule.setContent {
            rememberCompleteChatSearchSections(
                appState = appState,
                scope = scope,
                state = GlobalSearchState(isOpen = true),
                rawQuery = "zz",
                normalizedQuery = "zz",
                titleCopy = titles.copy,
                profileRevision = Unit,
                messageOnly = false,
                searchActive = false,
            )
        }
    }

    /** Composes the scope of a search filtered by a folder that takes chats by a word in their title. */
    private fun showTitleFolderScope() {
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT)
        store.commitFolderDraft(ACCOUNT, null, "Title", "", emptySet(), ChatFolderRule(smartFilter = TITLE_RULE))
        val folder = store.foldersFor(ACCOUNT).single { it.name == "Title" }.id
        composeRule.setContent {
            rememberGlobalSearchCompleteScope(
                appState = appState,
                controller = controller,
                titleCopy = titles.copy,
                enabled = true,
                seed = null,
                homeFolderId = null,
                folderFilters = setOf(folder),
                folderStore = null,
                queryKey = null,
            )
        }
    }

    /** Switches accounts while the worker is held before the contact's title, then lets it read every title. */
    private fun switchWhileTitlesAreRead() {
        await("the worker reads titles") { titles.held.get() > 0 }
        assertTrue("the contact is not read yet, but asked $asked", asked.isEmpty())
        composeRule.runOnIdle { appState.replaceActiveAccountForTest(OTHER) }
        composeRule.waitForIdle()
        titles.release.countDown()
        await("the worker reads the title after the contact's") { titles.readLast.get() > 0 }
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
        assertTrue("the switch stays", appState.activeAccountRef == OTHER)
    }

    /** Waits for background work in real time. */
    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        repeat(WAIT_STEPS) {
            composeRule.waitForIdle()
            if (condition()) return
            Thread.sleep(WAIT_STEP_MS)
        }
        fail("$what; asked $asked, held ${titles.held}, read ${titles.readLast}")
    }

    /** An unnamed chat with one other person, [peer], or an unnamed group of [members], also as an [invite]. */
    private fun chat(
        id: String,
        peer: String? = null,
        invite: Boolean = false,
        members: Int = 3,
    ) = ChatListItem(
        group =
            StateRecords.groupRecord(
                groupIdHex = id,
                nostrGroupIdHex = id,
                name = "",
                pendingConfirmation = invite,
            ),
        latest = null,
        otherMemberAccount = peer,
        memberCount = if (peer == null) members else 2,
        memberSnapshot = null,
    )

    /** Title texts that hold a worker at the first unnamed group until [release]. */
    private class HeldTitles {
        val release = CountDownLatch(1)
        val held = AtomicInteger()
        val readLast = AtomicInteger()
        val copy =
            GroupTitleCopy(
                inviteFromFormat = "",
                peopleCount = { count ->
                    if (Looper.myLooper() != Looper.getMainLooper()) {
                        held.incrementAndGet()
                        release.await()
                        if (count == LAST) readLast.incrementAndGet()
                    }
                    "Group of $count"
                },
                unknownTitle = "Group",
            )
    }

    private companion object {
        const val ACCOUNT = "account"
        const val OTHER = "other"

        /** Members of the last group, which tells its title from the invite's. */
        const val LAST = 4
        val SELF = "a".repeat(64)
        val PEER = "b".repeat(64)
        val OTHER_SELF = "c".repeat(64)

        /** An advanced title rule, which the app matches itself because MarmotKit has no exact title test. */
        val TITLE_RULE =
            SmartFolderCodec.encode(
                SmartFolderFilter.Group(
                    all = true,
                    children = listOf(SmartFolderFilter.Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("zz"))),
                ),
            )
        const val WAIT_STEPS = 500
        const val WAIT_STEP_MS = 10L
        const val SETTLE_MS = 300L
    }
}
