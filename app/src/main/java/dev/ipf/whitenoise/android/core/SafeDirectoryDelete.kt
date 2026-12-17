package dev.ipf.whitenoise.android.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes [directory] and its contents without following symbolic links at any depth.
 * Continues deleting remaining entries if an individual deletion fails and rethrows the first failure at the end.
 * Returns `true` when an existing file, symlink, or directory was removed, or `false` if absent.
 */
internal fun deleteDirectorySafely(directory: File): Boolean {
    val root = directory.toPath()
    return when {
        !Files.exists(root, LinkOption.NOFOLLOW_LINKS) -> false
        Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ->
            Files.deleteIfExists(root)
        else -> deleteTreeWithoutFollowingSymlinks(root)
    }
}

private fun deleteTreeWithoutFollowingSymlinks(root: Path): Boolean {
    var firstFailure: IOException? = null

    fun recordFailure(error: IOException) {
        val existing = firstFailure
        if (existing == null) firstFailure = error else existing.addSuppressed(error)
    }
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                try {
                    Files.deleteIfExists(file)
                } catch (error: IOException) {
                    recordFailure(error)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(
                file: Path,
                exc: IOException,
            ): FileVisitResult {
                recordFailure(exc)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(
                dir: Path,
                exc: IOException?,
            ): FileVisitResult {
                if (exc != null) recordFailure(exc)
                try {
                    Files.deleteIfExists(dir)
                } catch (error: IOException) {
                    recordFailure(error)
                }
                return FileVisitResult.CONTINUE
            }
        },
    )
    firstFailure?.let { throw it }
    return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
}
