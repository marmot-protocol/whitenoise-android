package dev.ipf.whitenoise.android.media

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** File suffixes wiped during a full cache clear or checked clear. */
internal val DISK_CACHE_CLEAR_SUFFIXES = listOf(".enc", ".bin", ".tmp", ".idx", DISK_CACHE_LEGACY_TAG_SUFFIX)

/** Opens a fresh sibling `.tmp` file inside [cacheDir] for a staged encrypted put, returning null on I/O fault. */
@Suppress("MissingUseCall") // Caller owns closing the returned FileOutputStream.
internal fun openDiskCachePutTempFile(
    cacheDir: File,
    hashed: String,
    suffix: String,
    tmpSuffix: String,
): Pair<File, FileOutputStream>? {
    cacheDir.mkdirs()
    val tmp = uniqueDiskCacheTempFile(cacheDir, hashed.removeSuffix(suffix), "enc", tmpSuffix)
    val output =
        try {
            FileOutputStream(tmp)
        } catch (_: IOException) {
            return null
        }
    return tmp to output
}

/** Opens a sibling `.tmp` file under [policy]'s body fence so retired writers never stage bytes on disk. */
internal fun openFencedDiskCachePutTempFile(
    policy: DiskByteCacheTempPolicy,
    hashed: String,
    key: String,
    bodyToken: AttachmentBodyFence.Token?,
    onOpened: (File) -> Unit,
): Pair<File, FileOutputStream>? {
    val openAndTrack = {
        openDiskCachePutTempFile(policy.cacheDir, hashed, policy.suffix, policy.tmpSuffix)
            ?.also { (tmp, _) -> onOpened(tmp) }
    }
    val account = policy.bodyFenceAccount?.invoke(key) ?: return openAndTrack()
    var opened: Pair<File, FileOutputStream>? = null
    AttachmentBodyFence.publishFor(bodyToken, account) { opened = openAndTrack() }
    return opened
}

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

/** Fences only the final rename and owner recording so slow encryption never holds the account monitor. */
@Suppress("LongParameterList")
internal fun publishDiskCacheRename(
    temporary: File,
    target: File,
    key: String,
    bodyToken: AttachmentBodyFence.Token?,
    policy: DiskByteCacheTempPolicy,
    renameFile: (File, File) -> Boolean,
): Boolean {
    val account = policy.bodyFenceAccount?.invoke(key) ?: return renameFile(temporary, target)
    var renamed = false
    AttachmentBodyFence.publishFor(bodyToken, account) {
        renamed = renameFile(temporary, target)
        if (renamed) policy.accountOwners?.record(target.name, account)
    }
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

/** Deletes orphaned or retired `.tmp` files under the publication lock, preserving active current writers. */
internal fun checkedSweepDiskCacheTempFiles(
    policy: DiskByteCacheTempPolicy,
    activeTemps: Map<String, AttachmentBodyFence.Token?>,
    deleteFile: (File) -> Boolean,
): Boolean {
    val listed = checkedDiskCacheFiles(policy.cacheDir) ?: return false
    val bodyFenced = policy.bodyFenceAccount != null
    val removable =
        listed.filter { file ->
            if (!file.name.endsWith(policy.tmpSuffix)) return@filter false
            if (file.name !in activeTemps) return@filter true
            val token = activeTemps[file.name]
            if (token == null) bodyFenced else !AttachmentBodyFence.isCurrent(token)
        }
    return checkedDeleteDiskCacheFiles(removable, deleteFile)
}

/** Visits every persisted envelope and retries partial deletions of tracked entries missing their primary file. */
internal class DiskByteCacheCheckedScan(
    private val policy: DiskByteCacheTempPolicy,
    private val trackedSnapshot: () -> Set<String>,
    private val sweepTempFiles: () -> Boolean,
    private val readEntry: (String) -> ByteArray?,
    private val removeEntry: (String, Boolean) -> Boolean,
) {
    /** Runs one fail-closed enumeration pass over [policy]'s directory. */
    fun forEach(visit: (String, ByteArray) -> Boolean): Boolean {
        // Snapshot tracked entries before listing disk so a concurrent put() after listFiles() is never misclassified.
        val tracked = trackedSnapshot()
        val files = checkedDiskCacheFiles(policy.cacheDir) ?: return false
        var complete = sweepTempFiles()
        val diskEntries = files.filter { it.name.endsWith(policy.suffix) }.mapTo(LinkedHashSet()) { it.name }
        diskEntries.forEach { hashed ->
            val bytes = readEntry(hashed)
            val visited = if (bytes == null) removeEntry(hashed, false) else visit(hashed, bytes)
            if (!visited) complete = false
        }
        (tracked - diskEntries).forEach { hashed -> if (!removeEntry(hashed, true)) complete = false }
        return complete
    }

    /** Sweeps obsolete slots without opening their payloads. */
    fun retainSlots(
        retained: Set<String>,
        remove: (String) -> Boolean,
    ): Boolean = forEachSlot { slot -> slot in retained || remove(slot) }

    /** Sweeps account slots and publishes the resulting owner index after the full pass. */
    fun clearAccount(
        publicationLock: Any,
        onMutation: () -> Unit,
        remove: (String, MutableList<String>) -> Boolean,
    ): Boolean {
        val removed = mutableListOf<String>()
        val complete = forEachSlot { slot -> remove(slot, removed) }
        policy.pruneRemovedOwners(publicationLock, removed, trackedSnapshot)
        onMutation()
        return complete
    }

    /** Visits entries by opaque slot, including files absent from the in-memory index. */
    private fun forEachSlot(visit: (String) -> Boolean): Boolean {
        val tracked = trackedSnapshot()
        val files = checkedDiskCacheFiles(policy.cacheDir) ?: return false
        var complete = sweepTempFiles()
        val diskEntries = files.filter { it.name.endsWith(policy.suffix) }.mapTo(LinkedHashSet()) { it.name }
        (tracked + diskEntries).forEach { hashed -> if (!visit(hashed)) complete = false }
        return complete
    }
}
