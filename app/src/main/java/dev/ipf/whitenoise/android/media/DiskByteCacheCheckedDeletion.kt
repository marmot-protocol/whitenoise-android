package dev.ipf.whitenoise.android.media

import java.io.File

/** Lists cache artifacts without converting an unreadable directory into an empty successful sweep. */
internal fun checkedDiskCacheFiles(directory: File): List<File>? =
    runCatching { if (directory.exists()) directory.listFiles()?.toList() else emptyList() }.getOrNull()

/** Attempts every unlink and reports failure while leaving its caller's retry inventory intact. */
internal fun checkedDeleteDiskCacheFiles(
    files: Collection<File>,
    deleteFile: (File) -> Boolean,
): Boolean {
    var complete = true
    files.forEach { file ->
        if (!runCatching { deleteFile(file) || !file.exists() }.getOrDefault(false)) complete = false
    }
    return complete
}

/** Deletes final and pending files for one opaque key, including producers paused before their final rename. */
internal fun checkedDeleteDiskCacheEntry(
    directory: File,
    hashed: String,
    indexedFiles: List<File>,
    deleteFile: (File) -> Boolean,
): Boolean {
    val listed = checkedDiskCacheFiles(directory) ?: return false
    val temporaryPrefix = hashed.removeSuffix(".enc") + "-enc-"
    val pending = listed.filter { it.name.startsWith(temporaryPrefix) && it.name.endsWith(".tmp") }
    return checkedDeleteDiskCacheFiles(indexedFiles + pending, deleteFile)
}

/** Fences only the final rename so slow encryption and directory syncing never hold the account monitor. */
@Suppress("LongParameterList")
internal fun publishDiskCacheRename(
    temporary: File,
    target: File,
    key: String,
    bodyToken: AttachmentBodyFence.Token?,
    bodyFenceAccount: ((String) -> String)?,
    renameFile: (File, File) -> Boolean,
): Boolean {
    val account = bodyFenceAccount?.invoke(key) ?: return renameFile(temporary, target)
    var renamed = false
    AttachmentBodyFence.publishFor(bodyToken, account) { renamed = renameFile(temporary, target) }
    return renamed
}

/** Captures the account body fence before a disk cache read when this store is account-fenced. */
internal fun captureDiskCacheBodyToken(
    key: String,
    bodyFenceAccount: ((String) -> String)?,
): AttachmentBodyFence.Token? = bodyFenceAccount?.let { AttachmentBodyFence.capture(it(key)) }

/** Reports whether a metadata/presence probe may hit while account reconciliation is inactive. */
internal fun isDiskCacheBodyReadable(
    key: String,
    bodyFenceAccount: ((String) -> String)?,
): Boolean = bodyFenceAccount == null || AttachmentBodyFence.capture(bodyFenceAccount(key)) != null

/** Verifies a pre-read or pre-write body token belongs to [key]'s account and remained valid. */
internal fun isDiskCacheBodyCurrent(
    key: String,
    token: AttachmentBodyFence.Token?,
    bodyFenceAccount: ((String) -> String)?,
): Boolean = bodyFenceAccount == null || AttachmentBodyFence.isCurrentFor(token, bodyFenceAccount(key))

/** Deletes indexed and directory-listed cache artifacts, failing closed on scan or unlink errors. */
internal fun checkedClearDiskCacheDirectory(
    cacheDir: File,
    indexed: List<File>,
    suffixes: List<String>,
    deleteFile: (File) -> Boolean,
): Boolean {
    val listed = checkedDiskCacheFiles(cacheDir) ?: return false
    val files = indexed + listed.filter { file -> suffixes.any(file.name::endsWith) }
    return checkedDeleteDiskCacheFiles(files.toSet(), deleteFile)
}

/** Visits every persisted envelope and retries partial deletions of tracked entries missing their primary file. */
@Suppress("LongParameterList")
internal fun checkedForEachDiskCacheEntry(
    cacheDir: File,
    suffix: String,
    trackedSnapshot: () -> Set<String>,
    readEntry: (String) -> ByteArray?,
    visit: (String, ByteArray) -> Boolean,
    removeEntry: (String) -> Boolean,
): Boolean {
    val files = checkedDiskCacheFiles(cacheDir) ?: return false
    var complete = true
    val diskEntries = files.filter { it.name.endsWith(suffix) }.mapTo(LinkedHashSet()) { it.name }
    val tracked = trackedSnapshot()
    diskEntries.forEach { hashed ->
        val bytes = readEntry(hashed)
        val visited = if (bytes == null) removeEntry(hashed) else visit(hashed, bytes)
        if (!visited) complete = false
    }
    (tracked - diskEntries).forEach { hashed -> if (!removeEntry(hashed)) complete = false }
    return complete
}
