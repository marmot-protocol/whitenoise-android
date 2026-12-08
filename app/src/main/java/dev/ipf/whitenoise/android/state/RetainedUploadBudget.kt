package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import java.util.Collections
import java.util.WeakHashMap

/**
 * Process-wide ceiling on retained in-memory upload bytes: two conversations' full retained queues. One chat's
 * failed album then never forces another chat's album out of memory, while the retention window's 32 chats no
 * longer multiply the per-conversation cap into a gigabyte of plaintext.
 */
internal const val RETAINED_UPLOADS_PROCESS_MAX_BYTES: Long = 2L * ConversationController.MEDIA_RETAINED_MAX_BYTES

/** Moves a retained send's in-memory items into private staged files. */
internal fun interface RetainedUploadSpiller {
    /**
     * Writes the in-memory items of [attachments] to private snapshots off Main, then calls [done] once on Main
     * with the same items moved into those files, or with null, leaving no file behind, when it could not.
     */
    fun spill(
        attachments: List<PendingAttachment>,
        done: (List<PendingAttachment>?) -> Unit,
    )
}

/**
 * The caps on retained in-memory upload bytes and what may release them. [isInFlight] names upload slots a
 * queued or running job owns; without a [spiller], uploads over a cap are evicted as before.
 */
internal class RetainedUploadLimits(
    val processMaxBytes: Long = RETAINED_UPLOADS_PROCESS_MAX_BYTES,
    val conversationMaxBytes: Long = ConversationController.MEDIA_RETAINED_MAX_BYTES,
    val isInFlight: (conversationKey: String, uploadKey: String) -> Boolean = { _, _ -> false },
    val spiller: RetainedUploadSpiller? = null,
)

/** One retained conversation's upload queue, as [RetainedUploadBudget] reads it. */
internal class RetainedUploadOwner(
    val conversationKey: String,
    val uploads: ByteSizeLruCache<String, RetainedMediaUpload>,
)

/** Heap bytes this send's in-memory items hold; file-backed items hold none. */
internal val RetainedMediaUpload.inMemoryByteCount: Long
    get() = attachments.sumOf { it.inMemoryBytes?.size?.toLong() ?: 0L }

/**
 * Keeps retained in-memory upload bytes within the per-conversation cap and, across every retained conversation,
 * within the process cap. Over a cap, the least recently used sends, oldest conversation first, move into private
 * staged files so their Retry still has every byte. A send that cannot move, or whose move failed, is evicted, as
 * the per-conversation cap did before. An upload a job owns and a send MDK has accepted are never touched; a
 * send holding intake resources until acceptance may spill, keeping its hold, but is never evicted. [owners]
 * lists conversations least recently used first. Main only.
 */
internal class RetainedUploadBudget(
    private val limits: RetainedUploadLimits,
    private val closeStaged: (StagedUploadSource) -> Unit,
    private val owners: () -> List<RetainedUploadOwner>,
) {
    // Sends whose bytes are being written out count as released, so one overflow starts one spill per send.
    private val spilling = mutableSetOf<RetainedMediaUpload>()
    private val unspillable = Collections.newSetFromMap(WeakHashMap<RetainedMediaUpload, Boolean>())
    private var enforcing = false
    private var rerun = false

    /** Brings every cap back within bounds; [added], a (conversation, upload) slot just queued, is left alone. */
    fun enforce(added: Pair<String, String>? = null) {
        if (enforcing) {
            rerun = true
            return
        }
        enforcing = true
        try {
            do {
                rerun = false
                val all = owners()
                all.forEach { owner -> reduce(listOf(owner), limits.conversationMaxBytes, added) }
                reduce(all, limits.processMaxBytes, added)
            } while (rerun)
        } finally {
            enforcing = false
        }
    }

    private fun reduce(
        owners: List<RetainedUploadOwner>,
        maxBytes: Long,
        added: Pair<String, String>?,
    ) {
        val held = owners.flatMap { owner -> owner.uploads.entriesSnapshot().map { Held(owner, it.first, it.second) } }
        var excess = held.sumOf { if (it.upload in spilling) 0L else it.upload.inMemoryByteCount } - maxBytes
        if (excess <= 0L) return
        val releasable = held.filter { it.upload !in spilling && it.slot != added && isReleasable(it) }
        // Every send that can spill goes before any send is evicted; each group keeps its LRU order. A send
        // holding intake resources may spill, which keeps its hold, but is never evicted, which would end it.
        val (toSpill, inMemory) = releasable.partition { isSpillable(it.upload) }
        val toEvict = inMemory.filter { !it.upload.holdsSource }
        for (candidate in toSpill + toEvict) {
            if (excess <= 0L) break
            excess -= candidate.upload.inMemoryByteCount
            if (candidate in toSpill) startSpill(candidate) else candidate.owner.uploads.remove(candidate.key)
        }
    }

    /**
     * Whether nothing else uses this send's bytes right now: no upload job and no MDK acceptance. An intake hold
     * only waits for the send to settle, so it does not stop a spill; [reduce] keeps such a send from eviction.
     */
    private fun isReleasable(held: Held): Boolean {
        val upload = held.upload
        return !limits.isInFlight(held.owner.conversationKey, held.key) &&
            upload.localAcceptance == null &&
            !upload.acceptedPending &&
            upload.inMemoryByteCount > 0L
    }

    /**
     * Whether a Retry of this send can upload from files exactly as it would from memory. Captured replies admit
     * through their native reply draft's inline bodies, and stored draft files upload from the draft by id.
     */
    private fun isSpillable(upload: RetainedMediaUpload): Boolean =
        limits.spiller != null &&
            upload !in unspillable &&
            upload.replyRevision == null &&
            !upload.isDraftStored &&
            upload.attachments.all { it.hasContent }

    private fun startSpill(held: Held) {
        val from = held.upload.attachments
        spilling += held.upload
        checkNotNull(limits.spiller).spill(from) { spilled -> finishSpill(held, from, spilled) }
    }

    /**
     * Swaps the snapshots in while the same send is still cached and releasable with the same items; otherwise
     * closes them and enforces again, so other sends make up the bytes this one still holds. A failed spill
     * leaves the send to eviction if it still overflows.
     */
    private fun finishSpill(
        held: Held,
        from: List<PendingAttachment>,
        spilled: List<PendingAttachment>?,
    ) {
        spilling -= held.upload
        val adopted =
            spilled != null &&
                isReleasable(held) &&
                held.owner.uploads.recount(held.key) { current ->
                    current === held.upload && current.adoptSpilledAttachments(from, spilled)
                }
        if (adopted) return
        spilled.orEmpty().forEach { attachment ->
            val source = attachment.sourceFile
            if (source != null && from.none { it.sourceFile === source }) closeStaged(source)
        }
        // A send that refused its own unchanged items while releasable would refuse every later spill too.
        if (spilled == null || (isReleasable(held) && held.upload.attachments === from)) unspillable += held.upload
        enforce()
    }

    private class Held(
        val owner: RetainedUploadOwner,
        val key: String,
        val upload: RetainedMediaUpload,
    ) {
        val slot: Pair<String, String> get() = owner.conversationKey to key
    }
}
