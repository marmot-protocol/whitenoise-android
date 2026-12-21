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
internal fun publishDiskCacheRename(
    temporary: File,
    target: File,
    bodyToken: AttachmentBodyFence.Token?,
    renameFile: (File, File) -> Boolean,
): Boolean {
    if (bodyToken == null) return renameFile(temporary, target)
    var renamed = false
    AttachmentBodyFence.publish(bodyToken) { renamed = renameFile(temporary, target) }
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

/** Verifies a pre-read body token remained valid across decryption or lease materialization. */
internal fun isDiskCacheBodyCurrent(
    token: AttachmentBodyFence.Token?,
    bodyFenceAccount: ((String) -> String)?,
): Boolean = bodyFenceAccount == null || (token != null && AttachmentBodyFence.isCurrent(token))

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
