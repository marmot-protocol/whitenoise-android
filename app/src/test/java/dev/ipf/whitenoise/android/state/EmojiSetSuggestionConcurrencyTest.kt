package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EmojiSetInstallResultFfi
import dev.ipf.marmotkit.EmojiSkipFfi
import dev.ipf.marmotkit.EmojiSkipReasonFfi
import dev.ipf.marmotkit.InstalledEmojiSetStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserEmojiListFfi
import dev.ipf.whitenoise.android.ui.settings.emojiSetImageHosts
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

/** Read ownership and row decisions while discovery and installs overlap (#5819). */
@OptIn(ExperimentalCoroutinesApi::class)
class EmojiSetSuggestionConcurrencyTest {
    private val set = emojiSetFixture()
    private val installed = set.copy(installed = InstalledEmojiSetStateFfi(set.eventIdHex, 0u, 0u, 1u, 10u, false))

    /** Refresh retires the older read even when it finishes after the fresh post-discovery read. */
    @Test fun refreshReplacesInflightListRead() =
        runTest {
            for (fail in listOf(false, true)) {
                val backend = FakeEmojiSetsBackend()
                val old = CompletableDeferred<UserEmojiListFfi>()
                val discovery = CompletableDeferred<Boolean>()
                backend.onUserList = { old.await() }
                backend.onDiscover = { discovery.await() }
                val controller = controller(backend)
                val read = launch { controller.loadSuggestions() }
                runCurrent()
                val refresh = launch { controller.discover("") }
                runCurrent()
                controller.loadSuggestions()
                assertEquals(listOf("userList", "discover"), backend.relayReads)
                val newer = set.copy(eventIdHex = "new")
                backend.onUserList = { userEmojiList(listOf(newer)) }
                discovery.complete(true)
                refresh.join()
                assertEquals(listOf("userList", "discover", "userList"), backend.relayReads)
                if (fail) old.completeExceptionally(IllegalStateException("offline")) else old.complete(userEmojiList())
                read.join()
                assertEquals(listOf(newer), controller.state.suggestedSets())
                assertNull(controller.state.suggestions.notice)
                assertFalse(controller.state.suggestions.loading)
            }
        }

    /** Discovery failures and operations skipped while busy or closed must not trigger a list read. */
    @Test fun failedOrSkippedDiscoveryDoesNotReadList() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val controller = controller(backend)
            backend.onDiscover = { error("offline") }
            controller.discover("")
            assertEquals(listOf("discover"), backend.relayReads)
            val pending = CompletableDeferred<Unit>()
            backend.beforeSets = { pending.await() }
            val load = launch { controller.load() }
            runCurrent()
            controller.discover("")
            assertEquals(listOf("discover"), backend.relayReads)
            pending.complete(Unit)
            load.join()
            controller.close()
            controller.discover("")
            assertEquals(listOf("discover"), backend.relayReads)
        }

    /** Retry and manual refresh wait for the opening discovery to finish. */
    @Test fun openingDiscoveryBlocksListReads() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            val pending = CompletableDeferred<Boolean>()
            backend.onDiscover = { pending.await() }
            val controller = controller(backend)
            val discovery = launch { controller.discoverInBackground() }
            runCurrent()
            controller.loadSuggestions()
            controller.discover("")
            assertEquals(listOf("discover"), backend.relayReads)
            pending.complete(true)
            discovery.join()
            controller.loadSuggestions()
            assertEquals(listOf("discover", "userList"), backend.relayReads)
        }

    /** Search blocks Retry regardless of the previous read's loading, error or incomplete state. */
    @Test fun searchBlocksListReads() =
        runTest {
            for (notice in listOf(null, EmojiSetSuggestionNotice.Error, EmojiSetSuggestionNotice.Incomplete)) {
                val backend = FakeEmojiSetsBackend()
                val pending = CompletableDeferred<UserEmojiListFfi>()
                backend.onUserList = {
                    when (notice) {
                        null -> pending.await()
                        EmojiSetSuggestionNotice.Error -> error("offline")
                        EmojiSetSuggestionNotice.Incomplete -> userEmojiList(complete = false)
                    }
                }
                val controller = controller(backend)
                val read = launch { controller.loadSuggestions() }
                runCurrent()
                controller.restoreSearch("forest")
                controller.loadSuggestions()
                assertEquals(listOf("userList"), backend.relayReads)
                assertTrue(controller.state.suggestedSets().isEmpty())
                pending.complete(userEmojiList(listOf(set)))
                read.join()
                assertTrue(controller.state.suggestedSets().isEmpty())
            }
        }

    /** A stale success or failure cannot erase an installing row, its Cancel, or its completed result. */
    @Test fun lateReadsCannotOverwriteInstall() =
        runTest {
            for (afterInstall in listOf(false, true)) {
                for (fail in listOf(false, true)) {
                    val backend = FakeEmojiSetsBackend()
                    backend.onUserList = { userEmojiList(listOf(set)) }
                    val controller = controller(backend)
                    controller.loadSuggestions()
                    val pending = CompletableDeferred<UserEmojiListFfi>()
                    backend.onUserList = { pending.await() }
                    val read = launch { controller.loadSuggestions() }
                    runCurrent()
                    val install = launch { controller.installSuggestion(set) }
                    runCurrent()
                    controller.loadSuggestions()
                    assertEquals(2, backend.relayReads.size)
                    if (afterInstall) {
                        backend.listing = listOf(installed)
                        backend.install.result.complete(EmojiSetInstallResultFfi(installed, 1u, emptyList()))
                        install.join()
                    }
                    if (fail) {
                        pending.completeExceptionally(IllegalStateException("offline"))
                    } else {
                        pending.complete(userEmojiList())
                    }
                    read.join()
                    assertEquals(listOf(set), controller.state.suggestions.candidates)
                    assertNull(controller.state.suggestions.notice)
                    assertFalse(controller.state.suggestions.loading)
                    if (!afterInstall) {
                        assertEquals(set.coordinate, controller.state.suggestions.installing)
                        assertTrue(controller.state.progress != null)
                        controller.cancelInstall()
                        install.join()
                    } else {
                        assertTrue(controller.state.suggestedSets().isEmpty())
                    }
                }
            }
        }

    /** Neither stale success nor stale failure may reverse a changed-version or missing-set decision. */
    @Test fun lateReadsCannotUndoVersionDecision() =
        runTest {
            for (missing in listOf(false, true)) {
                for (fail in listOf(false, true)) {
                    val backend = FakeEmojiSetsBackend()
                    backend.onUserList = { userEmojiList(listOf(set)) }
                    val controller = controller(backend)
                    controller.loadSuggestions()
                    val pending = CompletableDeferred<UserEmojiListFfi>()
                    backend.onUserList = { pending.await() }
                    val read = launch { controller.loadSuggestions() }
                    runCurrent()
                    val current = set.copy(eventIdHex = "new").takeUnless { missing }
                    backend.stored[set.coordinate] = current
                    controller.installSuggestion(set)
                    if (fail) {
                        pending.completeExceptionally(IllegalStateException("offline"))
                    } else {
                        pending.complete(userEmojiList(listOf(set)))
                    }
                    read.join()
                    assertEquals(listOfNotNull(current), controller.state.suggestedSets())
                    val expected = if (missing) EmojiSetNotice.NotFound else EmojiSetNotice.Changed
                    assertEquals(expected, controller.state.notice)
                    assertNull(controller.state.suggestions.notice)
                    assertEquals(0, backend.newInstallCalls)
                }
            }
        }

    /** A missing set reported by install.run removes the row just like the initial version check. */
    @Test fun nativeNotFoundDropsSuggestion() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(set)) }
            backend.install.result.completeExceptionally(MarmotKitException.EmojiSetNotFound())
            val controller = controller(backend)
            controller.loadSuggestions()
            controller.installSuggestion(set)
            assertEquals(listOf(set.eventIdHex), backend.install.attempts)
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(EmojiSetNotice.NotFound, controller.state.notice)
        }

    /** A failed lookup after native Changed must never leave the old row actionable. */
    @Test fun changedReloadFailureDropsSuggestion() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(set)) }
            backend.beforeNewInstall = { backend.beforeCurrent = { error("unavailable") } }
            backend.install.result.completeExceptionally(MarmotKitException.EmojiSetChanged("new"))
            val controller = controller(backend)
            controller.loadSuggestions()
            controller.installSuggestion(set)
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(EmojiSetNotice.Changed, controller.state.notice)
        }

    /** A changed version already installed elsewhere refreshes Installed before hiding its suggestion. */
    @Test fun changedInstalledVersionRefreshesProjection() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(set)) }
            val controller = controller(backend)
            controller.loadSuggestions()
            val current = installed.copy(eventIdHex = "new")
            backend.stored[set.coordinate] = current
            backend.listing = listOf(current)
            controller.installSuggestion(set)
            assertEquals(listOf(current), controller.state.sets)
            assertTrue(controller.state.suggestedSets().isEmpty())
            assertEquals(EmojiSetNotice.Changed, controller.state.notice)
            assertEquals(0, backend.newInstallCalls)
        }

    /** Removing an installed set restores a suggestion whose preview has no stale installed snapshot. */
    @Test fun removedSuggestionClearsStaleInstalledMetadata() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.set = installed
            backend.onUserList = { userEmojiList(listOf(installed)) }
            val controller = controller(backend)
            controller.load()
            controller.loadSuggestions()
            assertTrue(controller.state.suggestedSets().isEmpty())
            controller.show(installed)
            controller.remove()
            controller.dismissPreview()
            val suggestion = controller.state.suggestedSets().single()
            assertNull(suggestion.installed)
            controller.show(suggestion)
            assertNull(controller.state.preview?.installed)
        }

    /** Partial installs report their skipped entries until another set is opened. */
    @Test fun suggestionInstallReportsSkipsAndShowClearsThem() =
        runTest {
            val backend = FakeEmojiSetsBackend()
            backend.onUserList = { userEmojiList(listOf(set)) }
            backend.listing = listOf(installed)
            val skipped = listOf(EmojiSkipFfi(null, "missing", EmojiSkipReasonFfi.DOWNLOAD_FAILED))
            backend.install.result.complete(EmojiSetInstallResultFfi(installed, 1u, skipped))
            val controller = controller(backend)
            controller.loadSuggestions()
            controller.installSuggestion(set)
            assertEquals(1, controller.state.installedWithSkips)
            controller.show(installed)
            assertNull(controller.state.installedWithSkips)
        }

    /** Opening discovery finishing during a local install defers suggestions until the install finishes. */
    @Test fun openingSuggestionsRunAfterConcurrentLocalInstallFinishes() =
        runTest {
            val localSet =
                set.copy(
                    coordinate = "30030:${"3".repeat(64)}:local",
                    eventIdHex = "e".repeat(64),
                )
            val localInstalled =
                localSet.copy(
                    installed = InstalledEmojiSetStateFfi(localSet.eventIdHex, 0u, 0u, 1u, 10u, false),
                )
            val discoveryGate = CompletableDeferred<Unit>()
            val backend = FakeEmojiSetsBackend()
            backend.listing = listOf(localSet)
            backend.stored[localSet.coordinate] = localSet
            backend.stored[set.coordinate] = set
            backend.onDiscover = {
                discoveryGate.await()
                true
            }
            backend.onUserList = { userEmojiList(listOf(set)) }
            val controller = controller(backend)
            val library = EmojiSetLibrary()
            val openJob = launch { controller.openBrowser(library, "account", 1) }
            runCurrent()
            assertTrue(controller.state.discovering)

            controller.show(localSet)
            val installJob = launch { controller.install() }
            runCurrent()
            assertTrue(controller.state.busy)

            discoveryGate.complete(Unit)
            openJob.join()
            assertTrue(controller.state.suggestedSets().isEmpty())

            backend.listing = listOf(localInstalled)
            backend.install.result.complete(EmojiSetInstallResultFfi(localInstalled, 1u, emptyList()))
            installJob.join()
            assertEquals(listOf(set), controller.state.suggestedSets())
            assertEquals(listOf("discover", "userList"), backend.relayReads)
        }

    /** Settings preview opens a stored suggested set outside the capped listing even while relays are offline. */
    @Test fun previewUsesStoredMetadataWhenSetOutsideListingAndRelaysOffline() =
        runTest {
            val other =
                set.copy(
                    coordinate = "30030:${"4".repeat(64)}:listed",
                    eventIdHex = "f".repeat(64),
                )
            val backend = FakeEmojiSetsBackend()
            backend.listing = listOf(other)
            backend.stored[set.coordinate] = set
            backend.onFetch = { error("offline") }
            val controller = EmojiSetsController(backend, personalList = false) {}
            controller.preview(set.coordinate)
            assertEquals(set, controller.state.preview)
            assertNull(controller.state.notice)
        }

    /** Host extraction rejects authority differentials, strips BiDi/control chars, and deduplicates trailing dots. */
    @Test fun imageHostsRejectsDifferentialsAndNormalizesTrailingDots() {
        val sampleEmoji = set.emoji.first()
        val hostile =
            set.copy(
                imageUrl = "https://evil.example\\@trusted.example/cover.png",
                emoji =
                    listOf(
                        sampleEmoji.copy(url = "https://CDN.Example./a.png"),
                        sampleEmoji.copy(url = "https://cdn.example/b.png"),
                        sampleEmoji.copy(url = "https://\u202Espoof.example/c.png"),
                        sampleEmoji.copy(url = "https://good.example:8443/d.png"),
                    ),
            )
        assertEquals(listOf("cdn.example", "good.example"), emojiSetImageHosts(hostile))
    }

    /** Replacing a suggestion with a zero-emoji version drops the suggestion row cleanly. */
    @Test fun replacingSuggestionWithEmptySetDropsRow() {
        val empty = set.copy(emoji = emptyList())
        val updated = EmojiSetSuggestions(candidates = listOf(set)).replacing(set.coordinate, empty)
        assertTrue(updated.candidates.isEmpty())
    }

    /** Gives each race scenario its own personal-list owner and native operation state. */
    private fun controller(backend: FakeEmojiSetsBackend) = EmojiSetsController(backend, personalList = true) {}
}
