package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EmojiSetEmojiFfi
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetInstallProgressFfi
import dev.ipf.marmotkit.EmojiSetInstallResultFfi
import dev.ipf.marmotkit.EmojiSkipFfi
import dev.ipf.marmotkit.EmojiSkipReasonFfi
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.marmotkit.InstalledEmojiSetStateFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EmojiSetsControllerTest {
    private class Harness(
        configure: FakeEmojiSetsBackend.() -> Unit = {},
    ) {
        val backend = FakeEmojiSetsBackend().apply(configure)
        var changes = 0
        val controller = EmojiSetsController(backend) { changes++ }
        val state get() = controller.state
        val install get() = backend.install
        val attempts get() = backend.install.attempts

        suspend fun showAndInstall(target: EmojiSetFfi = backend.set) {
            controller.show(target)
            controller.install()
        }

        fun completeInstall(
            set: EmojiSetFfi,
            count: UInt = 1u,
            skips: List<EmojiSkipFfi> = emptyList(),
        ) {
            install.result.complete(EmojiSetInstallResultFfi(set, count, skips))
        }

        fun assertIdleNoChanges() {
            assertTrue(attempts.isEmpty())
            assertFalse(state.busy)
            assertNull(state.progress)
            assertEquals(0, changes)
        }
    }

    private fun EmojiSetFfi.withBear() = copy(emoji = emoji + emoji.first().copy(shortcode = "forest-bear"))

    private fun installedState(
        eventId: String = "old",
        count: UInt = 1u,
        updateAvailable: Boolean = false,
    ) = InstalledEmojiSetStateFfi(eventId, 0u, 0u, count, 100u, updateAvailable)

    @Test
    fun cancelWhileProgressIsVisible() =
        runTest {
            val previous = installedState("previous", updateAvailable = true)
            val h = Harness { set = set.copy(installed = previous) }
            h.controller.show(h.backend.set)
            val job = launch { h.controller.install() }
            runCurrent()
            assertEquals(0u, h.state.progress?.completedEmoji)
            h.install.report = EmojiSetInstallProgressFfi(1u, 2u, 100u)
            advanceTimeBy(200)
            runCurrent()
            assertEquals(1u, h.state.progress?.completedEmoji)
            h.controller.cancelInstall()
            assertTrue(h.state.cancelling)
            job.join()
            assertEquals(EmojiSetNotice.Cancelled, h.state.notice)
            assertNull(h.state.progress)
            assertEquals(previous, h.state.preview?.installed)
            assertTrue(h.install.closed)
            assertEquals(0, h.changes)
        }

    @Test
    fun closeDuringMetadataReadPreventsInstallAdmission() =
        runTest {
            val metadataReady = CompletableDeferred<Unit>()
            val h = Harness { beforeCurrent = { metadataReady.await() } }
            h.controller.show(h.backend.set)
            val job = launch { h.controller.install() }
            runCurrent()
            assertTrue(h.state.busy)
            assertEquals(0, h.backend.newInstallCalls)
            h.controller.close()
            metadataReady.complete(Unit)
            job.join()
            assertEquals(0, h.backend.newInstallCalls)
            h.assertIdleNoChanges()
        }

    @Test
    fun closeDuringHandleCreationCancelsBeforeRun() =
        runTest {
            val h = Harness()
            h.backend.beforeNewInstall = h.controller::close
            h.showAndInstall()
            assertEquals(1, h.backend.newInstallCalls)
            assertEquals(1, h.install.cancelCalls)
            assertTrue(h.install.closed)
            assertEquals(EmojiSetNotice.Cancelled, h.state.notice)
            h.assertIdleNoChanges()
        }

    @Test
    fun newVersionRequiresAnotherInstallTap() =
        runTest {
            val h = Harness()
            h.controller.show(h.backend.set)
            val newVersion = h.backend.set.copy(eventIdHex = "new")
            h.backend.set = newVersion
            h.install.result.completeExceptionally(MarmotKitException.EmojiSetChanged("new"))
            h.controller.install()
            assertTrue(h.attempts.isEmpty())
            assertEquals(newVersion, h.state.preview)
            assertEquals(EmojiSetNotice.Changed, h.state.notice)
            assertFalse(h.state.busy)
            assertEquals(0, h.changes)
        }

    @Test
    fun installAndRemoveRefreshPickerAndBrowser() =
        runTest {
            val h = Harness()
            val installed = h.backend.set.copy(installed = installedState())
            h.completeInstall(installed)
            h.showAndInstall()
            assertEquals(installed, h.state.preview)
            assertEquals(1, h.changes)
            h.controller.remove()
            assertNull(h.state.preview?.installed)
            assertEquals(listOf(h.backend.set), h.state.sets)
            assertEquals(2, h.changes)
        }

    @Test
    fun partialFirstInstallReportsSkipsAndRefreshesThePicker() =
        runTest {
            val h = Harness { set = set.withBear() }
            val partial = h.backend.set.copy(installed = installedState(h.backend.set.eventIdHex))
            val skip = EmojiSkipFfi(null, "forest-bear", EmojiSkipReasonFfi.DOWNLOAD_FAILED)
            h.completeInstall(partial, skips = listOf(skip))
            h.showAndInstall()
            assertEquals(listOf(h.backend.set.eventIdHex), h.attempts)
            assertEquals(partial, h.state.preview)
            assertEquals(1, h.state.installedWithSkips)
            assertEquals(1, h.changes)
        }

    @Test
    fun sameVersionInstallPreservesPartialAndCompleteSnapshots() =
        runTest {
            val set = emojiSetFixture().withBear()
            for (count in listOf(1u, 2u)) {
                for (updateAvailable in listOf(false, true)) {
                    val current = set.copy(installed = installedState(set.eventIdHex, count, updateAvailable))
                    val h = Harness { this.set = current }
                    h.completeInstall(current, count)
                    h.showAndInstall(set)
                    assertEquals(current, h.state.preview)
                    assertEquals(0, h.backend.removals)
                    h.assertIdleNoChanges()
                }
            }
        }

    @Test
    fun newerAvailableVersionInstallsAndRefreshesThePicker() =
        runTest {
            val previous = installedState("previous", updateAvailable = true)
            val h = Harness { set = set.copy(installed = previous) }
            val done = previous.copy(eventIdHex = h.backend.set.eventIdHex, updateAvailable = false)
            val updated = h.backend.set.copy(installed = done)
            h.completeInstall(updated)
            h.showAndInstall()
            assertEquals(listOf(h.backend.set.eventIdHex), h.attempts)
            assertEquals(updated, h.state.preview)
            assertEquals(1, h.changes)
            assertEquals(0, h.backend.removals)
        }

    @Test
    fun installedCodesMatchSendableTagAlphabetAndPrecedence() {
        val first = installedEmojiFixture("ship-it", "first")
        val second = installedEmojiFixture("ship-it", "second")
        val long = installedEmojiFixture("a".repeat(64), "first")
        val builtin = installedEmojiFixture("marmot", "first")
        assertEquals(
            mapOf(":ship-it:" to first, ":${long.shortcode}:" to long),
            installedEmojiByCode(listOf(first, second, long, builtin)),
        )
    }

    @Test
    fun stalePartialPreviewCannotReinstallACompletedSet() =
        runTest {
            val h = Harness()
            val partial =
                h.backend.set
                    .withBear()
                    .copy(installed = installedState())
            val complete = partial.copy(installed = partial.installed!!.copy(emojiCount = 2u))
            h.controller.show(partial)
            h.backend.set = complete
            h.completeInstall(partial)
            h.controller.install()
            assertTrue(h.attempts.isEmpty())
            assertEquals(complete, h.state.preview)
            assertEquals(0, h.changes)
        }

    @Test
    fun backgroundSyncKeepsRowsUsable() =
        runTest {
            val relays = CompletableDeferred<Boolean>()
            val h = Harness { onDiscover = { relays.await() } }
            val sync = async { h.controller.discoverInBackground() }
            runCurrent()
            assertTrue(h.state.discovering)
            assertFalse(h.state.busy)
            h.controller.discover("forest")
            assertEquals(1, h.backend.discoverCalls)
            h.controller.show(h.backend.set)
            assertEquals(h.backend.set, h.state.preview)
            relays.complete(true)
            assertTrue(sync.await())
            assertFalse(h.state.discovering)
            assertEquals(listOf(h.backend.set), h.state.sets)
        }

    @Test
    fun searchResultsAreMarkedUntilTheSearchIsCleared() =
        runTest {
            val h = Harness()
            h.controller.discover("forest")
            assertTrue(h.state.searched)
            h.controller.discover(" ")
            assertFalse(h.state.searched)
        }

    @Test
    fun backgroundSyncNoticeNeverCoversAPreview() =
        runTest {
            val cases =
                listOf<Pair<suspend () -> Boolean, EmojiSetNotice>>(
                    Pair({ false }, EmojiSetNotice.DiscoveryIncomplete),
                    Pair({ error("relay failure") }, EmojiSetNotice.Error),
                )
            cases.forEach { (outcome, notice) ->
                listOf(false, true).forEach { previewOpen ->
                    val h = Harness { onDiscover = outcome }
                    if (previewOpen) h.controller.show(h.backend.set)
                    assertFalse(h.controller.discoverInBackground())
                    assertEquals(if (previewOpen) null else notice, h.state.notice)
                    assertFalse(h.state.discovering)
                    if (previewOpen) h.controller.dismissPreview()
                    assertEquals(notice, h.state.notice)
                }
            }
        }

    @Test
    fun backgroundSyncClearsAFailedOpeningRead() =
        runTest {
            val h = Harness { beforeSets = { error("read failure") } }
            h.controller.load()
            assertEquals(EmojiSetNotice.Error, h.state.notice)
            h.backend.beforeSets = {}
            assertTrue(h.controller.discoverInBackground())
            assertNull(h.state.notice)
            assertEquals(listOf(h.backend.set), h.state.sets)
        }

    @Test
    fun staleSyncReadCannotOverwriteANewerList() =
        runTest {
            val staleRead = CompletableDeferred<Unit>()
            val h =
                Harness {
                    set = set.copy(installed = installedState())
                    beforeSets = { staleRead.await() }
                }
            val sync = launch { h.controller.discoverInBackground() }
            runCurrent()
            h.backend.beforeSets = {}
            h.controller.show(h.backend.set)
            h.controller.remove()
            staleRead.complete(Unit)
            sync.join()
            assertEquals(listOf(h.backend.set), h.state.sets)
            assertNull(
                h.state.sets
                    .single()
                    .installed,
            )
        }

    @Test
    fun failedSyncReadKeepsARemovalsList() =
        runTest {
            val relays = CompletableDeferred<Boolean>()
            val h =
                Harness {
                    set = set.copy(installed = installedState())
                    onDiscover = { relays.await() }
                }
            val sync = launch { h.controller.discoverInBackground() }
            runCurrent()
            h.controller.show(h.backend.set)
            val removalRead = CompletableDeferred<Unit>()
            h.backend.beforeSets = { removalRead.await() }
            val removal = launch { h.controller.remove() }
            runCurrent()
            h.backend.beforeSets = { error("read failure") }
            relays.complete(true)
            sync.join()
            removalRead.complete(Unit)
            removal.join()
            assertNull(
                h.state.sets
                    .single()
                    .installed,
            )
        }
}

private class FakeEmojiSetsBackend : EmojiSetsBackend {
    var set = emojiSetFixture()
    val install = FakeEmojiSetInstall()
    var removals = 0
    var newInstallCalls = 0
    var beforeCurrent: suspend () -> Unit = {}
    var beforeNewInstall: () -> Unit = {}
    var beforeSets: suspend () -> Unit = {}
    var onDiscover: suspend () -> Boolean = { true }
    var discoverCalls = 0

    override suspend fun sets(search: String?): List<EmojiSetFfi> = listOf(set).also { beforeSets() }

    override suspend fun discover(search: String?): Boolean {
        discoverCalls++
        return onDiscover()
    }

    override suspend fun fetch(input: String) = set

    override suspend fun current(coordinate: String): EmojiSetFfi {
        beforeCurrent()
        return set
    }

    override suspend fun cover(set: EmojiSetFfi) = byteArrayOf()

    override suspend fun emojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ) = byteArrayOf()

    override suspend fun installedEmojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ) = byteArrayOf()

    override fun newInstall(): EmojiSetInstall {
        newInstallCalls++
        beforeNewInstall()
        return install
    }

    override suspend fun remove(coordinate: String) {
        removals++
        set = set.copy(installed = null)
    }
}

private class FakeEmojiSetInstall : EmojiSetInstall {
    var report = EmojiSetInstallProgressFfi(0u, 2u, 0u)
    val attempts = mutableListOf<String>()
    val result = CompletableDeferred<EmojiSetInstallResultFfi>()
    var closed = false
    var cancelCalls = 0

    override suspend fun run(set: EmojiSetFfi): EmojiSetInstallResultFfi {
        attempts += set.eventIdHex
        return result.await()
    }

    override fun progress() = report

    override fun cancel() {
        cancelCalls++
        result.completeExceptionally(MarmotKitException.EmojiSetInstallCancelled())
    }

    override fun close() {
        closed = true
    }
}

internal fun emojiSetFixture(): EmojiSetFfi {
    val pubkey = "1".repeat(64)
    val fox = listOf(EmojiSetEmojiFfi("forest-fox", "https://emoji.example/fox.png"))
    val desc = "A few small creatures for your messages."
    return EmojiSetFfi(
        "30030:$pubkey:forest",
        30030u,
        pubkey,
        "forest",
        "old",
        0u,
        "Forest friends",
        desc,
        "https://emoji.example/cover.png",
        fox,
        emptyList(),
        0u,
        null,
    )
}

internal fun installedEmojiFixture(
    code: String,
    set: String,
): InstalledCustomEmojiFfi {
    val pubkey = "1".repeat(64)
    val hash = "a".repeat(64)
    return InstalledCustomEmojiFfi(set, "Forest friends", pubkey, code, "image/png", 32u, 32u, 1u, hash, 100u, false)
}
