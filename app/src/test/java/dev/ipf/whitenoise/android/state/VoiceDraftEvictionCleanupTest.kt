package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.coroutines.CoroutineContext

/** A persisted eviction retries independently of the origin account's group and notification subscriptions. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceDraftEvictionCleanupTest {
    @get:Rule val folder = TemporaryFolder()
    private val chat = VoiceNoteKey("evicted-account", "ab".repeat(32))

    /** A rejoined chat never restores the evicted take, and cleanup after restart leaves a new take alone. */
    @Test
    fun blockedEvictionSurvivesRejoinAndRestartsWithoutDeletingTheReplacement() =
        runTest {
            val draftRoot = folder.newFolder("voice")
            val journalRoot = folder.newFolder("evictions")
            val journal = VoiceDraftEvictionJournal(journalRoot)
            val store = VoiceDraftStore(draftRoot)
            val directory = store.recordingDirectory(chat)
            val accountDirectory = checkNotNull(directory.parentFile)
            val draft = saveTake(store, "evicted")
            val originalScope = CoroutineScope(StandardTestDispatcher(testScheduler))
            val original = VoiceDraftEvictionCleanup(journal, draftRoot, originalScope, { true }, {}, disk())
            var retiredDirectory = directory
            assertTrue(directory.setWritable(false))
            try {
                assertTrue(accountDirectory.setWritable(false))
                original.stage(chat, confirmed = true)
                assertFalse(store.purge(chat))
                original.isolate(chat)
                assertTrue(draft.file.isFile)
                assertEquals(mapOf(chat to true), journal.pending())
                originalScope.cancel()

                val restartedScope = CoroutineScope(StandardTestDispatcher(testScheduler))
                val restarted = rejoinedCleanup(journalRoot, draftRoot, restartedScope, disk())
                // The owner checks this fence before it recovers a chat, as it filters the walked index.
                assertTrue(restarted.draftStore.run { withoutFenced(draftDirectories()) }.isEmpty())
                assertFalse(restarted.draftStore.canRecord(chat))
                assertTrue(accountDirectory.setWritable(true))
                restarted.resume()
                advanceTimeBy(1_000L)
                runCurrent()

                retiredDirectory = checkNotNull(accountDirectory.listFiles()).single()
                assertTrue(retiredDirectory.resolve(draft.file.name).isFile)
                assertEquals(VoiceDraftRecovery.None, restarted.draftStore.recover(chat))
                assertTrue(restarted.draftStore.canRecord(chat))
                assertTrue(journal.pending().isEmpty())

                val replacement = saveTake(restarted.draftStore, "rejoined")
                restartedScope.cancel()
                assertTrue(retiredDirectory.setWritable(true))
                val secondRestart = rejoinedCleanup(journalRoot, draftRoot, backgroundScope, disk())
                secondRestart.resume()
                advanceTimeBy(1_000L)
                runCurrent()

                assertFalse(retiredDirectory.exists())
                assertEquals(VoiceDraftRecovery.Ready(replacement), secondRestart.draftStore.recover(chat))
            } finally {
                originalScope.cancel()
                accountDirectory.setWritable(true)
                retiredDirectory.setWritable(true)
            }
        }

    /** An old journal entry cannot purge a chat that native membership says has been rejoined. */
    @Test
    fun replayClearsTheRequestWithoutPurgingARejoinedChat() =
        runTest {
            val journal = VoiceDraftEvictionJournal(folder.newFolder("evictions"))
            assertTrue(journal.stage(chat, confirmed = false))
            val cleanup =
                VoiceDraftEvictionCleanup(
                    journal,
                    folder.newFolder("voice"),
                    backgroundScope,
                    isEvicted = { false },
                    releaseEvictedTarget = { error("active chat must never be purged") },
                    io = disk(),
                )

            cleanup.resume()
            advanceTimeBy(1_000L)
            runCurrent()

            assertTrue(journal.pending().isEmpty())
        }

    /** A restored readback survives a transient lookup failure and settles without another group update. */
    @Test
    fun failedMembershipRecheckRetriesUntilEvictionIsConfirmed() =
        runTest {
            val journal = VoiceDraftEvictionJournal(folder.newFolder("evictions"))
            assertTrue(journal.stage(chat, confirmed = false))
            var reads = 0
            val released = mutableListOf<VoiceNoteKey>()
            lateinit var cleanup: VoiceDraftEvictionCleanup
            cleanup =
                VoiceDraftEvictionCleanup(
                    journal,
                    folder.newFolder("voice"),
                    backgroundScope,
                    isEvicted = { if (reads++ == 0) null else true },
                    releaseEvictedTarget = {
                        released += it
                        cleanup.complete(it)
                    },
                    io = disk(),
                )
            cleanup.resume()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(mapOf(chat to false), journal.pending())
            assertTrue(released.isEmpty())

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(listOf(chat), released)
            assertTrue(journal.pending().isEmpty())
        }

    /** A read started for an earlier eviction cannot settle a newer request for the same chat. */
    @Test
    fun laterEvictionSupersedesAReadOfTheRejoinedChat() =
        runTest {
            val journal = VoiceDraftEvictionJournal(folder.newFolder("evictions"))
            val oldRead = CompletableDeferred<Boolean>()
            var reads = 0
            var purges = 0
            lateinit var cleanup: VoiceDraftEvictionCleanup
            cleanup =
                VoiceDraftEvictionCleanup(
                    journal,
                    folder.newFolder("voice"),
                    backgroundScope,
                    isEvicted = { if (reads++ == 0) oldRead.await() else true },
                    releaseEvictedTarget = {
                        purges++
                        cleanup.complete(it)
                    },
                    io = disk(),
                )
            cleanup.stage(chat, confirmed = false)
            cleanup.resume()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, reads)

            cleanup.stage(chat, confirmed = false)
            oldRead.complete(false)
            runCurrent()
            assertEquals(mapOf(chat to false), journal.pending())
            assertEquals(0, purges)

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(1, purges)
            assertTrue(journal.pending().isEmpty())
        }

    /**
     * The fence changes on the caller at once, while every journal write, rename and delete waits for the disk
     * dispatcher, here one the test runs by hand.
     */
    @Test
    fun fileWorkRunsOnlyOnTheDiskDispatcher() =
        runTest {
            val journal = VoiceDraftEvictionJournal(folder.newFolder("evictions"))
            val draftRoot = folder.newFolder("voice")
            val store = VoiceDraftStore(draftRoot)
            val draft = saveTake(store, "evicted")
            val directory = store.directory(chat)
            val worker = HeldDispatcher()
            val cleanup =
                VoiceDraftEvictionCleanup(
                    journal,
                    draftRoot,
                    backgroundScope,
                    isEvicted = { true },
                    releaseEvictedTarget = {},
                    io = worker,
                )
            val staged = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stage(chat, confirmed = true) }
            assertFalse("the fence lands before any file work", cleanup.draftStore.canRecord(chat))
            assertTrue("the journal was written on the caller", journal.pending().isEmpty())
            runWorker(worker)
            assertTrue(staged.await())
            assertEquals(mapOf(chat to true), journal.pending())

            val isolated = async(start = CoroutineStart.UNDISPATCHED) { cleanup.isolate(chat) }
            assertTrue("the directory was renamed on the caller", directory.isDirectory)
            runWorker(worker)
            assertFalse("the fence lifts only after the record is removed", cleanup.draftStore.canRecord(chat))
            runWorker(worker)
            assertTrue(isolated.await())
            assertFalse(directory.exists())
            assertTrue(journal.pending().isEmpty())
            assertTrue(cleanup.draftStore.canRecord(chat))

            val accountDirectory = checkNotNull(directory.parentFile)
            val retired = checkNotNull(accountDirectory.listFiles()).single()
            assertTrue(retired.resolve(draft.file.name).isFile)
            cleanup.resume()
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue("the retry loop swept on the caller", retired.exists())
            runWorker(worker)
            assertFalse(retired.exists())
        }

    /**
     * A retry's isolation queued behind a completing purge finds the fence gone when it gets the disk, so it leaves the
     * take recorded after the chat was rejoined.
     */
    @Test
    fun anIsolationQueuedBehindACompletionLeavesARejoinedTake() =
        runTest {
            val worker = HeldDispatcher()
            val cleanup = heldCleanup(folder.newFolder("evictions"), worker)
            val staged = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stage(chat, confirmed = true) }
            runWorker(worker)
            assertTrue(staged.await())

            val completed = async(start = CoroutineStart.UNDISPATCHED) { cleanup.complete(chat) }
            val isolated = async(start = CoroutineStart.UNDISPATCHED) { cleanup.isolate(chat) }
            runWorker(worker)
            completed.await()
            assertTrue("the purge lifted the fence", cleanup.draftStore.canRecord(chat))
            val replacement = saveTake(cleanup.draftStore, "rejoined")
            runWorker(worker)

            assertTrue("no request was left to isolate", isolated.await())
            assertTrue(replacement.file.isFile)
            assertEquals(VoiceDraftRecovery.Ready(replacement), cleanup.draftStore.recover(chat))
        }

    /**
     * A removal staged while the previous one is finishing joins it: the fence has kept new takes out since the purge,
     * so the clean directory needs no second record, and the late caller still sees the chat retired.
     */
    @Test
    fun aRemovalStagedDuringACompletionJoinsIt() =
        runTest {
            val journalRoot = folder.newFolder("evictions")
            val worker = HeldDispatcher()
            val cleanup = heldCleanup(journalRoot, worker)
            val staged = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stage(chat, confirmed = true) }
            runWorker(worker)
            assertTrue(staged.await())

            val completed = async(start = CoroutineStart.UNDISPATCHED) { cleanup.complete(chat) }
            assertTrue(cleanup.stage(chat, confirmed = false))
            assertFalse("a membership readback never lowers the confirmed fence", cleanup.draftStore.canRecord(chat))
            val restaged = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stageRequest(chat, confirmed = true) }
            assertFalse("the join waits for the disk", restaged.isCompleted)
            runWorker(worker)
            runWorker(worker)
            completed.await()

            val joined = restaged.await()
            assertTrue(joined.persisted)
            assertFalse(cleanup.contains(chat))
            val isolated = async(start = CoroutineStart.UNDISPATCHED) { cleanup.isolate(chat, joined) }
            runWorker(worker)
            assertTrue("the late caller saw its removal fail", isolated.await())
            assertTrue(VoiceDraftEvictionJournal(journalRoot).pending().isEmpty())
        }

    /** A retry's record write queued behind a completion finds its request gone and leaves no record to restore. */
    @Test
    fun aRetryQueuedBehindACompletionNeverWritesTheRecordBack() =
        runTest {
            val journalRoot = folder.newFolder("evictions")
            val worker = HeldDispatcher()
            val cleanup = heldCleanup(journalRoot, worker)
            val staged = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stage(chat, confirmed = true) }
            val completed = async(start = CoroutineStart.UNDISPATCHED) { cleanup.completeAccount(chat.accountRef) }
            cleanup.resume()
            advanceTimeBy(1_000L)
            runCurrent()

            repeat(4) { runWorker(worker) }

            assertTrue(staged.await())
            completed.await()
            assertFalse(cleanup.contains(chat))
            assertTrue(VoiceDraftEvictionJournal(journalRoot).pending().isEmpty())
        }

    /**
     * Two confirmed removals of the same chat that overlap share one request, so the caller that loses the race still
     * reports the chat retired once the other finishes it.
     */
    @Test
    fun overlappingRemovalsOfOneChatBothReportItRetired() =
        runTest {
            val journalRoot = folder.newFolder("evictions")
            val worker = HeldDispatcher()
            val cleanup = heldCleanup(journalRoot, worker)
            val earlier = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stageRequest(chat, confirmed = true) }
            val later = async(start = CoroutineStart.UNDISPATCHED) { cleanup.stageRequest(chat, confirmed = true) }
            runWorker(worker)
            runWorker(worker)
            val request = later.await()
            assertSame(earlier.await(), request)
            assertTrue(request.persisted)

            val purged =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cleanup.purgeActive(chat, request) { cleanup.draftStore.purge(chat) }
                }
            runWorker(worker)
            assertTrue(purged.await())
            val completed = async(start = CoroutineStart.UNDISPATCHED) { cleanup.complete(chat, request) }
            runWorker(worker)
            completed.await()

            assertFalse(
                "the slower caller deleted again after the removal finished",
                cleanup.purgeActive(chat, request) { cleanup.draftStore.purge(chat) },
            )
            val superseded = async(start = CoroutineStart.UNDISPATCHED) { cleanup.isolate(chat, request) }
            runWorker(worker)
            assertTrue("the slower caller saw its removal fail", superseded.await())
            assertFalse(cleanup.contains(chat))
            assertTrue(VoiceDraftEvictionJournal(journalRoot).pending().isEmpty())
        }

    /** A delete from a finished removal that runs after a rejoin recorded a new take leaves that take. */
    @Test
    fun aFinishedRemovalNeverDeletesTheTakeOfARejoin() =
        runTest {
            val cleanup =
                rejoinedCleanup(folder.newFolder("evictions"), folder.newFolder("voice"), backgroundScope, disk())
            val removal = cleanup.stageRequest(chat, confirmed = true)
            assertTrue(cleanup.purgeActive(chat, removal) { cleanup.draftStore.purge(chat) })
            cleanup.complete(chat, removal)
            assertTrue(cleanup.draftStore.canRecord(chat))
            val take = saveTake(cleanup.draftStore, "rejoined")

            assertFalse(cleanup.purgeActive(chat, removal) { cleanup.draftStore.purge(chat) })

            assertEquals(VoiceDraftRecovery.Ready(take), cleanup.draftStore.recover(chat))
        }

    /** The disk dispatcher for tests that do not hold file work back: it runs as the test scheduler advances. */
    private fun TestScope.disk() = StandardTestDispatcher(testScheduler, name = "voice-disk")

    /** Runs the file work queued on [worker] and then whatever it resumed on the caller. */
    private fun TestScope.runWorker(worker: HeldDispatcher) {
        runCurrent()
        worker.runHeld()
        runCurrent()
    }

    /** A confirmed cleanup whose file work waits on [worker], which the test advances by hand. */
    private fun TestScope.heldCleanup(
        journalRoot: File,
        worker: HeldDispatcher,
    ) = rejoinedCleanup(journalRoot, folder.newFolder("voice"), backgroundScope, worker)

    /** A confirmed eviction has no need to re-read membership or revoke a rejoined chat's owners. */
    private fun rejoinedCleanup(
        journalRoot: File,
        draftRoot: File,
        scope: CoroutineScope,
        io: CoroutineDispatcher,
    ): VoiceDraftEvictionCleanup =
        VoiceDraftEvictionCleanup(
            VoiceDraftEvictionJournal(journalRoot),
            draftRoot,
            scope,
            isEvicted = { error("confirmed eviction does not depend on later membership") },
            releaseEvictedTarget = { error("retry must leave the rejoined chat's capture alone") },
            io = io,
        )

    /** Saves a take at the same path a real recorder would use. */
    private fun saveTake(
        store: VoiceDraftStore,
        name: String,
    ) = checkNotNull(
        store.commit(
            chat,
            store.recordingDirectory(chat).resolve("voice-$name.m4a").apply {
                writeBytes(minimalCleanM4aBytes(name.toByteArray()))
            },
            durationMs = 2_000L,
            stopReason = null,
        ),
    )

    /**
     * Holds file work until the test runs it. Unlike a dispatcher on a second test scheduler, it can be entered from
     * the test's own coroutines.
     */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            held += block
        }

        /** Runs the file work queued so far on the calling thread. */
        fun runHeld() {
            while (held.isNotEmpty()) held.removeFirst().run()
        }
    }
}
