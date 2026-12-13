package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Pins the shared budget-pruning contract of [DirectoryLruBudgetPruner] independently of its callers. */
class DirectoryLruBudgetPrunerTest {
    @get:Rule val folder = TemporaryFolder()

    /** Writes [size] bytes to [name] under the root, stamped with [modified] so recency is deterministic. */
    private fun entry(
        name: String,
        size: Int,
        modified: Long,
    ): File =
        File(folder.root, name).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(size))
            assertTrue(setLastModified(modified))
        }

    /** An over-budget sweep deletes oldest files first, including nested ones, and stops once within budget. */
    @Test
    fun pruneDeletesOldestFilesUntilWithinBudget() {
        val oldest = entry("nested/oldest", size = 40, modified = 1_000)
        val middle = entry("middle", size = 40, modified = 2_000)
        val newest = entry("newest", size = 40, modified = 3_000)
        val pruner = DirectoryLruBudgetPruner(folder.root, maxBytes = 90)

        pruner.prune()

        assertFalse(oldest.exists())
        assertTrue(middle.exists())
        assertTrue(newest.exists())
        assertEquals(80L, pruner.residentBytes())
    }

    /** A cache already within budget is left untouched. */
    @Test
    fun pruneKeepsEverythingWhenWithinBudget() {
        val first = entry("first", size = 50, modified = 1_000)
        val second = entry("second", size = 50, modified = 2_000)

        DirectoryLruBudgetPruner(folder.root, maxBytes = 100).prune()

        assertTrue(first.exists())
        assertTrue(second.exists())
    }

    /** The fast path trusts tracked bytes while in budget, and invalidating the estimate forces a full sweep. */
    @Test
    fun pruneIfOverBudgetSkipsSweepUntilEstimateIsInvalidated() {
        val old = entry("old", size = 40, modified = 1_000)
        val pruner = DirectoryLruBudgetPruner(folder.root, maxBytes = 100)
        assertEquals(40L, pruner.residentBytes())

        // Written behind the pruner's back: the tracked estimate (40) still fits, so no sweep happens.
        val sneaked = entry("sneaked", size = 80, modified = 2_000)
        pruner.pruneIfOverBudget()
        assertTrue(old.exists())
        assertTrue(sneaked.exists())

        pruner.invalidateEstimate()
        pruner.pruneIfOverBudget()

        assertFalse(old.exists())
        assertTrue(sneaked.exists())
    }

    /** Recorded writes push the estimate over budget, and previous sizes are only reported while tracking. */
    @Test
    fun recordedWritesTriggerPruneOnlyWhileEstimateIsTracked() {
        val old = entry("old", size = 60, modified = 1_000)
        val pruner = DirectoryLruBudgetPruner(folder.root, maxBytes = 100)

        assertEquals("no estimate is tracked yet", 0L, pruner.previousFileSize(old))
        pruner.residentBytes()
        assertEquals(60L, pruner.previousFileSize(old))

        val fresh = entry("fresh", size = 60, modified = 2_000)
        pruner.recordWrite(previousSize = 0L, newSize = 60)
        pruner.pruneIfOverBudget()

        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }

    /** Deleting a directory removes its files and invalidates the estimate so the next prune recounts. */
    @Test
    fun deleteDirectoryRemovesFilesAndInvalidatesEstimate() {
        val doomed = entry("doomed/file", size = 70, modified = 1_000)
        val kept = entry("kept", size = 70, modified = 2_000)
        val pruner = DirectoryLruBudgetPruner(folder.root, maxBytes = 100)
        pruner.residentBytes()

        assertTrue(pruner.deleteDirectory(doomed.parentFile!!))
        pruner.pruneIfOverBudget()

        assertFalse(doomed.exists())
        assertTrue(kept.exists())
        assertEquals(70L, pruner.residentBytes())
    }
}
