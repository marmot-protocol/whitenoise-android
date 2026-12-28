package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetInstallResultFfi
import dev.ipf.marmotkit.InstalledEmojiSetStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserEmojiListFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The browser's suggestions from the account's own emoji list (#5819). */
@OptIn(ExperimentalCoroutinesApi::class)
class EmojiSetSuggestionsControllerTest {
    private val installedState = InstalledEmojiSetStateFfi("old", 0u, 0u, 1u, 100u, false)
    private val installed = emojiSetFixture().copy(installed = installedState)
    private val meadow = suggestedSet("meadow")
    private val river = suggestedSet("river")

    /** A list with nothing in it, read with every relay answering, leaves no section, notice or Retry. */
    @Test
    fun completeEmptyListOmitsSection() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val controller = personalController(backend)
            controller.loadSuggestions()
            assertEquals(EmojiSetSuggestions(), controller.state.suggestions)
            assertTrue(controller.state.suggestedSets().isEmpty())
        }

    /** Installed sets and repeats never become suggestions; the rest keep the list's order. */
    @Test
    fun suggestionsSkipInstalledAndRepeatedSets() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.listing = listOf(installed)
            backend.onUserList = { userEmojiList(listOf(river, installed, meadow, river)) }
            val controller = personalController(backend)
            controller.load()
            controller.loadSuggestions()
            assertEquals(listOf(river, meadow), controller.state.suggestedSets())
            assertNull(controller.state.suggestions.notice)
        }

    /** Every listed set installed, or only missing references left, is a successful empty result. */
    @Test
    fun allInstalledOrMissingOmitsSection() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.listing = listOf(installed)
            backend.onUserList = { userEmojiList(listOf(installed), missing = listOf("30030:${"2".repeat(64)}:gone")) }
            val controller = personalController(backend)
            controller.load()
            controller.loadSuggestions()
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertNull(controller.state.suggestions.notice)
        }

    /** A failed read or an incomplete read without a list drops the earlier rows behind one Retry notice. */
    @Test
    fun failureAndIncompleteEmptyClearRows() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            val controller = personalController(backend)
            controller.loadSuggestions()
            assertEquals(listOf(meadow), controller.state.suggestedSets())

            backend.onUserList = { throw MarmotKitException.EmojiSetNetwork("offline") }
            controller.loadSuggestions()
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(EmojiSetSuggestionNotice.Error, controller.state.suggestions.notice)

            backend.onUserList = { userEmojiList(complete = false) }
            controller.loadSuggestions()
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(EmojiSetSuggestionNotice.Incomplete, controller.state.suggestions.notice)
            assertFalse(controller.state.suggestions.loading)
        }

    /** A partial read keeps the sets it resolved and still offers Retry. */
    @Test
    fun partialReadKeepsResolvedSets() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(meadow), complete = false) }
            val controller = personalController(backend)
            controller.loadSuggestions()
            assertEquals(listOf(meadow), controller.state.suggestedSets())
            assertEquals(EmojiSetSuggestionNotice.Incomplete, controller.state.suggestions.notice)
        }

    /** Opening runs discovery first, since it prunes sets outside its window, then reads the list. */
    @Test
    fun openingDiscoversBeforeReadingList() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val library = EmojiSetLibrary()
            personalController(backend).openBrowser(library, ACCOUNT, 1)
            assertEquals(listOf("discover", "userList"), backend.relayReads)
            assertTrue(library.hasDiscovered(ACCOUNT, 1))

            backend.relayReads.clear()
            personalController(backend).openBrowser(library, ACCOUNT, 1)
            assertEquals(listOf("userList"), backend.relayReads)
        }

    /** Refresh reads the list again after discovery; a search and the shared-address browser never read it. */
    @Test
    fun onlyUnfilteredPersonalBrowserReadsList() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val controller = personalController(backend)
            controller.discover("forest")
            assertEquals(listOf("discover"), backend.relayReads)
            controller.discover(" ")
            assertEquals(listOf("discover", "discover", "userList"), backend.relayReads)

            backend.relayReads.clear()
            val shared = EmojiSetsController(backend, libraryChanged = {})
            shared.openBrowser(EmojiSetLibrary(), ACCOUNT, 2)
            assertEquals(listOf("discover"), backend.relayReads)
        }

    /** A suggested set outside the discovery window installs that exact version from its row and moves to Installed. */
    @Test
    fun installsSetOutsideDiscoveryWindowFromItsRow() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.listing = emptyList()
            backend.stored[meadow.coordinate] = meadow
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            var changes = 0
            val controller = personalController(backend) { changes++ }
            controller.openBrowser(EmojiSetLibrary(), ACCOUNT, 1)
            assertEquals(listOf(meadow), controller.state.suggestedSets())

            val job = launch { controller.installSuggestion(meadow) }
            runCurrent()
            assertEquals(meadow.coordinate, controller.state.suggestions.installing)
            assertTrue(controller.state.busy)
            assertNull(controller.state.preview)

            val done = meadow.copy(installed = InstalledEmojiSetStateFfi("m", 0u, 0u, 1u, 10u, false))
            backend.listing = listOf(done)
            backend.install.result.complete(EmojiSetInstallResultFfi(done, 1u, emptyList()))
            job.join()
            assertEquals(listOf(meadow.coordinate), backend.install.coordinates)
            assertEquals(listOf(meadow.eventIdHex), backend.install.attempts)
            assertEquals(1, changes)
            assertNull(controller.state.preview)
            assertNull(controller.state.suggestions.installing)
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(listOf(done), controller.state.sets)
        }

    /** A version that changed since the row was shown replaces the row and waits for another tap. */
    @Test
    fun changedVersionReplacesRowWithoutInstalling() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val newer = meadow.copy(eventIdHex = "meadow-new")
            backend.stored[meadow.coordinate] = newer
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            var changes = 0
            val controller = personalController(backend) { changes++ }
            controller.loadSuggestions()
            controller.installSuggestion(meadow)
            assertEquals(0, backend.newInstallCalls)
            assertEquals(listOf(newer), controller.state.suggestedSets())
            assertEquals(EmojiSetNotice.Changed, controller.state.notice)
            assertEquals(0, changes)
        }

    /** A version MDK finds changed during the install also replaces the row instead of retrying it. */
    @Test
    fun nativeVersionChangeReplacesRow() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val newer = meadow.copy(eventIdHex = "meadow-new")
            backend.stored[meadow.coordinate] = meadow
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            backend.install.result.completeExceptionally(MarmotKitException.EmojiSetChanged("meadow-new"))
            backend.beforeNewInstall = { backend.stored[meadow.coordinate] = newer }
            val controller = personalController(backend)
            controller.loadSuggestions()
            controller.installSuggestion(meadow)
            assertEquals(listOf(meadow.eventIdHex), backend.install.attempts)
            assertEquals(listOf(newer), controller.state.suggestedSets())
            assertEquals(EmojiSetNotice.Changed, controller.state.notice)
            assertNull(controller.state.preview)
        }

    /** A set that disappeared from MDK drops its row with the not-found notice. */
    @Test
    fun missingSetDropsRow() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.stored[meadow.coordinate] = null
            backend.onUserList = { userEmojiList(listOf(meadow, river)) }
            val controller = personalController(backend)
            controller.loadSuggestions()
            controller.installSuggestion(meadow)
            assertEquals(0, backend.newInstallCalls)
            assertEquals(listOf(river), controller.state.suggestedSets())
            assertEquals(EmojiSetNotice.NotFound, controller.state.notice)
        }

    /** A read retired by an account or screen change never lands, whether it succeeds or fails late. */
    @Test
    fun closedScreenDropsLateRead() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val response = CompletableDeferred<UserEmojiListFfi>()
            backend.onUserList = { response.await() }
            val controller = personalController(backend)
            val read = launch { controller.loadSuggestions() }
            runCurrent()
            assertTrue(controller.state.suggestions.loading)
            controller.close()
            response.complete(userEmojiList(listOf(meadow)))
            read.join()
            assertTrue(
                controller.state.suggestions.candidates
                    .isEmpty(),
            )

            val failing = CompletableDeferred<UserEmojiListFfi>()
            backend.onUserList = { failing.await() }
            val next = personalController(backend)
            val failed = launch { next.loadSuggestions() }
            runCurrent()
            next.close()
            failing.completeExceptionally(MarmotKitException.EmojiSetNetwork("offline"))
            failed.join()
            assertNull(next.state.suggestions.notice)
        }

    /** Repeated Retry taps while a read runs share that read. */
    @Test
    fun repeatedRetryCoalesces() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val response = CompletableDeferred<UserEmojiListFfi>()
            backend.onUserList = { response.await() }
            val controller = personalController(backend)
            val first = launch { controller.loadSuggestions() }
            runCurrent()
            controller.loadSuggestions()
            response.complete(userEmojiList(listOf(meadow)))
            first.join()
            assertEquals(listOf("userList"), backend.relayReads)
            assertEquals(listOf(meadow), controller.state.suggestedSets())
        }

    /** A slow list read finishing after an install cannot put the installed set back among the suggestions. */
    @Test
    fun lateListReadCannotRestoreInstalledSet() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.listing = emptyList()
            backend.stored[meadow.coordinate] = meadow
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            val controller = personalController(backend)
            controller.loadSuggestions()
            val response = CompletableDeferred<UserEmojiListFfi>()
            backend.onUserList = { response.await() }
            val read = launch { controller.loadSuggestions() }
            runCurrent()
            val done = meadow.copy(installed = InstalledEmojiSetStateFfi("m", 0u, 0u, 1u, 10u, false))
            backend.listing = listOf(done)
            backend.install.result.complete(EmojiSetInstallResultFfi(done, 1u, emptyList()))
            controller.installSuggestion(meadow)
            response.complete(userEmojiList(listOf(meadow)))
            read.join()
            assertTrue(controller.state.suggestedSets().isEmpty())
        }

    /** A search replaces the library, so its results never carry suggestions or a suggestion install. */
    @Test
    fun searchHidesSuggestions() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(meadow)) }
            val controller = personalController(backend)
            controller.loadSuggestions()
            controller.restoreSearch("forest")
            assertTrue(controller.state.suggestedSets().isEmpty())
            controller.installSuggestion(meadow)
            assertEquals(0, backend.newInstallCalls)
        }

    private fun personalController(
        backend: FakeEmojiSetsBackend,
        libraryChanged: () -> Unit = {},
    ) = EmojiSetsController(backend, personalList = true, libraryChanged = libraryChanged)

    private fun suggestedSet(identifier: String): EmojiSetFfi =
        emojiSetFixture().copy(
            coordinate = "30030:${"3".repeat(64)}:$identifier",
            authorPubkeyHex = "3".repeat(64),
            identifier = identifier,
            eventIdHex = "$identifier-v1",
            title = identifier.replaceFirstChar(Char::uppercase),
        )

    private companion object {
        const val ACCOUNT = "account"
    }
}
