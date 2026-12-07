package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.ui.conversation.composer.voiceReviewRecoveryOwner
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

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
 * like a text draft. Recording writes `voice-*.m4a` into the chat's directory; a finished take is renamed to
 * `take-*.m4a` beside `take.json`, so recovery's removal of unfinished `voice-*` files never matches a draft.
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

    /** Adopts a finalized recorder file as the chat's draft, replacing any older draft. */
    @Suppress("ReturnCount") // Failed writes stop before the next transaction step.
    fun commit(
        key: VoiceNoteKey,
        file: File,
        durationMs: Long,
        stopReason: VoiceRecordingStopReason?,
    ): VoiceDraft? {
        if (!canRecord(key)) return null
        val dir = recordingDirectory(key)
        if (!finishConsumption(dir)) return null
        val target = File(dir, "$TAKE_PREFIX${System.nanoTime()}.$TAKE_EXTENSION")
        val draft = VoiceDraft(target, durationMs, stopReason)
        val pending = File(dir, PENDING_METADATA)
        // Journal the target before moving the audio. Recovery can finish publishing it
        // once the target exists, while an interrupted move leaves the previous draft valid.
        if (!writeMetadata(pending, draft)) return null
        if (!file.renameTo(target)) {
            pending.delete()
            return null
        }
        publishPending(dir, draft)
        return draft
    }

    /** Records why capture stopped on its own, or clears it once the chat has explained it. */
    fun withStopReason(
        key: VoiceNoteKey,
        draft: VoiceDraft,
        reason: VoiceRecordingStopReason?,
    ): VoiceDraft {
        val updated = draft.copy(stopReason = reason)
        if (draft.file.isFile) {
            val dir = directory(key)
            val index = if (readMetadata(dir, PENDING_METADATA)?.file == draft.file) PENDING_METADATA else METADATA
            writeMetadata(File(dir, index), updated)
        }
        return updated
    }

    /**
     * Reads the chat's draft. An unfinished recorder file means the process died mid-take: it is deleted as lost. Like
     * [draftDirectories] it reads only the disk, never the eviction fence, so any thread may run it; check [canRecord]
     * on the fence owner's thread first.
     */
    fun recover(key: VoiceNoteKey): VoiceDraftRecovery {
        val dir = directory(key)
        val unfinished = dir.listFiles { file -> file.name.startsWith(RECORDING_PREFIX) }.orEmpty()
        unfinished.forEach { it.delete() }
        return if (consumptionMarkers(dir).any(File::isFile)) {
            finishConsumption(dir)
            VoiceDraftRecovery.None
        } else {
            val pending = readMetadata(dir, PENDING_METADATA)
            if (pending != null) publishPending(dir, pending) else File(dir, PENDING_METADATA).delete()
            val draft = pending ?: readMetadata(dir)
            when {
                draft != null -> VoiceDraftRecovery.Ready(draft)
                unfinished.isNotEmpty() -> VoiceDraftRecovery.Lost
                else -> VoiceDraftRecovery.None
            }
        }
    }

    /** Deletes exactly [file] when it is this chat's draft, so a stale owner can never delete a newer take. */
    fun delete(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = false)

    /** Commits retirement for queue admission, using the take as a marker if the ordinary marker cannot be written. */
    fun consumeAccepted(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = consume(key, file, accepted = true)

    /** Commits consumption of the selected take before letting cleanup touch either draft index. */
    @Suppress("ReturnCount") // Reject stale drafts and failed consumption before cleanup.
    private fun consume(
        key: VoiceNoteKey,
        file: File,
        accepted: Boolean,
    ): Boolean {
        val dir = directory(key)
        val pending = readMetadata(dir, PENDING_METADATA)?.file
        val current = pending ?: readMetadata(dir)?.file
        if (current != file) return false
        val marker = File(dir, CONSUMED)
        val marked = runCatching { marker.createNewFile() || marker.isFile }.getOrDefault(false)
        if (!marked && !(accepted && runCatching { file.renameTo(File(dir, ACCEPTED)) }.getOrDefault(false))) {
            return false
        }
        finishConsumption(dir)
        return true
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
            .filterNot { account -> account.name.startsWith(EVICTED_PREFIX) }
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
        return dir.deleteRecursively() && Files.notExists(dir.toPath())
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
        val retired = File(dir.parentFile, "$EVICTED_PREFIX${UUID.randomUUID()}")
        return dir.renameTo(retired) || Files.notExists(dir.toPath())
    }

    /**
     * Deletes only isolated directories, even when a chat now has new drafts at its original path, including an
     * account directory an interrupted [purgeAccount] had already moved aside.
     */
    fun purgeQuarantined(): Boolean {
        val accounts = root.listFiles() ?: return Files.notExists(root.toPath())
        var complete = true
        accounts.filter(File::isDirectory).forEach { account ->
            if (account.name.startsWith(EVICTED_PREFIX)) {
                if (!account.deleteRecursively()) complete = false
                return@forEach
            }
            val retired = account.listFiles { file -> file.name.startsWith(EVICTED_PREFIX) }
            if (retired == null) {
                complete = false
            } else {
                retired.forEach { if (!it.deleteRecursively()) complete = false }
            }
        }
        return complete
    }

    /**
     * Removes every draft of a signed-out or wiped account and reports whether its directory is gone. The directory is
     * first renamed aside in one step, so a delete interrupted by process death can never leave a partial account
     * that a later sign-in would recover; [purgeQuarantined] finishes it. If the rename fails, it is deleted in place.
     */
    fun purgeAccount(accountRef: String): Boolean {
        val dir = accountDirectory(accountRef)
        val retired = File(root, "$EVICTED_PREFIX${UUID.randomUUID()}")
        val target = if (dir.renameTo(retired)) retired else dir
        // A concurrent sweep may already be deleting the moved directory, so success is judged by what is left.
        target.deleteRecursively()
        return Files.notExists(dir.toPath()) && Files.notExists(target.toPath())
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
            .listFiles { file -> file.name.startsWith(TAKE_PREFIX) && file.name.endsWith(".$TAKE_EXTENSION") }
            .orEmpty()
            .toList()

    private fun publishPending(
        dir: File,
        draft: VoiceDraft,
    ) {
        if (File(dir, PENDING_METADATA).renameTo(File(dir, METADATA))) {
            draftFiles(dir).filter { it != draft.file }.forEach { it.delete() }
        }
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
        private const val CONSUMED = "take.consumed"
        private const val ACCEPTED = "take.accepted"
        private const val METADATA = "take.json"
        private const val PENDING_METADATA = "take.pending.json"
        private const val EVICTED_PREFIX = "evicted-"
        private const val TAKE_PREFIX = "take-"
        private const val RECORDING_PREFIX = "voice-"
        private val TAKE_EXTENSION = VoiceRecorder.FILE_EXTENSION
    }
}
