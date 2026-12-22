package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalPageFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Deterministic account-session races through the real serialized coordinator and atomic file store. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentRemovalJournalCoordinatorTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = AttachmentRemovalOwner("A", "aa")
    private val b = AttachmentRemovalOwner("B", "bb")

    /** Requests arriving during the final read coalesce into exactly one further pass. */
    @Test
    fun concurrentTriggersPreserveFinalRequest() =
        runTest {
            val store = store()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val coordinator = coordinator(store)
            coordinator.activate(a, "runtime") { _, _ ->
                reads++
                if (reads == 1) release.await()
                page("A0")
            }
            runCurrent()
            repeat(5) { coordinator.request(a) }
            coordinator.request(b)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, reads)
            coordinator.deactivate()
        }

    /** A cancelled native read that returns late cannot evict or acknowledge the departed account. */
    @Test
    fun accountSwitchRejectsNonCooperativeReadAndDrainsNewOwner() =
        runTest {
            val store = store()
            val release = CompletableDeferred<Unit>()
            val evicted = mutableListOf<AttachmentRemovalOwner>()
            val coordinator = coordinator(store, evict = { owner, _, _ -> evicted += owner })
            coordinator.activate(a, "runtime-a") { _, _ ->
                withContext(NonCancellable) { release.await() }
                page("A1", records = true)
            }
            runCurrent()
            coordinator.activate(b, "runtime-b") { _, _ -> page("B1", records = true) }
            runCurrent()
            assertTrue(evicted.isEmpty())
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(b), evicted)
            assertEquals("A0", store.read(a))
            assertEquals("B1", store.read(b))
            coordinator.deactivate()
        }

    /** An in-flight old eviction retains the lane, and its retired guard cannot become current after a switch. */
    @Test
    fun oldEvictionCannotOverlapNewOwnerOrCommit() =
        runTest {
            val store = store()
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val coordinator =
                coordinator(store, evict = { owner, _, current ->
                    events += "start:${owner.label}"
                    if (owner == a) withContext(NonCancellable) { release.await() }
                    if (current()) events += "finish:${owner.label}"
                })
            coordinator.activate(a, "a") { _, _ -> page("A1", records = true) }
            runCurrent()
            coordinator.activate(b, "b") { _, _ -> page("B1", records = true) }
            runCurrent()
            assertEquals(listOf("start:A"), events)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("start:A", "start:B", "finish:B"), events)
            assertEquals("A0", store.read(a))
            coordinator.deactivate()
        }

    /** Sign-out deletes the cursor immediately and stale work cannot recreate it on return. */
    @Test
    fun signOutRetiresBeforeCursorDeletion() =
        runTest {
            val store = store()
            val release = CompletableDeferred<Unit>()
            val coordinator = coordinator(store)
            coordinator.activate(a, "a") { _, _ ->
                withContext(NonCancellable) { release.await() }
                page("A1", records = true)
            }
            runCurrent()
            coordinator.removeAccounts(AccountResidueMatch.departing("A", "aa"))
            assertNull(store.read(a))
            release.complete(Unit)
            advanceUntilIdle()
            assertNull(store.read(a))
            assertEquals("B0", store.read(b))
        }

    /** Delayed residue cleanup for account A cannot retire an already-activated account B. */
    @Test
    fun oldAccountCleanupKeepsNewAccountActive() =
        runTest {
            val store = store()
            var reads = 0
            val coordinator = coordinator(store)
            coordinator.activate(b, "b") { _, _ ->
                reads++
                page("B0")
            }
            coordinator.removeAccounts(AccountResidueMatch.departing("A", "aa"))
            advanceUntilIdle()
            assertEquals(1, reads)
            assertNull(store.read(a))
            coordinator.request(b)
            advanceUntilIdle()
            assertEquals(2, reads)
            coordinator.deactivate()
        }

    /** Refused/deferred erase restores draining, but never revives a cancelled callback's guard. */
    @Test
    fun pauseIsReversibleAndDoesNotReviveOldWorker() =
        runTest {
            val store = store()
            val release = CompletableDeferred<Unit>()
            var oldGuard: (() -> Boolean)? = null
            var evictions = 0
            val coordinator =
                coordinator(store, evict = { _, _, current ->
                    evictions++
                    if (evictions == 1) {
                        oldGuard = current
                        withContext(NonCancellable) { release.await() }
                    }
                })
            coordinator.activate(a, "a") { _, _ -> page("A1", records = true) }
            runCurrent()
            val paused = coordinator.pause()
            assertFalse(checkNotNull(oldGuard).invoke())
            paused.close()
            paused.close()
            assertFalse(checkNotNull(oldGuard).invoke())
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, evictions)
            assertEquals("A1", store.read(a))
            coordinator.deactivate()
        }

    /** Bounded continuation uses the injected IO dispatcher and detects cycles across pass boundaries. */
    @Test
    fun continuationRejectsCrossPassCursorCycle() =
        runTest {
            val store = store()
            val failures = mutableListOf<Exception>()
            var reads = 0
            val dispatcher = StandardTestDispatcher(testScheduler, "journal-io")
            val coordinator =
                AttachmentRemovalJournalCoordinator(
                    scope = this,
                    cursors = store,
                    evict = { _, _, _ -> },
                    reconcile = { _, _ -> },
                    ioContext = dispatcher,
                    maxPages = 1,
                    onFailure = { _, failure -> failures += failure },
                )
            coordinator.activate(a, "a") { cursor, _ ->
                assertEquals(dispatcher, kotlin.coroutines.coroutineContext[kotlin.coroutines.ContinuationInterceptor])
                reads++
                page(if (cursor == "A0") "A1" else "A0", records = true, more = true)
            }
            advanceUntilIdle()
            assertEquals(2, reads)
            assertEquals(1, failures.size)
            assertEquals("A1", store.read(a))
            coordinator.deactivate()
        }

    /** Main-thread lifecycle calls do not wait while a background cursor commit is blocked in disk I/O. */
    @Test
    fun lifecycleCallsDoNotBlockOnCursorDiskCommit() {
        val enteredReplace = java.util.concurrent.CountDownLatch(1)
        val releaseReplace = java.util.concurrent.CountDownLatch(1)
        val store =
            AttachmentRemovalCursorStore(temporary.newFolder()) { source, destination ->
                enteredReplace.countDown()
                check(releaseReplace.await(5, java.util.concurrent.TimeUnit.SECONDS))
                java.nio.file.Files.move(
                    source.toPath(),
                    destination.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        val bgScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val coordinator =
            AttachmentRemovalJournalCoordinator(
                scope = bgScope,
                cursors = store,
                evict = { _, _, _ -> },
                reconcile = { _, _ -> },
                ioContext = kotlinx.coroutines.Dispatchers.IO,
                onFailure = { _, failure -> throw AssertionError("unexpected failure", failure) },
            )
        coordinator.activate(a, "a") { _, _ -> page("A1", records = true) }
        try {
            assertTrue(enteredReplace.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val paused = coordinator.pause()
            coordinator.request(a)
            coordinator.activate(b, "b") { _, _ -> page("B1", records = true) }
            paused.close()
            coordinator.deactivate()
        } finally {
            releaseReplace.countDown()
            bgScope.cancel()
        }
    }

    /** A stale cleanup that turns non-current right before stateLock acquisition never deactivates an active owner. */
    @Test
    fun staleRemoveAccountsRechecksCurrencyInsideStateLock() =
        runTest {
            val store = store()
            var reads = 0
            val coordinator = coordinator(store)
            coordinator.activate(a, "a") { _, _ ->
                reads++
                page("A$reads", records = true)
            }
            advanceUntilIdle()
            assertEquals(1, reads)

            // Check 1 passes in cursors.removeAccounts; check 2 inside stateLock and check 3 in file loop see stale.
            var checks = 0
            coordinator.removeAccounts(AccountResidueMatch.departing(a.label, a.accountIdHex)) { ++checks == 1 }
            assertEquals(3, checks)
            assertEquals("A1", store.read(a))

            coordinator.request(a)
            advanceUntilIdle()
            assertEquals(2, reads)
            coordinator.deactivate()
        }

    /** Seeds two independent durable checkpoints for lifecycle tests. */
    private fun store() =
        AttachmentRemovalCursorStore(temporary.newFolder()).also {
            it.commit(a, "A0")
            it.commit(b, "B0")
        }

    /** Creates a coordinator whose native and disk boundaries execute on the test IO dispatcher. */
    private fun TestScope.coordinator(
        store: AttachmentRemovalCursorStore,
        evict: suspend (AttachmentRemovalOwner, List<AttachmentBodyRemovalFfi>, () -> Boolean) -> Unit = { _, _, _ -> },
    ) = AttachmentRemovalJournalCoordinator(
        scope = this,
        cursors = store,
        evict = evict,
        reconcile = { _, _ -> },
        ioContext = StandardTestDispatcher(testScheduler),
        onFailure = { _, failure -> throw AssertionError("unexpected drain failure", failure) },
    )

    /** Supplies one actual native removal when a lifecycle test needs to enter the eviction boundary. */
    private fun page(
        cursor: String,
        records: Boolean = false,
        more: Boolean = false,
    ) = AttachmentBodyRemovalPageFfi(
        removals =
            if (records) {
                listOf(AttachmentBodyRemovalFfi("g", "display", "source", 4u, AttachmentBodyRemovalStateFfi.REMOVED))
            } else {
                emptyList()
            },
        nextCursor = cursor,
        resetRequired = false,
        hasMore = more,
    )
}
