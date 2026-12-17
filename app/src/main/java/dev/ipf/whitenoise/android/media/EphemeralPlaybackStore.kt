package dev.ipf.whitenoise.android.media

import java.io.File
import java.security.SecureRandom

private const val RANDOM_TOKEN_BYTES = 16
private const val NIBBLE_SHIFT = 4
private const val NIBBLE_MASK = 0x0F
private val HexDigits = "0123456789abcdef".toCharArray()
private val CiphertextSha256Pattern = Regex("^[0-9a-fA-F]{64}$")

/** Logical in-memory identity for one ephemeral playback copy (never serialized into a filename). */
internal data class EphemeralPlaybackKey(
    val directoryPath: String,
    val messageIdHexLower: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    val ciphertextSha256Lower: String?,
)

/** Attachment identity arguments for [EphemeralPlaybackStore] lookups, publications, and invalidations. */
internal data class EphemeralPlaybackSlot(
    val cacheRoot: File,
    val directoryName: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    val ciphertextSha256: String? = null,
) {
    /** Normalized lowercase 64-hex ciphertext digest, or null when blank or malformed. */
    val normalizedHash: String? = ciphertextSha256?.takeIf(CiphertextSha256Pattern::matches)?.lowercase()

    /** In-memory lookup key for this slot. */
    val key: EphemeralPlaybackKey =
        EphemeralPlaybackKey(
            directoryPath = File(cacheRoot, directoryName).absolutePath,
            messageIdHexLower = messageIdHex.lowercase(),
            attachmentIndex = attachmentIndex,
            sourceEpoch = sourceEpoch,
            ciphertextSha256Lower = normalizedHash,
        )

    /** Stable in-memory coordination key for single-flight and path-lock serialization; never used on disk. */
    val coordinationKey: String =
        "${key.directoryPath}#${key.messageIdHexLower}#${key.attachmentIndex}#${key.sourceEpoch}" +
            "#${key.ciphertextSha256Lower.orEmpty()}"
}

/** One tracked ephemeral playback copy (either in-flight publication or committed for active session use). */
internal class EphemeralPlaybackEntry internal constructor(
    val key: EphemeralPlaybackKey,
    val metadata: PlaybackPlaintextName,
    val file: File,
)

/**
 * In-memory, process-scoped index of ephemeral voice and video playback files.
 *
 * Playback files on disk carry strictly randomized CSPRNG filenames (`ephemeral-<32-hex>.bin`) with no message ID,
 * attachment index, MLS epoch, ciphertext hash, or container extension. Mapping an attachment identity to its active
 * ephemeral file lives only in process memory so nothing survives restart or exposes metadata on disk; every file is
 * retired on playback stop, screen exit, app backgrounding, message removal, and startup sweep (#5397).
 */
internal object EphemeralPlaybackStore {
    internal const val EPHEMERAL_FILE_PREFIX = "ephemeral-"
    internal const val EPHEMERAL_FILE_SUFFIX = ".bin"
    private val random = SecureRandom()

    private val lock = Any()
    private val committedByKey = HashMap<EphemeralPlaybackKey, EphemeralPlaybackEntry>()
    private val pendingEntries = HashSet<EphemeralPlaybackEntry>()
    private val entriesByPath = HashMap<String, EphemeralPlaybackEntry>()

    /** Allocates a fresh metadata-free CSPRNG playback file path inside `cacheRoot/directoryName`. */
    fun allocateFile(
        cacheRoot: File,
        directoryName: String,
    ): File {
        val dir = File(cacheRoot, directoryName)
        val token = ByteArray(RANDOM_TOKEN_BYTES).also(random::nextBytes)
        val chars = CharArray(RANDOM_TOKEN_BYTES * 2)
        for (index in token.indices) {
            val value = token[index].toInt()
            chars[index * 2] = HexDigits[(value ushr NIBBLE_SHIFT) and NIBBLE_MASK]
            chars[index * 2 + 1] = HexDigits[value and NIBBLE_MASK]
        }
        return File(dir, "$EPHEMERAL_FILE_PREFIX${String(chars)}$EPHEMERAL_FILE_SUFFIX")
    }

    /** Returns the active ephemeral file for [slot] if still present and non-empty on disk, touching it. */
    fun lookup(slot: EphemeralPlaybackSlot): File? {
        val entry = synchronized(lock) { committedByKey[slot.key] } ?: return null
        val valid = entry.file.takeIf { it.isFile && it.length() > 0L }?.also(AttachmentPlaintextCache::touch)
        if (valid == null) {
            synchronized(lock) {
                if (committedByKey[slot.key] === entry) {
                    committedByKey.remove(slot.key)
                    entriesByPath.remove(entry.file.absolutePath)
                }
            }
        }
        return valid
    }

    /** Tracks an in-flight ephemeral publication before commit so a concurrent purge or sweep can fence and reap it. */
    fun beginPublication(
        slot: EphemeralPlaybackSlot,
        file: File = allocateFile(slot.cacheRoot, slot.directoryName),
    ): EphemeralPlaybackEntry {
        val entry =
            EphemeralPlaybackEntry(
                key = slot.key,
                metadata =
                    PlaybackPlaintextName(
                        slot.messageIdHex,
                        slot.attachmentIndex,
                        slot.sourceEpoch,
                        slot.normalizedHash,
                    ),
                file = file,
            )
        synchronized(lock) {
            pendingEntries += entry
            entriesByPath[file.absolutePath] = entry
        }
        return entry
    }

    /**
     * Promotes [entry] to committed state if no concurrent purge or sweep evicted it while publishing. Returns false
     * and deletes [entry]'s file when a purge or sweep superseded it.
     */
    fun commitPublication(entry: EphemeralPlaybackEntry): Boolean {
        val displaced: EphemeralPlaybackEntry?
        val accepted: Boolean
        synchronized(lock) {
            if (!pendingEntries.remove(entry)) {
                accepted = false
                displaced = null
            } else {
                accepted = true
                displaced = committedByKey.put(entry.key, entry)
                if (displaced != null && displaced.file.absolutePath != entry.file.absolutePath) {
                    entriesByPath.remove(displaced.file.absolutePath)
                }
                entriesByPath[entry.file.absolutePath] = entry
            }
        }
        if (!accepted) {
            AttachmentPlaintextCache.deleteNowOrOnRelease(entry.file)
            return false
        }
        if (displaced != null && displaced.file.absolutePath != entry.file.absolutePath) {
            AttachmentPlaintextCache.deleteNowOrOnRelease(displaced.file)
        }
        return true
    }

    /** Removes a failed or aborted publication [entry] and schedules off-main deletion once unheld. */
    fun abortPublication(entry: EphemeralPlaybackEntry) {
        synchronized(lock) {
            pendingEntries.remove(entry)
            if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
            if (entriesByPath[entry.file.absolutePath] === entry) entriesByPath.remove(entry.file.absolutePath)
        }
        scheduleDeleteCacheFileNowOrOnRelease(entry.file)
    }

    /**
     * Detaches and returns the currently tracked ephemeral file for [slot] so playback-failure invalidation can delete
     * it under its stripe lock.
     */
    fun detachForInvalidation(slot: EphemeralPlaybackSlot): File? =
        synchronized(lock) {
            committedByKey.remove(slot.key)?.also { entry ->
                if (entriesByPath[entry.file.absolutePath] === entry) {
                    entriesByPath.remove(entry.file.absolutePath)
                }
            }
        }?.file

    /** True while [file] is tracked as a live or pending ephemeral playback file in this process. */
    fun isTrackedFile(file: File): Boolean = synchronized(lock) { entriesByPath.containsKey(file.absolutePath) }

    /**
     * Forgets [file] from the in-memory index and schedules off-main deletion now or when its last hold releases.
     * Returns true when [file] was a tracked ephemeral playback copy.
     */
    fun retireIfTracked(file: File): Boolean {
        if (!forgetFile(file)) return false
        scheduleDeleteCacheFileNowOrOnRelease(file)
        return true
    }

    /** Removes [file] from the in-memory index without performing disk I/O; returns true if it was tracked. */
    fun forgetFile(file: File): Boolean =
        synchronized(lock) {
            val entry = entriesByPath.remove(file.absolutePath) ?: return@synchronized false
            pendingEntries.remove(entry)
            if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
            true
        }

    /** Removes every tracked entry whose playback directory sits under [cacheRoot] (used on full session wipes). */
    fun forgetUnder(cacheRoot: File) {
        val dirs = PlaybackPlaintextDirectories.mapTo(HashSet()) { File(cacheRoot, it).absolutePath }
        synchronized(lock) {
            val toDrop = entriesByPath.values.filter { it.key.directoryPath in dirs }
            toDrop.forEach { entry ->
                entriesByPath.remove(entry.file.absolutePath)
                pendingEntries.remove(entry)
                if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
            }
        }
    }

    /**
     * Removes and schedules deletion of every tracked ephemeral copy under [cacheRoot] whose message id is in
     * [wantedIdsLower] or whose ciphertext digest is in [wantedHashesLower]. Call off the main thread.
     */
    internal fun purgeMessages(
        cacheRoot: File,
        wantedIdsLower: Set<String>,
        wantedHashesLower: Set<String>,
    ): Set<PlaybackPlaintextName> {
        val dirs = PlaybackPlaintextDirectories.mapTo(HashSet()) { File(cacheRoot, it).absolutePath }
        val matched =
            synchronized(lock) {
                entriesByPath.values
                    .filter { entry ->
                        entry.key.directoryPath in dirs &&
                            (
                                entry.key.messageIdHexLower in wantedIdsLower ||
                                    entry.key.ciphertextSha256Lower in wantedHashesLower
                            )
                    }.also { found ->
                        found.forEach { entry ->
                            entriesByPath.remove(entry.file.absolutePath)
                            pendingEntries.remove(entry)
                            if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
                        }
                    }
            }
        matched.forEach { entry -> runCatching { AttachmentPlaintextCache.deleteNowOrOnRelease(entry.file) } }
        return matched.mapTo(HashSet()) { it.metadata }
    }
}
