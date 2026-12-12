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

    fun invalidateEstimate() {
        estimatedResidentBytes = -1L
    }

    fun previousFileSize(file: File): Long = if (estimatedResidentBytes >= 0L) file.length() else 0L

    fun recordWrite(
        previousSize: Long,
        newSize: Int,
    ) {
        if (estimatedResidentBytes >= 0L) {
            estimatedResidentBytes = (estimatedResidentBytes - previousSize + newSize).coerceAtLeast(0L)
        }
    }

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

    fun deleteDirectory(directory: File): Boolean = directory.deleteRecursively().also { invalidateEstimate() }

    private fun cacheFiles(): List<File> = root.walkTopDown().filter { it.isFile }.toList()
}
