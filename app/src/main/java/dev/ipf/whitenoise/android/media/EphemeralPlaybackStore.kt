package dev.ipf.whitenoise.android.media

import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * Thrown when an ephemeral playback publication is fenced because the app entered the background. Callers treat this
 * as a deferred retry on the next foreground start rather than a persistent attachment download failure.
 */
internal class EphemeralPlaybackBackgroundFencedException : IOException("playback fenced by backgrounding")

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
    val owner: PlaybackAttachmentOwner? = null,
)

/** Attachment identity arguments for [EphemeralPlaybackStore] lookups, publications, and invalidations. */
internal data class EphemeralPlaybackSlot(
    val cacheRoot: File,
    val directoryName: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    val ciphertextSha256: String? = null,
    val owner: PlaybackAttachmentOwner? = null,
    val bodyToken: AttachmentBodyFence.Token? = owner?.let { AttachmentBodyFence.capture(it.account) },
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
            owner = owner,
        )

    /** Stable in-memory coordination key for single-flight and path-lock serialization; never used on disk. */
    val coordinationKey: String =
        "${key.directoryPath}#${key.messageIdHexLower}#${key.attachmentIndex}#${key.sourceEpoch}" +
            "#${key.ciphertextSha256Lower.orEmpty()}#$owner"
}

/** One tracked ephemeral playback copy (either in-flight publication or committed for active session use). */
internal class EphemeralPlaybackEntry internal constructor(
    val key: EphemeralPlaybackKey,
    val metadata: PlaybackPlaintextName,
    val file: File,
    internal val backgroundGeneration: Long = 0L,
    internal val allowWhileBackgrounded: Boolean = false,
    internal val bodyToken: AttachmentBodyFence.Token? = null,
) {
    /** Count of successful lookups after commit, guarded by [EphemeralPlaybackStore.lock]. */
    internal var lookupCount: Int = 0
    internal val removalCallbacks = HashSet<() -> Unit>()
}

/**
 * In-memory, process-scoped index of ephemeral voice and video playback files.
 *
 * Playback files on disk carry strictly randomized CSPRNG filenames (`ephemeral-<32-hex>.bin`) with no message ID,
 * attachment index, MLS epoch, ciphertext hash, or container extension. Mapping an attachment identity to its active
 * ephemeral file lives only in process memory so nothing survives restart or exposes metadata on disk; every file is
 * retired on playback stop, screen exit, app backgrounding, message removal, and startup sweep (#5397).
 *
 * Retired files leave reusable lookup immediately, while their purge identity stays indexed in
 * [retiredPurgeIdentities] until the final in-use hold releases and deletes the file, so hash-only disappearing-message
 * expiry sweeps can still identify and stop an active or paused player.
 */
@Suppress("TooManyFunctions")
internal object EphemeralPlaybackStore {
    internal const val EPHEMERAL_FILE_PREFIX = "ephemeral-"
    internal const val EPHEMERAL_FILE_SUFFIX = ".bin"
    private val random = SecureRandom()

    private val lock = Any()
    private val committedByKey = HashMap<EphemeralPlaybackKey, EphemeralPlaybackEntry>()
    private val pendingEntries = HashSet<EphemeralPlaybackEntry>()
    private val liveByPath = HashMap<String, EphemeralPlaybackEntry>()
    private val retiredPurgeIdentities = HashMap<String, EphemeralPlaybackEntry>()
    private val purgedByRemovalPaths = HashSet<String>()
    private var backgroundGeneration = 0L
    private var appBackgrounded = false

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
        if (slot.owner != null && !(slot.bodyToken?.let(AttachmentBodyFence::isCurrent) == true)) return null
        val entry = synchronized(lock) { committedByKey[slot.key] } ?: return null
        val valid = entry.file.takeIf { it.isFile && it.length() > 0L }?.also(AttachmentPlaintextCache::touch)
        return synchronized(lock) {
            if (committedByKey[slot.key] !== entry) {
                null
            } else if (valid != null) {
                entry.lookupCount++
                valid
            } else {
                committedByKey.remove(slot.key)
                liveByPath.remove(entry.file.absolutePath)
                retiredPurgeIdentities.remove(entry.file.absolutePath)
                null
            }
        }
    }

    /** Looks up only the requested account and chat while retaining the source alias in the indexed key. */
    fun lookupOwned(
        slot: EphemeralPlaybackSlot,
        account: String,
        group: String,
    ): File? {
        val owner =
            synchronized(lock) {
                committedByKey.keys
                    .firstOrNull { key ->
                        key.owner?.account == account &&
                            key.owner.groupIdHex.equals(group, true) &&
                            key.copy(owner = null) == slot.key.copy(owner = null)
                    }?.owner
            } ?: return null
        val token = AttachmentBodyFence.capture(account) ?: return null
        return lookup(slot.copy(owner = owner, bodyToken = token))
    }

    /** Current background fence generation; callers capture before slow source/reference hops. */
    fun currentBackgroundGeneration(): Long = synchronized(lock) { backgroundGeneration }

    /**
     * Resets foreground state at process startup and advances the generation so an async startup sweep only removes
     * pre-existing files and never disturbs ephemeral copies created after `Application.onCreate`.
     */
    fun beginStartupSweepGeneration(): Long =
        synchronized(lock) {
            appBackgrounded = false
            val previous = backgroundGeneration
            backgroundGeneration = previous + 1
            previous
        }

    /** True while the app is currently backgrounded and blocking new foreground-only publications. */
    fun isAppBackgrounded(): Boolean = synchronized(lock) { appBackgrounded }

    /** True when [file] is a live entry created after [maxGeneration] (e.g. after returning to foreground). */
    fun isFromNewerGeneration(
        file: File,
        maxGeneration: Long,
    ): Boolean =
        synchronized(lock) {
            val entry = liveByPath[file.absolutePath] ?: return@synchronized false
            entry.backgroundGeneration > maxGeneration
        }

    /**
     * Tracks app backgrounded state. Entering background advances the sweep generation and drops pending foreground
     * publications; returning to foreground advances the generation past any queued background sweep and re-enables
     * new foreground publications.
     */
    fun setAppBackgrounded(
        backgrounded: Boolean,
        cacheRoot: File? = null,
    ) {
        val dirs =
            cacheRoot?.let { root ->
                PlaybackPlaintextDirectories.mapTo(HashSet()) { File(root, it).absolutePath }
            }
        synchronized(lock) {
            val wasBackgrounded = appBackgrounded
            appBackgrounded = backgrounded
            if (backgrounded) {
                backgroundGeneration++
                dropPendingLocked(dirs)
            } else if (wasBackgrounded) {
                backgroundGeneration++
            }
        }
    }

    /** True when [file] was explicitly revoked by a disappearing-message or delete-for-everyone purge. */
    fun isPurgedByRemoval(file: File): Boolean = synchronized(lock) { purgedByRemovalPaths.contains(file.absolutePath) }

    /**
     * Tracks an in-flight ephemeral publication before commit so a concurrent purge or sweep can fence and reap it.
     * Throws [EphemeralPlaybackBackgroundFencedException] when the app is backgrounded (unless
     * [allowWhileBackgrounded]) or [expectedBackgroundGeneration] has already been superseded by a background sweep.
     */
    fun beginPublication(
        slot: EphemeralPlaybackSlot,
        file: File = allocateFile(slot.cacheRoot, slot.directoryName),
        expectedBackgroundGeneration: Long? = null,
        allowWhileBackgrounded: Boolean = false,
    ): EphemeralPlaybackEntry =
        synchronized(lock) {
            val bodyCurrent = slot.owner == null || AttachmentBodyFence.isCurrentFor(slot.bodyToken, slot.owner.account)
            check(bodyCurrent) { "Attachment body retired" }
            val blockedByBg = !allowWhileBackgrounded && appBackgrounded
            val staleGen = expectedBackgroundGeneration != null && expectedBackgroundGeneration != backgroundGeneration
            if (blockedByBg || staleGen) {
                throw EphemeralPlaybackBackgroundFencedException()
            }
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
                    backgroundGeneration = backgroundGeneration,
                    allowWhileBackgrounded = allowWhileBackgrounded,
                    bodyToken = slot.bodyToken,
                )
            pendingEntries += entry
            liveByPath[file.absolutePath] = entry
            entry
        }

    /**
     * Promotes [entry] to committed state if no concurrent purge or background sweep fenced it while publishing.
     * Returns false and deletes [entry]'s file when a purge or sweep superseded it.
     */
    fun commitPublication(entry: EphemeralPlaybackEntry): Boolean {
        val owner = entry.key.owner ?: return commitCurrentPublication(entry)
        var committed = false
        val fenced =
            AttachmentBodyFence.publishFor(entry.bodyToken, owner.account) {
                committed = commitCurrentPublication(entry)
            }
        if (!fenced) rejectPendingPublication(entry)
        return committed
    }

    /** Removes a fence-rejected pending entry from in-memory tracking and deletes its uncommitted file. */
    private fun rejectPendingPublication(entry: EphemeralPlaybackEntry) {
        synchronized(lock) {
            pendingEntries.remove(entry)
            if (liveByPath[entry.file.absolutePath] === entry) liveByPath.remove(entry.file.absolutePath)
        }
        AttachmentPlaintextCache.deleteNowOrOnRelease(entry.file)
    }

    /** Publishes while the caller owns the account fence, or for independent test and draft inputs. */
    private fun commitCurrentPublication(entry: EphemeralPlaybackEntry): Boolean {
        val displaced: EphemeralPlaybackEntry?
        val accepted: Boolean
        synchronized(lock) {
            val stillPending = pendingEntries.remove(entry)
            val bgMismatch = !entry.allowWhileBackgrounded && entry.backgroundGeneration != backgroundGeneration
            if (!stillPending || bgMismatch) {
                if (liveByPath[entry.file.absolutePath] === entry) liveByPath.remove(entry.file.absolutePath)
                accepted = false
                displaced = null
            } else {
                accepted = true
                displaced = committedByKey.put(entry.key, entry)
                if (displaced != null && displaced.file.absolutePath != entry.file.absolutePath) {
                    liveByPath.remove(displaced.file.absolutePath)
                    retiredPurgeIdentities[displaced.file.absolutePath] = displaced
                }
                liveByPath[entry.file.absolutePath] = entry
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
            if (liveByPath[entry.file.absolutePath] === entry) liveByPath.remove(entry.file.absolutePath)
            retiredPurgeIdentities[entry.file.absolutePath] = entry
        }
        scheduleDeleteCacheFileNowOrOnRelease(entry.file)
    }

    /**
     * Advances the background sweep generation and drops pending foreground publications under [cacheRoot] (or all
     * cache roots when [cacheRoot] is null), returning the new generation so async sweeps skip newer foreground files.
     */
    fun fencePendingPublications(cacheRoot: File? = null): Long {
        val dirs =
            cacheRoot?.let { root ->
                PlaybackPlaintextDirectories.mapTo(HashSet()) { File(root, it).absolutePath }
            }
        return synchronized(lock) {
            backgroundGeneration++
            dropPendingLocked(dirs)
            backgroundGeneration
        }
    }

    /** Drops pending foreground publications under [dirs] while keeping background-allowed entries. */
    private fun dropPendingLocked(dirs: Set<String>?) {
        val fenced =
            pendingEntries.filter { entry ->
                !entry.allowWhileBackgrounded && (dirs == null || entry.key.directoryPath in dirs)
            }
        fenced.forEach { entry ->
            pendingEntries.remove(entry)
            if (liveByPath[entry.file.absolutePath] === entry) liveByPath.remove(entry.file.absolutePath)
        }
    }

    /**
     * Detaches and returns the currently tracked ephemeral file for [slot] so playback-failure invalidation can delete
     * it under its stripe lock.
     */
    fun detachForInvalidation(slot: EphemeralPlaybackSlot): File? =
        synchronized(lock) {
            committedByKey.remove(slot.key)?.also { entry ->
                val path = entry.file.absolutePath
                if (liveByPath[path] === entry) liveByPath.remove(path)
                retiredPurgeIdentities.remove(path)
            }
        }?.file

    /** True while [file] is tracked as a live or pending ephemeral playback file in this process. */
    fun isTrackedFile(file: File): Boolean = synchronized(lock) { liveByPath.containsKey(file.absolutePath) }

    /** True while [file] is tracked as a live or pending publication explicitly permitted to survive backgrounding. */
    fun isBackgroundAllowedFile(file: File): Boolean =
        synchronized(lock) {
            liveByPath[file.absolutePath]?.allowWhileBackgrounded == true
        }

    /** True when another consumer has already looked up [file] via [lookup] since commit. */
    fun hasBeenLookedUp(file: File): Boolean =
        synchronized(lock) {
            (liveByPath[file.absolutePath]?.lookupCount ?: 0) > 0
        }

    /** True when [file] is either live or retired-but-still-awaiting-deletion in this process. */
    fun isKnownFile(file: File): Boolean =
        synchronized(lock) {
            val path = file.absolutePath
            liveByPath.containsKey(path) || retiredPurgeIdentities.containsKey(path)
        }

    /**
     * Atomically verifies [file] is still live (unretired) and acquires an in-use hold on it under the store lock so a
     * concurrent retirement or sweep cannot slip between check and hold. Caller must release the hold when true.
     */
    fun tryAcquireLiveHold(file: File): Boolean =
        synchronized(lock) {
            if (!liveByPath.containsKey(file.absolutePath)) return@synchronized false
            holdCacheFileInUse(file)
            true
        }

    /**
     * Atomically acquires an in-use hold on [file] if it is still known to this store (live or retired while another
     * hold kept it alive), so an active player never starts without a cache hold. Caller must release when true.
     */
    fun tryAcquireAnyTrackedHold(file: File): Boolean =
        synchronized(lock) {
            val path = file.absolutePath
            if (!liveByPath.containsKey(path) && !retiredPurgeIdentities.containsKey(path)) return@synchronized false
            holdCacheFileInUse(file)
            true
        }

    /**
     * Retires [file] from reusable lookup while retaining its purge identity until final deletion, and schedules
     * off-main deletion now or when its last hold releases. Returns true when [file] was a live tracked copy.
     */
    fun retireIfTracked(file: File): Boolean {
        if (!retireHeldFile(file)) return false
        scheduleDeleteCacheFileNowOrOnRelease(file)
        return true
    }

    /**
     * Retires a newly published [file] whose originating single-flight lost all callers before adoption, unless
     * another consumer already looked it up after commit.
     */
    fun retireIfUnadopted(file: File): Boolean {
        val shouldDelete =
            synchronized(lock) {
                val path = file.absolutePath
                val entry = liveByPath[path] ?: return@synchronized false
                if (entry.lookupCount > 0) return@synchronized false
                liveByPath.remove(path)
                pendingEntries.remove(entry)
                if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
                retiredPurgeIdentities[path] = entry
                true
            }
        if (shouldDelete) scheduleDeleteCacheFileNowOrOnRelease(file)
        return shouldDelete
    }

    /** Retires the committed ephemeral copy for [slot] if no consumer has adopted or looked it up yet. */
    fun retireIfUnadopted(slot: EphemeralPlaybackSlot): Boolean {
        val file = synchronized(lock) { committedByKey[slot.key]?.takeIf { it.lookupCount == 0 }?.file } ?: return false
        return retireIfUnadopted(file)
    }

    /**
     * Removes [file] from reusable live lookup while preserving its purge identity in [retiredPurgeIdentities] until
     * [onFileDeleted] runs after its final hold releases. Returns true if [file] was in the live index.
     */
    fun retireHeldFile(file: File): Boolean =
        synchronized(lock) {
            val path = file.absolutePath
            val entry = liveByPath.remove(path) ?: return@synchronized false
            pendingEntries.remove(entry)
            if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
            retiredPurgeIdentities[path] = entry
            true
        }

    /** Removes [file] completely from both live and retired purge indexes once the disk file is gone. */
    fun onFileDeleted(file: File) {
        if (file.exists()) return
        synchronized(lock) {
            val path = file.absolutePath
            val live = liveByPath.remove(path)
            if (live != null) {
                pendingEntries.remove(live)
                if (committedByKey[live.key] === live) committedByKey.remove(live.key)
            }
            retiredPurgeIdentities.remove(path)
            purgedByRemovalPaths.remove(path)
        }
    }

    /** Removes [file] completely from the in-memory index without performing disk I/O; returns true if tracked. */
    fun forgetFile(file: File): Boolean =
        synchronized(lock) {
            val path = file.absolutePath
            val live = liveByPath.remove(path)
            if (live != null) {
                pendingEntries.remove(live)
                if (committedByKey[live.key] === live) committedByKey.remove(live.key)
            }
            val retired = retiredPurgeIdentities.remove(path)
            purgedByRemovalPaths.remove(path)
            live != null || retired != null
        }

    /** Removes every tracked entry whose playback directory sits under [cacheRoot] (used on full session wipes). */
    fun forgetUnder(cacheRoot: File) {
        val dirs = PlaybackPlaintextDirectories.mapTo(HashSet()) { File(cacheRoot, it).absolutePath }
        synchronized(lock) {
            liveByPath.values.filter { it.key.directoryPath in dirs }.forEach { entry ->
                liveByPath.remove(entry.file.absolutePath)
                pendingEntries.remove(entry)
                if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
                purgedByRemovalPaths.remove(entry.file.absolutePath)
            }
            retiredPurgeIdentities.values.filter { it.key.directoryPath in dirs }.forEach { entry ->
                retiredPurgeIdentities.remove(entry.file.absolutePath)
                purgedByRemovalPaths.remove(entry.file.absolutePath)
            }
        }
    }

    /** Returns provenance while the playback copy is live or retained for checked deletion. */
    fun attachmentOwner(file: File): PlaybackAttachmentOwner? =
        synchronized(lock) {
            (liveByPath[file.absolutePath] ?: retiredPurgeIdentities[file.absolutePath])?.key?.owner
        }

    /** Registers an active decoder against its existing tracked input, refusing a retired input. */
    fun onAttachmentRemoved(
        file: File,
        stop: () -> Unit,
    ): () -> Unit {
        if (!isEphemeralPlaybackFileName(file.name)) return {}
        val entry =
            synchronized(lock) {
                (liveByPath[file.absolutePath] ?: retiredPurgeIdentities[file.absolutePath])
                    ?.takeUnless { file.absolutePath in purgedByRemovalPaths }
                    ?.also { it.removalCallbacks += stop }
            }
        if (entry == null) stop()
        return {
            synchronized(lock) { entry?.removalCallbacks?.remove(stop) }
            Unit
        }
    }

    /** Stops registered decoders once after retirement, without holding the store lock during callbacks. */
    fun stopRemovedPlayback(files: Set<File>) {
        val callbacks =
            synchronized(lock) {
                files.flatMap { file ->
                    val list = retiredPurgeIdentities[file.absolutePath]?.removalCallbacks ?: return@flatMap emptyList()
                    list.toList().also { list.clear() }
                }
            }
        callbacks.forEach { callback -> runCatching(callback).let {} }
    }

    /** Retires matching copies before IO and keeps their paths indexed until checked unlink succeeds. */
    fun retireAttachments(
        account: String,
        groupIdHex: String? = null,
        messageIdsHex: Set<String> = emptySet(),
        attachmentIndex: Int? = null,
    ): Set<File> =
        synchronized(lock) {
            val matched =
                (liveByPath.values + retiredPurgeIdentities.values)
                    .filter {
                        it.key.owner?.matches(account, groupIdHex, messageIdsHex, attachmentIndex) == true
                    }.distinctBy { it.file.absolutePath }
            matched.forEach { entry ->
                val path = entry.file.absolutePath
                liveByPath.remove(path)
                pendingEntries.remove(entry)
                if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
                retiredPurgeIdentities[path] = entry
                purgedByRemovalPaths += path
            }
            matched.mapTo(HashSet()) { it.file }
        }

    /**
     * Removes and schedules deletion of every tracked ephemeral copy (live or retired-but-held) under [cacheRoot]
     * whose message id is in [wantedIdsLower] or whose ciphertext digest is in [wantedHashesLower]. Call off Main.
     */
    internal fun purgeMessages(
        cacheRoot: File,
        wantedIdsLower: Set<String>,
        wantedHashesLower: Set<String>,
    ): Set<PlaybackPlaintextName> {
        val dirs = PlaybackPlaintextDirectories.mapTo(HashSet()) { File(cacheRoot, it).absolutePath }
        val matches: (EphemeralPlaybackEntry) -> Boolean = { entry ->
            entry.key.directoryPath in dirs &&
                (
                    entry.key.messageIdHexLower in wantedIdsLower ||
                        entry.key.ciphertextSha256Lower in wantedHashesLower
                )
        }
        val matched =
            synchronized(lock) {
                val foundLive = liveByPath.values.filter(matches)
                foundLive.forEach { entry ->
                    val path = entry.file.absolutePath
                    liveByPath.remove(path)
                    pendingEntries.remove(entry)
                    if (committedByKey[entry.key] === entry) committedByKey.remove(entry.key)
                    retiredPurgeIdentities[path] = entry
                }
                val foundRetired = retiredPurgeIdentities.values.filter(matches)
                (foundLive + foundRetired).distinctBy { it.file.absolutePath }.also { all ->
                    all.forEach { purgedByRemovalPaths += it.file.absolutePath }
                }
            }
        matched.forEach { entry -> runCatching { AttachmentPlaintextCache.deleteNowOrOnRelease(entry.file) } }
        return matched.mapTo(HashSet()) { it.metadata }
    }
}
