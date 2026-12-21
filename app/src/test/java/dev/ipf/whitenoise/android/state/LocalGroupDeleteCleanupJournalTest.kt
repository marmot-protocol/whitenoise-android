package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalGroupDeleteCleanupJournalTest {
    @get:Rule val folder = TemporaryFolder()

    private val pending =
        PendingLocalGroupDeleteCleanup(
            account = "account-a",
            groupIdHex = "group-a",
            mediaCacheKeys = listOf("account-a|group-a|message|0"),
            ciphertextTags = setOf("ciphertext-a"),
        )

    @Test
    fun stagedIntentSurvivesNewJournalAndIsScopedToAccountAndGroup() {
        val directory = folder.newFolder("local-delete")
        val journal = LocalGroupDeleteCleanupJournal(directory)
        val other = pending.copy(account = "account-b")
        assertFalse(journal.hasPending())
        journal.stage(pending)
        journal.stage(other)
        assertTrue(journal.hasPending())
        val restarted = LocalGroupDeleteCleanupJournal(directory)
        assertEquals(setOf(pending, other), restarted.pending().toSet())
        restarted.finish(pending)
        assertEquals(listOf(other), LocalGroupDeleteCleanupJournal(directory).pending())
        restarted.finish(other)
        assertFalse(restarted.hasPending())
    }

    /** Sign-out capture reads only the departing account's pending group ids. */
    @Test
    fun groupIdsForAccountReturnsOnlyThatAccountsPendingGroups() {
        val journal = LocalGroupDeleteCleanupJournal(folder.newFolder("local-delete-groups"))
        journal.stage(pending)
        journal.stage(pending.copy(groupIdHex = "group-b"))
        journal.stage(pending.copy(account = "account-b", groupIdHex = "group-c"))
        assertEquals(setOf("group-a", "group-b"), journal.groupIdsForAccount("account-a"))
        assertEquals(emptySet<String>(), journal.groupIdsForAccount("account-z"))
    }

    /** An unreadable entry fails the sign-out group read, whose account it may hide, while replay skips it. */
    @Test
    fun unreadableEntryFailsTheGroupReadButNotReplay() {
        val directory = folder.newFolder("local-delete-corrupt")
        val journal = LocalGroupDeleteCleanupJournal(directory)
        journal.stage(pending)
        File(directory, "corrupt.json").writeText("{not json")
        assertTrue(runCatching { journal.groupIdsForAccount("account-a") }.isFailure)
        assertEquals(listOf(pending), journal.pending())
    }

    /** A journal path that exists but cannot be listed fails the sign-out group read instead of reading as empty. */
    @Test
    fun unlistableJournalFailsTheGroupRead() {
        val journal = LocalGroupDeleteCleanupJournal(folder.newFile("journal-is-a-file"))
        assertTrue(runCatching { journal.groupIdsForAccount("account-a") }.isFailure)
        assertEquals(emptyList<PendingLocalGroupDeleteCleanup>(), journal.pending())
        val missing = LocalGroupDeleteCleanupJournal(File(folder.root, "never-created"))
        assertEquals(emptySet<String>(), missing.groupIdsForAccount("account-a"))
    }

    @Test
    fun failedJournalStageCannotAuthorizeNativeMutation() {
        val blockedDirectory = folder.newFile("not-a-directory")
        val journal = LocalGroupDeleteCleanupJournal(blockedDirectory)
        var nativeDeletes = 0
        val result =
            runCatching {
                journal.stage(pending)
                nativeDeletes++
            }
        assertTrue(result.isFailure)
        assertEquals(0, nativeDeletes)
    }

    /** A logged rename failure fails the stage and unlinks the staged `.new` intent. */
    @Test
    fun loggedAtomicFileRenameFailureCannotAuthorizeNativeMutation() {
        val directory = folder.newFolder("failed-atomic-rename")
        val journal = LocalGroupDeleteCleanupJournal(directory)
        journal.stage(pending)
        val base = requireNotNull(directory.listFiles()).single()
        assertTrue(base.delete())
        assertTrue(base.mkdirs())
        java.io.File(base, "nonempty").writeText("prevent replacement")
        var nativeDeletes = 0
        val result =
            runCatching {
                journal.stage(pending)
                nativeDeletes++
            }
        assertTrue(result.isFailure)
        assertEquals(0, nativeDeletes)
        assertTrue(base.isDirectory)
        assertFalse(
            "a failed readback must not leave the staged journal outside replay and sign-out sweeps",
            File(directory, base.name + ".new").exists(),
        )
    }

    @Test
    fun mismatchedJournalIdentityCannotAuthorizeCleanup() {
        val directory = folder.newFolder("mismatched-identity")
        val journal = LocalGroupDeleteCleanupJournal(directory)
        journal.stage(pending)
        val file = requireNotNull(directory.listFiles()).single()
        file.writeText(JSONObject(file.readText()).put("account", "account-b").toString())
        assertTrue(journal.pending().isEmpty())
        assertTrue(file.exists())
        assertTrue(runCatching { journal.find(pending.account, pending.groupIdHex) }.isFailure)
    }

    @Test
    fun explicitRetryFindsOriginalIntentAfterRecreationAndDoesNotAcceptOtherAccount() {
        val directory = folder.newFolder("explicit-retry")
        LocalGroupDeleteCleanupJournal(directory).stage(pending)
        val recreated = LocalGroupDeleteCleanupJournal(directory)
        assertEquals(pending, recreated.find(pending.account, pending.groupIdHex))
        assertEquals(null, recreated.find("another-account", pending.groupIdHex))
        recreated.finish(pending)
        assertEquals(null, recreated.find(pending.account, pending.groupIdHex))
    }

    @Test
    fun incompleteFirstStageDoesNotPretendANativeDeleteWasAdmitted() {
        val directory = folder.newFolder("new-only")
        val journal = LocalGroupDeleteCleanupJournal(directory)
        journal.stage(pending)
        val committed = requireNotNull(directory.listFiles()).single()
        val incomplete = java.io.File(committed.path + ".new")
        incomplete.writeText("incomplete")
        committed.delete()
        val restarted = LocalGroupDeleteCleanupJournal(directory)
        assertEquals(null, restarted.find(pending.account, pending.groupIdHex))
        // Sign-out's strict read and replay both skip the uncommitted stage rather than failing on it.
        assertEquals(emptySet<String>(), restarted.groupIdsForAccount(pending.account))
        assertEquals(emptyList<PendingLocalGroupDeleteCleanup>(), restarted.pending())
    }

    @Test
    fun failedReadAfterRestartNeverClearsClientDataOrRepeatsDelete() =
        runTest {
            val directory = folder.newFolder("lost-response")
            LocalGroupDeleteCleanupJournal(directory).stage(pending)
            val restarted = LocalGroupDeleteCleanupJournal(directory)
            var cleanupCalls = 0
            var nativeReads = 0
            val deferred =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = restarted.pending().single(),
                    accountReady = { true },
                    isGroupPresent = {
                        nativeReads++
                        throw IllegalStateException("transport closed")
                    },
                    cleanup = {
                        cleanupCalls++
                        true
                    },
                    finish = restarted::finish,
                )
            assertFalse(deferred)
            assertEquals(1, nativeReads)
            assertEquals(0, cleanupCalls)
            assertEquals(listOf(pending), restarted.pending())
            val recovered =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = restarted.pending().single(),
                    accountReady = { true },
                    isGroupPresent = { false },
                    cleanup = {
                        cleanupCalls++
                        true
                    },
                    finish = restarted::finish,
                )
            assertTrue(recovered)
            assertEquals(1, cleanupCalls)
            assertTrue(restarted.pending().isEmpty())
        }

    /** #3310: pending abandonment cleanup survives restart and switch, finishing for its own ready account. */
    @Test
    fun abandonmentIntentSurvivesRestartAndAccountSwitchUntilItsOwnerReconciles() =
        runTest {
            val directory = folder.newFolder("abandoned")
            LocalGroupDeleteCleanupJournal(directory).stage(pending)
            val restarted = LocalGroupDeleteCleanupJournal(directory)
            var cleanups = 0
            val whileSwitched =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = restarted.pending().single(),
                    accountReady = { false },
                    isGroupPresent = { error("another account must not read this group") },
                    cleanup = { error("another account must not clean this group") },
                    finish = restarted::finish,
                )
            assertFalse(whileSwitched)
            assertEquals(listOf(pending), LocalGroupDeleteCleanupJournal(directory).pending())
            val reconciled =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = restarted.pending().single(),
                    accountReady = { true },
                    isGroupPresent = { false },
                    cleanup = {
                        cleanups++
                        true
                    },
                    finish = restarted::finish,
                )
            assertTrue(reconciled)
            assertEquals(1, cleanups)
            assertFalse(LocalGroupDeleteCleanupJournal(directory).hasPending())
        }

    @Test
    fun presentGroupRetainsIntentWithoutClearingData() =
        runTest {
            val directory = folder.newFolder("present")
            val journal = LocalGroupDeleteCleanupJournal(directory)
            journal.stage(pending)
            val result =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = pending,
                    accountReady = { true },
                    isGroupPresent = { true },
                    cleanup = { error("present group must never be cleaned") },
                    finish = journal::finish,
                )
            assertFalse(result)
            assertEquals(listOf(pending), LocalGroupDeleteCleanupJournal(directory).pending())
        }

    @Test
    fun signedOutAccountAndFailedCleanupRetainIntent() =
        runTest {
            val directory = folder.newFolder("deferred")
            val journal = LocalGroupDeleteCleanupJournal(directory)
            journal.stage(pending)
            val signedOut =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = pending,
                    accountReady = { false },
                    isGroupPresent = { error("signed-out account must not be queried") },
                    cleanup = { error("signed-out account must not be cleaned") },
                    finish = journal::finish,
                )
            assertFalse(signedOut)
            val failedCleanup =
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = pending,
                    accountReady = { true },
                    isGroupPresent = { false },
                    cleanup = { false },
                    finish = journal::finish,
                )
            assertFalse(failedCleanup)
            assertEquals(listOf(pending), journal.pending())
            assertTrue(
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = pending,
                    accountReady = { true },
                    isGroupPresent = { false },
                    cleanup = { true },
                    finish = journal::finish,
                ),
            )
            assertTrue(journal.pending().isEmpty())
        }

    @Test
    fun ownerChangeDuringReadRetainsIntent() =
        runTest {
            for (present in listOf(true, false)) {
                var ready = true
                val journal = LocalGroupDeleteCleanupJournal(folder.newFolder("owner-$present"))
                journal.stage(pending)
                assertFalse(
                    reconcilePendingLocalGroupDeleteCleanup(
                        pending = pending,
                        accountReady = { ready },
                        isGroupPresent = {
                            ready = false
                            present
                        },
                        cleanup = { error("stale read must not clean") },
                        finish = journal::finish,
                    ),
                )
                assertEquals(listOf(pending), journal.pending())
            }
        }

    @Test(expected = CancellationException::class)
    fun cancelledNativeReadDoesNotConsumeIntent() =
        runTest {
            val directory = folder.newFolder("cancelled")
            val journal = LocalGroupDeleteCleanupJournal(directory)
            journal.stage(pending)
            try {
                reconcilePendingLocalGroupDeleteCleanup(
                    pending = pending,
                    accountReady = { true },
                    isGroupPresent = { throw CancellationException("account switched") },
                    cleanup = { error("cancelled read must not clean") },
                    finish = journal::finish,
                )
            } finally {
                assertEquals(listOf(pending), journal.pending())
            }
        }

    /** A concurrent stage during a cold empty startup hasPending() scan cannot be suppressed (#5663). */
    @Test
    fun concurrentStageDuringInitialHasPendingScanCannotBeSuppressed() {
        val realDir = folder.newFolder("concurrent-has-pending")
        val firstScan = AtomicBoolean(true)
        val scanEntered = CountDownLatch(1)
        val allowScanFinish = CountDownLatch(1)
        val pausedDir =
            object : File(realDir.path) {
                /** Captures the empty listing before pausing so an unlocked scan would publish stale `false`. */
                override fun listFiles(): Array<File>? {
                    val snapshot = super.listFiles()
                    if (firstScan.compareAndSet(true, false)) {
                        scanEntered.countDown()
                        allowScanFinish.await(5, TimeUnit.SECONDS)
                    }
                    return snapshot
                }
            }
        val journal = LocalGroupDeleteCleanupJournal(pausedDir)
        val failure = AtomicReference<Throwable?>()
        val scanThread =
            thread(name = "startup-has-pending") {
                runCatching { journal.hasPending() }.onFailure { failure.compareAndSet(null, it) }
            }
        assertTrue("initial hasPending scan did not start", scanEntered.await(5, TimeUnit.SECONDS))

        val stageFinished = CountDownLatch(1)
        val stageThread =
            thread(name = "delete-stage") {
                runCatching { journal.stage(pending) }.onFailure { failure.compareAndSet(null, it) }
                stageFinished.countDown()
            }
        // Wait until stage finishes (unlocked/CAS) or blocks on pendingLock before releasing the stale empty scan.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (stageFinished.count > 0 && stageThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
        assertTrue(
            "stage must finish or block on journal lock before releasing paused scan",
            stageFinished.count == 0L || stageThread.state == Thread.State.BLOCKED,
        )
        allowScanFinish.countDown()
        scanThread.join(5_000)
        stageThread.join(5_000)
        assertFalse("initial hasPending scan thread did not terminate", scanThread.isAlive)
        assertFalse("stage thread did not terminate", stageThread.isAlive)
        failure.get()?.let { throw AssertionError("unexpected worker failure", it) }

        assertTrue("stale empty scan must not suppress staged cleanup", journal.hasPending())
        assertEquals(listOf(pending), journal.pending())
    }
}
