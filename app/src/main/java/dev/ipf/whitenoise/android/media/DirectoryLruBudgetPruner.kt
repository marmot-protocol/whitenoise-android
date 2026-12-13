package dev.ipf.whitenoise.android.media

import java.io.File

/**
 * Tracks approximate resident size and prunes oldest files in [root] once usage exceeds [maxBytes].
 * Callers serialize mutations and pruning under their own cache lock.
 */
internal class DirectoryLruBudgetPruner(
    private val root: File,
    private val maxBytes: Long,
) {
    private var estimatedResidentBytes: Long = -1L

    /** Forgets the tracked resident size so the next [pruneIfOverBudget] falls back to a full sweep. */
    fun invalidateEstimate() {
        estimatedResidentBytes = -1L
    }

    /** Returns [file]'s current length for a later [recordWrite], or 0 while no estimate is tracked. */
    fun previousFileSize(file: File): Long = if (estimatedResidentBytes >= 0L) file.length() else 0L

    /** Adjusts the tracked resident size for a write that replaced [previousSize] bytes with [newSize] bytes. */
    fun recordWrite(
        previousSize: Long,
        newSize: Int,
    ) {
        if (estimatedResidentBytes >= 0L) {
            estimatedResidentBytes = (estimatedResidentBytes - previousSize + newSize).coerceAtLeast(0L)
        }
    }

    /** Recomputes the exact resident size by walking [root] and refreshes the tracked estimate. */
    fun residentBytes(): Long = cacheFiles().sumOf(File::length).also { estimatedResidentBytes = it }

    /** Fast-path write-side pruning: skips recursive walks while tracked bytes stay within budget. */
    fun pruneIfOverBudget() {
        if (estimatedResidentBytes !in 0L..maxBytes) prune()
    }

    /** Authoritative budget sweep deleting oldest files until total size fits within [maxBytes]. */
    fun prune() {
        val sizes = cacheFiles().associateWith(File::length)
        var total = sizes.values.sum()
        if (total <= maxBytes) {
            estimatedResidentBytes = total
            return
        }
        // Snapshot modification times once before sorting so concurrent touches cannot break comparator order.
        val ordered =
            sizes.keys
                .associateWith(File::lastModified)
                .entries
                .sortedBy { it.value }
        for ((file, _) in ordered) {
            if (total <= maxBytes) break
            if (file.delete()) total -= sizes.getValue(file)
        }
        estimatedResidentBytes = total
    }

    /** Recursively deletes [directory] and invalidates the tracked estimate; returns whether deletion succeeded. */
    fun deleteDirectory(directory: File): Boolean = directory.deleteRecursively().also { invalidateEstimate() }

    private fun cacheFiles(): List<File> = root.walkTopDown().filter { it.isFile }.toList()
}
