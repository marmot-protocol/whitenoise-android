package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Runs the real recipient screens with a source that records every query leaving the text field. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class RecipientLookupEntryPointsTest(
    private val entry: Entry,
) {
    enum class Entry { NewMessage, NewGroup, AddMembers }

    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val alice = "a1".repeat(32)
    private val bob = "b1".repeat(32)
    private val natalie = "d1".repeat(32)
    private val onDevice = CopyOnWriteArrayList(listOf(searchRow(alice, "Alice")))
    private val source =
        RecordingRecipientSearchSource { query ->
            onDevice.filter {
                it.profile
                    ?.displayName
                    .orEmpty()
                    .contains(query, ignoreCase = true)
            }
        }
    private val visible = mutableStateOf(true)
    private lateinit var state: WhiteNoiseAppState

    /** Partial names, addresses and domains, then the keyboard's Search key, never leave the device. */
    @Test fun typingSearchesOnlyThisDevice() {
        open()
        for (text in listOf("A", "Al", "Alice", "nobody", "nobody@", "nobody@example.com", "example.com")) {
            type(text)
            awaitOffer(DIRECTORY)
        }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.waitForIdle()
        assertTrue("example.com" in source.deviceQueries)
        assertEquals(emptyList<String>(), source.external)
    }

    /** People already on this device appear without asking anyone. */
    @Test fun localMatchNeedsNoLookup() {
        open()
        type("Ali")
        awaitText("Alice")
        composeRule.onNodeWithText(text(R.string.user_search_device_empty)).assertDoesNotExist()
        assertEquals(emptyList<String>(), source.external)
    }

    /** The directory gets exactly the query on screen, once, and its people join the on-device ones. */
    @Test fun directoryRunsOnceForTheVisibleQueryAndJoinsTheList() {
        open()
        type("Al")
        tap(DIRECTORY)
        awaitText(text(R.string.user_search_directory_searching, "Vertex"))
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        source.directoryStreams.single().complete(searchRow(bob, "Albert"), searchRow(alice, "Alice"))
        awaitText("Albert")
        composeRule.onAllNodesWithText("Alice").fetchSemanticsNodes().let { assertEquals(1, it.size) }
        composeRule.onNodeWithTag(DIRECTORY).assertDoesNotExist()
        composeRule.runOnIdle { state.bumpFollowRevision() }
        composeRule.waitForIdle()
        assertEquals(listOf("Al"), source.external)
    }

    /** A better name match from the directory never moves above a known person, even once MDK has stored it. */
    @Test fun directoryPeopleStayBelowKnownPeople() {
        onDevice.setAll(searchRow(natalie, "Natalie"))
        open()
        type("ali")
        awaitText("Natalie")
        tap(DIRECTORY)
        awaitDirectory(1)
        source.directoryStreams.single().complete(searchRow(bob, "Ali Baba", followed = true))
        awaitText("Ali Baba")
        assertListedInOrder("Natalie", "Ali Baba")

        onDevice.setAll(searchRow(natalie, "Natalie"), searchRow(bob, "Ali Baba", followed = true))
        val searches = source.deviceQueries.size
        composeRule.runOnIdle { state.bumpFollowRevision() }
        composeRule.waitUntil(TIMEOUT) { source.deviceQueries.size > searches }
        composeRule.waitForIdle()
        assertListedInOrder("Natalie", "Ali Baba")
        assertEquals(listOf("ali"), source.external)
    }

    /** Typing the same text again keeps a followed person above a better name match the directory left stored. */
    @Test fun storedDirectoryPeopleStayBelowKnownPeopleWhenTypedAgain() {
        onDevice.setAll(searchRow(natalie, "Natalie", followed = true))
        open()
        type("ali")
        tap(DIRECTORY)
        awaitDirectory(1)
        source.directoryStreams.single().complete(searchRow(bob, "Ali Baba"))
        awaitText("Ali Baba")

        onDevice.setAll(searchRow(natalie, "Natalie", followed = true), searchRow(bob, "Ali Baba"))
        type("nobody")
        awaitOffer(DIRECTORY)
        composeRule.onNodeWithText("Ali Baba").assertDoesNotExist()
        type("ali")
        awaitText("Ali Baba")
        assertListedInOrder("Natalie", "Ali Baba")
        assertEquals(listOf("ali"), source.external)
    }

    /** Any edit cancels the running lookup, drops its late results and needs a new tap. */
    @Test fun editingCancelsAndDoesNotCarryConsentOver() {
        open()
        type("Bo")
        tap(DIRECTORY)
        awaitDirectory(1)
        type("Bob")
        composeRule.waitUntil(TIMEOUT) { source.directoryStreams.single().closed }
        source.directoryStreams.single().complete(searchRow(bob, "Late Bob"))
        awaitOffer(DIRECTORY)
        composeRule.onNodeWithText("Late Bob").assertDoesNotExist()
        type("Bo")
        awaitOffer(DIRECTORY)
        assertEquals(listOf("Bo"), source.external)
    }

    /** Adding only a space is an edit too: it stops the lookup, drops its late results and needs a new tap. */
    @Test fun spaceOnlyEditCancels() {
        open()
        type("Bo")
        tap(DIRECTORY)
        awaitDirectory(1)
        type("Bo ")
        composeRule.waitUntil(TIMEOUT) { source.directoryStreams.single().closed }
        source.directoryStreams.single().complete(searchRow(bob, "Late Bob"))
        awaitOffer(DIRECTORY)
        composeRule.onNodeWithText("Late Bob").assertDoesNotExist()
        assertEquals(listOf("Bo"), source.external)
    }

    /** A person an earlier attempt stored stays below known people while Retry has found nobody yet. */
    @Test fun retryKeepsDirectoryPeopleBelowKnownPeople() {
        onDevice.setAll(searchRow(natalie, "Natalie"))
        open()
        type("ali")
        awaitText("Natalie")
        tap(DIRECTORY)
        awaitDirectory(1)
        onDevice.setAll(searchRow(natalie, "Natalie"), searchRow(bob, "Ali Baba"))
        composeRule.runOnIdle { state.bumpFollowRevision() }
        awaitText("Ali Baba")
        source.directoryStreams.single().fail()
        tap("people.retry")
        awaitDirectory(2)
        composeRule.waitForIdle()
        assertListedInOrder("Natalie", "Ali Baba")
    }

    /** A tap in the same frame as an edit belongs to the old query and sends neither text. */
    @Test fun tapInTheFrameOfAnEditSendsNothing() {
        open()
        type("Bob")
        awaitOffer(DIRECTORY)
        val setText =
            composeRule
                .onNode(hasSetTextAction())
                .fetchSemanticsNode()
                .config[SemanticsActions.SetText]
                .action!!
        val tap =
            composeRule
                .onNodeWithTag(DIRECTORY)
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnUiThread {
            setText(AnnotatedString("Bob secret"))
            tap()
        }
        awaitOffer(DIRECTORY)
        assertTrue("Bob secret" in source.deviceQueries)
        assertEquals(emptyList<String>(), source.external)
    }

    /** Cancel stops the native work and leaves the action available again. */
    @Test fun cancelStopsTheDirectory() {
        open()
        type("Bob")
        tap(DIRECTORY)
        awaitDirectory(1)
        composeRule.onNodeWithTag("people.lookup_cancel").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(TIMEOUT) { source.directoryStreams.single().closed }
        awaitOffer(DIRECTORY)
        assertEquals(listOf("Bob"), source.external)
    }

    /** Offline directory search says so and retries only when asked. */
    @Test fun failedDirectoryRetriesOnRequest() {
        open()
        type("Bob")
        tap(DIRECTORY)
        awaitDirectory(1)
        source.directoryStreams.single().fail()
        awaitText(text(R.string.user_search_directory_failed, "Vertex"))
        composeRule.onNodeWithText(text(R.string.user_search_device_empty)).assertDoesNotExist()
        assertEquals(listOf("Bob"), source.external)
        tap("people.retry")
        awaitDirectory(2)
        source.directoryStreams.last().complete(searchRow(bob, "Bob"))
        composeRule.waitUntil(TIMEOUT) {
            composeRule.onAllNodesWithTag("creation.person.$bob").fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("Bob").fetchSemanticsNodes().size > 1
        }
        assertEquals(listOf("Bob", "Bob"), source.external)
    }

    /** An exact address goes to its domain only, and a failure never widens to the directory. */
    @Test fun addressAsksOnlyItsDomainAndFailureDoesNotBroaden() {
        open()
        type("bob@example.com")
        awaitOffer(ADDRESS)
        composeRule.onNodeWithText(text(R.string.user_search_address_action, "example.com")).assertIsDisplayed()
        tap(ADDRESS)
        awaitText(text(R.string.user_search_address_searching, "example.com"))
        source.addressAnswers.trySend(null)
        awaitText(text(R.string.user_search_address_unverified))
        assertEquals(listOf("bob@example.com"), source.addressLookups.toList())
        assertEquals(emptyList<String>(), source.directoryQueries.toList())
        tap("people.retry_address")
        composeRule.waitUntil(TIMEOUT) { source.addressLookups.size == 2 }
        assertEquals(emptyList<String>(), source.directoryQueries.toList())
    }

    /** A verified address replaces the search, so nothing is left to send. */
    @Test fun verifiedAddressEndsTheSearch() {
        open()
        type("example.com")
        tap(ADDRESS)
        composeRule.waitUntil(TIMEOUT) { source.addressLookups.isNotEmpty() }
        source.addressAnswers.trySend(bob)
        composeRule.waitUntil(TIMEOUT) {
            composeRule.onAllNodesWithTag("people.lookup_cancel").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(DIRECTORY).assertDoesNotExist()
        composeRule.onNodeWithTag(ADDRESS).assertDoesNotExist()
        assertEquals(emptyList<String>(), source.directoryQueries.toList())
        assertEquals(1, source.addressLookups.size)
    }

    /** Leaving, switching account or signing out closes the search and authorizes nothing afterwards. */
    @Test fun leavingCancels() = replacementCancels { visible.value = false }

    /** Switching account stops a running directory search and drops its late result. */
    @Test fun accountSwitchCancels() = replacementCancels { state.replaceActiveAccountForTest("second") }

    /** Signing out stops a running directory search and drops its late result. */
    @Test fun signOutCancels() = replacementCancels { state.signOutInProgress = true }

    /** A new native runtime stops a running directory search and drops its late result. */
    @Test fun runtimeReplacementCancels() = replacementCancels { state.replaceRuntimeForTest() }

    /** Runs [replace] during a directory search and checks that it is closed, not repeated, and shows nothing late. */
    private fun replacementCancels(replace: () -> Unit) {
        open()
        type("Bob")
        tap(DIRECTORY)
        awaitDirectory(1)
        composeRule.runOnIdle(replace)
        composeRule.waitUntil(TIMEOUT) { source.directoryStreams.single().closed }
        source.directoryStreams.single().complete(searchRow(bob, "Late Bob"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Late Bob").assertDoesNotExist()
        assertEquals(listOf("Bob"), source.external)
    }

    /** Shows the picker under test with two accounts and the recording search source. */
    private fun open() {
        state =
            emptyAppState(
                accounts = listOf(testAccount("first", "a".repeat(64)), testAccount("second", "c".repeat(64))),
                activeAccountRef = "first",
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalRecipientSearchSource provides source) {
                    val selected = remember { mutableStateListOf<RecipientSearch.Candidate>() }
                    if (visible.value) {
                        when (entry) {
                            Entry.NewMessage -> NewMessageScreen(state, {}, {}, { _, _ -> })
                            Entry.NewGroup -> NewGroupRecipientPickerScreen(state, selected, {}, {})
                            Entry.AddMembers ->
                                ContactPickerScreen(state, "Add", selected, {}, {}, autoSelectResolvedIdentifier = true)
                        }
                    }
                }
            }
        }
    }

    /** Replaces the text in the search field. */
    private fun type(query: String) = composeRule.onNode(hasSetTextAction()).performTextReplacement(query)

    /** Waits until the lookup action with [tag] is offered. */
    private fun awaitOffer(tag: String) {
        composeRule.waitUntil(TIMEOUT) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Taps the lookup action with [tag] once it is offered. */
    private fun tap(tag: String) {
        awaitOffer(tag)
        composeRule.onNodeWithTag(tag).performClick()
    }

    /** Waits until [value] is on screen. */
    private fun awaitText(value: String) {
        composeRule.waitUntil(TIMEOUT) { composeRule.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Waits until [count] directory searches have been opened. */
    private fun awaitDirectory(count: Int) = composeRule.waitUntil(TIMEOUT) { source.directoryStreams.size == count }

    /** Checks that [first] is shown above [second]. */
    private fun assertListedInOrder(
        first: String,
        second: String,
    ) {
        val (upper, lower) =
            listOf(first, second).map {
                val row = composeRule.onNodeWithText(it).fetchSemanticsNode()
                row.positionInRoot.y
            }
        assertTrue("$first at $upper should be above $second at $lower", upper < lower)
    }

    /** Reads the app string for [id]. */
    private fun text(
        id: Int,
        vararg args: Any,
    ) = context.getString(id, *args)

    companion object {
        private const val TIMEOUT = 5_000L
        private const val DIRECTORY = "people.lookup.directory"
        private const val ADDRESS = "people.lookup.address"

        /** Runs every test for each recipient picker. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun entries() = Entry.entries.map { arrayOf(it) }
    }
}

/** Replaces the profiles this device holds. */
private fun <T> MutableList<T>.setAll(vararg rows: T) {
    clear()
    addAll(rows)
}

/** Moves the revision a completed follow or unfollow moves. */
private fun WhiteNoiseAppState.bumpFollowRevision() = setDelegate("relationshipRevision") { (it as Long) + 1 }

/** Publishes a new native runtime generation, as a restart does. */
private fun WhiteNoiseAppState.replaceRuntimeForTest() = setDelegate("runtimeGeneration") { (it as Int) + 1 }

/** Moves a privately set Compose state of the app to its [next] value. */
@Suppress("UNCHECKED_CAST")
private fun WhiteNoiseAppState.setDelegate(
    name: String,
    next: (Any) -> Any,
) {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("$name\$delegate").apply { isAccessible = true }
    val delegate = field.get(this) as androidx.compose.runtime.MutableState<Any>
    delegate.value = next(delegate.value)
}
