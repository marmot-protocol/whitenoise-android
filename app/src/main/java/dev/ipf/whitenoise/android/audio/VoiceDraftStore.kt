package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.media.VideoMetadataScrubber
import dev.ipf.whitenoise.android.media.VideoScrubResult
import dev.ipf.whitenoise.android.ui.conversation.composer.voiceReviewRecoveryOwner
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One chat's voice-note scope; its directory name is hashed, so no account or chat id is stored in clear. */
internal data class VoiceNoteKey(
    val accountRef: String,
    val groupIdHex: String,
)

/** A finished, unsent take waiting in review for its chat. */
internal data class VoiceDraft(
    val file: File,
    val durationMs: Long,
    /** Why capture stopped on its own, until the chat has explained it once; null for an ordinary Stop. */
    val stopReason: VoiceRecordingStopReason? = null,
)

/** What the store found for a chat that has no live recording in this process. */
internal sealed interface VoiceDraftRecovery {
    /** Nothing was waiting. */
    data object None : VoiceDraftRecovery

    /** A finished take is waiting in review. */
    data class Ready(
        val draft: VoiceDraft,
    ) : VoiceDraftRecovery

    /** The process ended mid-recording; the unfinished file had no index and was deleted. */
    data object Lost : VoiceDraftRecovery
}

/**
 * Keeps each chat's unsent voice take in private no-backup storage until it is sent or discarded, with no expiry,
 * like a text draft. Recording writes `voice-*.m4a` into the chat's directory; a finished take is encrypted with
 * Keystore-backed AES-256-GCM into `take-*.enc` beside `take.json` and the plaintext recording is deleted, so
 * recovery's removal of unfinished `voice-*` files never matches a draft. Legacy plaintext `take-*.m4a` drafts
 * are migrated one-way into `take-*.enc` on recovery.
 */
@Suppress("TooManyFunctions") // Keep transactions and recovery in one storage owner.
internal class VoiceDraftStore(
    private val root: File,
    private val evictionPending: (String) -> Boolean = { false },
) {
    /** The chat's private directory, named from hashes of the account and of the account and chat. */
    fun directory(key: VoiceNoteKey): File = File(accountDirectory(key.accountRef), chatName(key))

    private fun accountDirectory(accountRef: String): File = File(root, voiceReviewRecoveryOwner(accountRef, ""))

    /** Where the recorder writes this chat's live take. */
    fun recordingDirectory(key: VoiceNoteKey): File = directory(key).apply { mkdirs() }

    /** Encrypts and adopts a finalized recorder file as the chat's draft, replacing any older draft. */
    @Suppress("ReturnCount") // Failed writes stop before the next transaction step.
    fun commit(
        key: VoiceNoteKey,
        file: File,
        durationMs: Long,
        stopReason: VoiceRecordingStopReason?,
    ): VoiceDraft? {
        if (!canRecord(key)) return null
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            dir.mkdirs()
            if (!finishConsumption(dir)) return@synchronized null
            if (VideoMetadataScrubber.scrub(file) !is VideoScrubResult.Scrubbed) {
                file.delete()
                return@synchronized null
            }
            val target = File(dir, "$TAKE_PREFIX${System.nanoTime()}.$ENCRYPTED_EXTENSION")
            val draft = VoiceDraft(target, durationMs, stopReason)
            val pending = File(dir, PENDING_METADATA)
            // Journal the target before encrypting the audio. Recovery can finish publishing it
            // once the target exists, while an interrupted write leaves the previous draft valid.
            if (!writeMetadata(pending, draft)) return@synchronized null
            if (!VoiceDraftCipher.encryptToFile(file, target)) {
                pending.delete()
                target.delete()
                return@synchronized null
            }
            file.delete()
            publishPending(dir, draft)
            draft
        }
    }

    /**
     * Lock in path order so two concurrent upgrades cannot deadlock. Only finished takes participate.
     * A complete pending index is recoverable after process death, even if its final rename fails.
     */
    fun moveDraft(
        old: VoiceNoteKey,
        head: VoiceNoteKey,
    ): Boolean {
        if (old.accountRef != head.accountRef || old == head) return false
        val from = directory(old)
        val to = directory(head)
        val (first, second) = listOf(from, to).sortedBy { it.path }
        return synchronized(chatLockFor(first)) {
            synchronized(chatLockFor(second)) {
                transferLocked(from, to)
            }
        }
    }

    /**
     * The source index is the transfer journal. Both directories share the same private filesystem.
     * Stage only ciphertext under the same basename, then atomically move the index into the
     * destination's pending slot. A restart can recover exactly one side of that rename, even
     * if cleanup fails or the successor is sent or discarded before the inventory is updated.
     */
    @Suppress("ReturnCount")
    private fun transferLocked(
        from: File,
        to: File,
    ): Boolean {
        if (!finishConsumption(from) || !finishConsumption(to)) return false
        val pending = readMetadata(from, PENDING_METADATA)
        if (pending != null && !publishPending(from, pending)) return false
        val original = readMetadata(from) ?: return !File(from, METADATA).exists()
        // A stale index must not become readable as soon as the staged file appears.
        if (File(to, PENDING_METADATA).isFile || File(to, METADATA).isFile) return false
        if (!to.isDirectory && !to.mkdirs()) return false
        val source = indexedTransferSource(from, original) ?: return false
        val target = File(to, source.file.name)
        if (!VoiceDraftCipher.rewrap(source.file, target)) return false
        if (!File(from, METADATA).renameTo(File(to, PENDING_METADATA))) {
            target.delete()
            return false
        }
        source.file.delete()
        publishPending(to, source.copy(file = target))
        return true
    }

    /** Only hand off an index that names the final encrypted take in its own directory. */
    private fun indexedTransferSource(
        from: File,
        original: VoiceDraft,
    ): VoiceDraft? {
        if (original.file.parentFile != from || !original.file.name.startsWith(TAKE_PREFIX)) return null
        val source = migrateLegacyPlaintextDraft(from, original)
        return source.takeIf { VoiceDraftCipher.isEncryptedDraft(it.file) && readMetadata(from)?.file == it.file }
    }

    /** Records why capture stopped on its own, or clears it once the chat has explained it. */
    fun withStopReason(
        key: VoiceNoteKey,
        draft: VoiceDraft,
        reason: VoiceRecordingStopReason?,
    ): VoiceDraft {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            val updated = draft.copy(stopReason = reason)
            if (draft.file.isFile && consumptionMarkers(dir).none(File::isFile)) {
                // A callback from a retired owner must never re-index leftover ciphertext.
                val pending = readMetadata(dir, PENDING_METADATA)
                if ((pending ?: readMetadata(dir))?.file == draft.file) {
                    val index = if (pending == null) METADATA else PENDING_METADATA
                    writeMetadata(File(dir, index), updated)
                }
            }
            updated
        }
    }

    /**
     * Reads the chat's draft. An unfinished recorder file means the process died mid-take: it is deleted as lost. Like
     * [draftDirectories] it reads only the disk, never the eviction fence, so any thread may run it; check [canRecord]
     * on the fence owner's thread first.
     */
    fun recover(key: VoiceNoteKey): VoiceDraftRecovery {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            val unfinished = dir.listFiles { file -> file.name.startsWith(RECORDING_PREFIX) }.orEmpty()
            unfinished.forEach { it.delete() }
            dir
                .listFiles { file -> file.name.startsWith(TAKE_PREFIX) && file.name.endsWith(".tmp") }
                .orEmpty()
                .forEach { it.delete() }
            if (consumptionMarkers(dir).any(File::isFile)) {
                finishConsumption(dir)
                VoiceDraftRecovery.None
            } else {
                val pending = readMetadata(dir, PENDING_METADATA)
                if (pending != null) publishPending(dir, pending) else File(dir, PENDING_METADATA).delete()
                val draft = (pending ?: readMetadata(dir))?.let { migrateLegacyPlaintextDraft(dir, it) }
                when {
                    draft != null -> VoiceDraftRecovery.Ready(draft)
                    unfinished.isNotEmpty() -> VoiceDraftRecovery.Lost
                    else -> VoiceDraftRecovery.None
                }
            }
        }
    }

    /** One-way migration of a legacy plaintext `take-*.m4a` draft into an authenticated `take-*.enc` file. */
    @Suppress("ReturnCount")
    private fun migrateLegacyPlaintextDraft(
        dir: File,
        draft: VoiceDraft,
    ): VoiceDraft {
        if (VoiceDraftCipher.isEncryptedDraft(draft.file)) return draft
        val target = File(dir, "$TAKE_PREFIX${System.nanoTime()}.$ENCRYPTED_EXTENSION")
        val migrated = draft.copy(file = target)
        val pending = File(dir, PENDING_METADATA)
        if (!writeMetadata(pending, migrated)) return draft
        if (!VoiceDraftCipher.encryptToFile(draft.file, target)) {
            pending.delete()
            target.delete()
            return draft
        }
        publishPending(dir, migrated)
        draft.file.delete()
        return migrated
    }

    /** Chat directory names holding an unmigrated legacy plaintext draft; filter with [withoutFenced] on Main. */
    fun legacyDraftDirectories(): Set<String> {
        val candidates = HashSet<String>()
        root.listFiles().orEmpty().forEach { account ->
            account.listFiles().orEmpty().forEach { dir ->
                if (!dir.isDirectory || dir.name.startsWith(EVICTED_PREFIX)) return@forEach
                synchronized(chatLockFor(dir)) {
                    if (!dir.isDirectory || consumptionMarkers(dir).any(File::isFile)) return@synchronized
                    val draft = readMetadata(dir, PENDING_METADATA) ?: readMetadata(dir) ?: return@synchronized
                    if (!VoiceDraftCipher.isEncryptedDraft(draft.file)) candidates += dir.name
                }
            }
        }
        return candidates
    }

    /**
     * Eagerly migrates legacy plaintext `take-*.m4a` drafts off Main under each chat's per-directory lock,
     * serialized with [recover], [commit], and [delete] for that chat without blocking other chats.
     */
    fun migrateLegacyDrafts(allowedChats: Set<String>? = null) {
        root.listFiles().orEmpty().forEach { account ->
            account.listFiles().orEmpty().forEach { dir ->
                if (!dir.isDirectory || dir.name.startsWith(EVICTED_PREFIX)) return@forEach
                if (allowedChats != null && dir.name !in allowedChats) return@forEach
                if (allowedChats == null && evictionPending(dir.name)) return@forEach
                synchronized(chatLockFor(dir)) {
                    if (!dir.isDirectory || consumptionMarkers(dir).any(File::isFile)) return@synchronized
                    val pending = readMetadata(dir, PENDING_METADATA)
                    val draft = pending ?: readMetadata(dir) ?: return@synchronized
                    if (!VoiceDraftCipher.isEncryptedDraft(draft.file)) {
                        migrateLegacyPlaintextDraft(dir, draft)
                    }
                }
            }
        }
    }

    /** Deletes exactly [file] when it is this chat's draft, so a stale owner can never delete a newer take. */
    fun delete(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = false, finishNow = true)

    /** Commits retirement for queue admission, using the take as a marker if the ordinary marker cannot be written. */
    fun consumeAccepted(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = true, finishNow = true)

    /** Durably marks [file] discarded so file unlinking can finish off Main via [finishConsumption]. */
    fun markDeleted(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = false, finishNow = false)

    /** Durably marks [file] queue-accepted so file unlinking can finish off Main via [finishConsumption]. */
    fun markAccepted(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = true, finishNow = false)

    /** Finishes deleting audio, index, and marker files for a chat already marked consumed; call off Main. */
    fun finishConsumption(key: VoiceNoteKey): Boolean {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) { finishConsumption(dir) }
    }

    /** Commits consumption of the selected take before letting cleanup touch either draft index. */
    @Suppress("ReturnCount") // Reject stale drafts and failed consumption before cleanup.
    private fun consume(
        key: VoiceNoteKey,
        file: File,
        accepted: Boolean,
        finishNow: Boolean,
    ): Boolean {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            val pending = readMetadata(dir, PENDING_METADATA)?.file
            val current = pending ?: readMetadata(dir)?.file
            if (current != file) return@synchronized false
            val marker = File(dir, CONSUMED)
            val marked = runCatching { marker.createNewFile() || marker.isFile }.getOrDefault(false)
            if (!marked && !(accepted && runCatching { file.renameTo(File(dir, ACCEPTED)) }.getOrDefault(false))) {
                return@synchronized false
            }
            if (finishNow) finishConsumption(dir)
            true
        }
    }

    /** The hashed directory name of [key], as listed by [draftDirectories]. */
    fun chatName(key: VoiceNoteKey): String = voiceReviewRecoveryOwner(key.accountRef, key.groupIdHex)

    /**
     * Chat directories holding a finished draft, read once so chat rows can mark them without per-row disk reads.
     * The walk reads only the disk, never the eviction fence, so any thread may run it; pass the result through
     * [withoutFenced] on the fence owner's thread.
     */
    fun draftDirectories(): Set<String> =
        root
            .listFiles()
            .orEmpty()
            .flatMap { account ->
                account.listFiles().orEmpty().filter { dir ->
                    !dir.name.startsWith(EVICTED_PREFIX) &&
                        consumptionMarkers(dir).none(File::isFile) &&
                        (File(dir, METADATA).isFile || readMetadata(dir, PENDING_METADATA) != null)
                }
            }.mapTo(HashSet()) { it.name }

    /** [chatNames] without the chats a confirmed removal still fences; call on the thread that owns the fence. */
    fun withoutFenced(chatNames: Set<String>): Set<String> = chatNames.filterNotTo(HashSet(), evictionPending)

    /** A confirmed removal fences the old directory until it is removed or moved out of the active path. */
    fun canRecord(key: VoiceNoteKey): Boolean = !evictionPending(chatName(key))

    /** Removes the chat's whole directory, for a chat that left the account. */
    fun purge(key: VoiceNoteKey): Boolean {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            dir.deleteRecursively() && Files.notExists(dir.toPath())
        }
    }

    /**
     * How many [quarantine]s have finished, so an index walk that overlapped one knows its listing may name a directory
     * that has since left the active path. Read and written on the thread that owns the eviction fence, which still
     * fences the chat while its quarantine runs on a worker.
     */
    var isolations = 0
        private set

    /** Counts a finished [quarantine]; call on the thread that owns the eviction fence, before lifting the fence. */
    fun noteIsolation() {
        isolations++
    }

    /**
     * Atomically moves an evicted directory away from the path a rejoined chat will use. Pure disk work: the caller
     * keeps the chat fenced until it has called [noteIsolation].
     */
    fun quarantine(key: VoiceNoteKey): Boolean {
        val dir = directory(key)
        return synchronized(chatLockFor(dir)) {
            val retired = File(dir.parentFile, "$EVICTED_PREFIX${UUID.randomUUID()}")
            dir.renameTo(retired) || Files.notExists(dir.toPath())
        }
    }

    /** Deletes only isolated directories, even when a chat now has new drafts at its original path. */
    fun purgeQuarantined(): Boolean {
        val accounts = root.listFiles() ?: return Files.notExists(root.toPath())
        var complete = true
        accounts.filter(File::isDirectory).forEach { account ->
            val retired = account.listFiles { file -> file.name.startsWith(EVICTED_PREFIX) }
            if (retired == null) {
                complete = false
            } else {
                retired.forEach { if (!it.deleteRecursively()) complete = false }
            }
        }
        return complete
    }

    /** Removes every draft of a signed-out or wiped account and reports whether its directory is gone. */
    fun purgeAccount(accountRef: String): Boolean {
        val dir = accountDirectory(accountRef)
        dir.listFiles().orEmpty().forEach { chatDir ->
            synchronized(chatLockFor(chatDir)) {
                chatDir.deleteRecursively()
            }
        }
        return dir.deleteRecursively() && Files.notExists(dir.toPath())
    }

    /** Leaves the consumption markers in place until both indexes and any listed audio have been removed. */
    private fun finishConsumption(dir: File): Boolean {
        val markers = consumptionMarkers(dir)
        if (markers.none(File::isFile)) return markers.none(File::exists)
        val indexes = listOf(File(dir, METADATA), File(dir, PENDING_METADATA))
        val files = indexes + draftFiles(dir)
        files.forEach { it.delete() }
        val filesRemoved = files.none(File::exists)
        if (filesRemoved) markers.forEach { it.delete() }
        return filesRemoved && markers.none(File::exists)
    }

    /** Both markers make this directory's current and pending draft indexes ineligible for recovery. */
    private fun consumptionMarkers(dir: File): List<File> = listOf(File(dir, CONSUMED), File(dir, ACCEPTED))

    private fun draftFiles(dir: File): List<File> =
        dir
            .listFiles { file ->
                file.name.startsWith(TAKE_PREFIX) &&
                    (
                        file.name.endsWith(".$ENCRYPTED_EXTENSION") ||
                            file.name.endsWith(".$TAKE_EXTENSION") ||
                            file.name.endsWith(".tmp")
                    )
            }.orEmpty()
            .toList()

    /** A transfer must retire any older index before it can hand off the current one. */
    private fun publishPending(
        dir: File,
        draft: VoiceDraft,
    ): Boolean {
        if (!File(dir, PENDING_METADATA).renameTo(File(dir, METADATA))) return false
        draftFiles(dir).filter { it != draft.file }.forEach { it.delete() }
        return true
    }

    private fun writeMetadata(
        index: File,
        draft: VoiceDraft,
    ): Boolean {
        val json =
            JSONObject()
                .put("v", 1)
                .put("state", "review")
                .put("file", draft.file.name)
                .put("durationMs", draft.durationMs)
                .put("stopReason", draft.stopReason?.name ?: JSONObject.NULL)
        val temp = File(index.parentFile, "${index.name}.tmp")
        val saved =
            runCatching {
                temp.writeText(json.toString())
                temp.renameTo(index)
            }.getOrDefault(false)
        if (!saved) temp.delete()
        return saved
    }

    private fun readMetadata(
        dir: File,
        index: String = METADATA,
    ): VoiceDraft? =
        runCatching {
            val json = JSONObject(File(dir, index).readText())
            val file = File(dir, json.getString("file"))
            val reason = json.optString("stopReason").takeIf { it.isNotEmpty() && it != "null" }
            VoiceDraft(
                file = file,
                durationMs = json.getLong("durationMs"),
                stopReason = reason?.let { name -> VoiceRecordingStopReason.entries.firstOrNull { it.name == name } },
            ).takeIf { file.isFile && it.durationMs > 0L }
        }.getOrNull()

    companion object {
        private val chatLocks = ConcurrentHashMap<String, Any>()
        private const val CONSUMED = "take.consumed"
        private const val ACCEPTED = "take.accepted"
        private const val METADATA = "take.json"
        private const val PENDING_METADATA = "take.pending.json"
        private const val EVICTED_PREFIX = "evicted-"
        private const val TAKE_PREFIX = "take-"
        private const val RECORDING_PREFIX = "voice-"
        private const val ENCRYPTED_EXTENSION = VoiceDraftCipher.ENCRYPTED_EXTENSION
        private val TAKE_EXTENSION = VoiceRecorder.FILE_EXTENSION

        private fun chatLockFor(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return chatLocks.computeIfAbsent(key) { Any() }
        }

        /** True when [file] is an encrypted voice draft envelope. */
        fun isEncryptedDraft(file: File): Boolean = VoiceDraftCipher.isEncryptedDraft(file)

        /** Reads plaintext M4A bytes for [file], decrypting in memory when [file] is an encrypted draft. */
        fun readAudioBytes(file: File): ByteArray? = VoiceDraftCipher.readAudioBytes(file)
    }
}
