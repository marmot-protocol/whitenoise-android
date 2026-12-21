package dev.ipf.whitenoise.android.media

import android.util.Log
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.LEGACY_SUFFIX
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.SUFFIX
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.TAG
import java.io.File

/** Deletes legacy plaintext `.bin` files and their tag peers; returns false when the scan or a delete failed. */
internal fun wipeLegacyDiskCachePlaintext(cacheDir: File): Boolean {
    val files = cacheDir.listFiles()
    if (files == null) {
        val directoryAbsent = !cacheDir.exists()
        if (!directoryAbsent) Log.w(TAG, "failed to scan for legacy plaintext")
        return directoryAbsent
    }
    var complete = true
    files
        .filter { it.isFile && it.name.endsWith(LEGACY_SUFFIX) }
        .forEach { file ->
            val deleted = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
            if (deleted) {
                val encryptedPeer = File(file.parentFile, file.name.removeSuffix(LEGACY_SUFFIX) + SUFFIX)
                if (!encryptedPeer.isFile) runCatching { legacyTagFileFor(file, LEGACY_SUFFIX).delete() }
            } else {
                complete = false
                Log.w(TAG, "failed to delete legacy plaintext")
            }
        }
    return complete
}
