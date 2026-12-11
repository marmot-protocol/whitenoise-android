package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Bounded process-scoped replay cache for referenced Nostr videos, stored under the same
 * process-owned `nostr_video/process-*` directory that sign-out wipes and cold starts sweep.
 *
 * Each player still receives a private file inside its own directory (which it deletes on close),
 * linked with zero duplicate disk blocks when the filesystem supports hard links.
 */
internal object NostrVideoReplayCache {
    private const val CACHE_DIR_NAME = "replay-cache"
    private const val MAX_ENTRIES = 2
    private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
    private const val FILE_EXTENSION = ".bin"
    private val lock = Any()

    /** Materializes a cached copy for [url] inside [playerDirectory], or returns null on cache miss. */
    fun materializeCached(
        playerDirectory: File,
        url: String,
        maxBytes: Long,
    ): File? {
        val cacheRoot = playerDirectory.takeIf(File::isDirectory)?.let(::replayCacheRoot) ?: return null
        val cached = File(cacheRoot, entryName(url))
        return synchronized(lock) {
            if (!cached.isFile || cached.length() !in 1L..maxBytes) {
                null
            } else {
                val target =
                    runCatching { File.createTempFile("video-", FILE_EXTENSION, playerDirectory) }.getOrNull()
                if (target != null && linkOrCopy(cached, target)) {
                    cached.setLastModified(System.currentTimeMillis())
                    target
                } else {
                    target?.delete()
                    null
                }
            }
        }
    }

    /** Retains a bounded link/copy of [downloaded] for same-process replay of [url]. */
    fun retain(
        playerDirectory: File,
        url: String,
        downloaded: File,
    ) {
        val cacheRoot =
            downloaded
                .takeIf { it.isFile && it.length() in 1L..MAX_TOTAL_BYTES }
                ?.let { replayCacheRoot(playerDirectory) }
                ?: return
        synchronized(lock) {
            if (cacheRoot.isDirectory || cacheRoot.mkdirs()) {
                val target = File(cacheRoot, entryName(url))
                target.delete()
                if (linkOrCopy(downloaded, target)) {
                    target.setLastModified(System.currentTimeMillis())
                    trimLocked(cacheRoot)
                }
            }
        }
    }

    /** Removes disposable replay-cache copies under [nostrVideoRoot] without touching active player files. */
    fun clearAll(nostrVideoRoot: File) {
        synchronized(lock) {
            nostrVideoRoot
                .listFiles()
                ?.filter { it.isDirectory && isProcessNostrVideoDirectory(it) }
                ?.forEach { processDir ->
                    runCatching { File(processDir, CACHE_DIR_NAME).deleteRecursively() }
                }
        }
    }

    /** Resolves this process's sibling replay-cache folder from an active [playerDirectory]. */
    private fun replayCacheRoot(playerDirectory: File): File? =
        playerDirectory.parentFile
            ?.takeIf { isProcessNostrVideoDirectory(it) }
            ?.let { parent -> File(parent, CACHE_DIR_NAME) }

    /** Hard-links [source] to [target] when supported, falling back to a regular file copy. */
    private fun linkOrCopy(
        source: File,
        target: File,
    ): Boolean =
        runCatching {
            target.delete()
            Files.createLink(target.toPath(), source.toPath())
            true
        }.getOrElse {
            runCatching {
                Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            }.getOrDefault(false)
        }

    /** Evicts oldest cached video entries until count and total byte budgets are satisfied. */
    private fun trimLocked(cacheRoot: File) {
        val entries =
            cacheRoot
                .listFiles()
                ?.filter { it.isFile && it.name.endsWith(FILE_EXTENSION) }
                ?.sortedBy(File::lastModified)
                .orEmpty()
                .toMutableList()
        var total = entries.sumOf(File::length)
        while (entries.size > MAX_ENTRIES || total > MAX_TOTAL_BYTES) {
            val oldest = entries.removeFirstOrNull() ?: break
            val len = oldest.length()
            if (oldest.delete()) total -= len
        }
    }

    /** Returns the deterministic SHA-256 cache filename for a normalized video [url]. */
    private fun entryName(url: String): String = "${sha256(url.encodeToByteArray()).toHex()}$FILE_EXTENSION"
}
