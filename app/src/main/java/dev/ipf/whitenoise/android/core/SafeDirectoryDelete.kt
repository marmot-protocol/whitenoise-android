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
 * Returns `true` when an existing file, symlink, or directory was removed, or `false` if absent.
 */
internal fun deleteDirectorySafely(directory: File): Boolean {
    val root = directory.toPath()
    return when {
        !Files.exists(root, LinkOption.NOFOLLOW_LINKS) -> false
        Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ->
            Files.deleteIfExists(root)
        else -> {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: Path,
                        exc: IOException?,
                    ): FileVisitResult {
                        if (exc != null) throw exc
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
        }
    }
}
