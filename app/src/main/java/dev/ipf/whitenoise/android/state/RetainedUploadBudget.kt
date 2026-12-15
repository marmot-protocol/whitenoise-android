package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.whitenoise.android.BuildConfig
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

/**
 * Ceiling on the private files spills keep on disk: four process caps. Repeated failures cannot stack snapshots
 * without limit; past it, an overflowing send is evicted as the per-conversation cap did before.
 */
internal const val RETAINED_UPLOADS_SPILLED_MAX_BYTES: Long = 4L * RETAINED_UPLOADS_PROCESS_MAX_BYTES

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
 * queued or running job owns; without a [spiller], uploads over a cap are evicted as before. [spilledMaxBytes]
 * bounds the files spills keep, and [checksMainThread] trips when the budget runs off Main.
 */
internal class RetainedUploadLimits(
    val processMaxBytes: Long = RETAINED_UPLOADS_PROCESS_MAX_BYTES,
    val conversationMaxBytes: Long = ConversationController.MEDIA_RETAINED_MAX_BYTES,
    val isInFlight: (conversationKey: String, uploadKey: String) -> Boolean = { _, _ -> false },
    val spiller: RetainedUploadSpiller? = null,
    val spilledMaxBytes: Long = RETAINED_UPLOADS_SPILLED_MAX_BYTES,
    val checksMainThread: Boolean = false,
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
 * staged files so their Retry still has every byte. A send that cannot move, whose move failed, or whose files
 * would take spilled snapshots past their disk ceiling is evicted, as the per-conversation cap did before, which
 * also ends any intake resources it holds. An upload a job owns and a
 * send MDK has accepted are never touched. [owners] lists conversations least recently used first. Main only.
 */
internal class RetainedUploadBudget(
    private val limits: RetainedUploadLimits,
    private val closeStaged: (StagedUploadSource) -> Unit,
    private val owners: () -> List<RetainedUploadOwner>,
) {
    // Sends whose bytes are being written out count as released, so one overflow starts one spill per send.
    private val spilling = mutableSetOf<RetainedMediaUpload>()
    private val unspillable = Collections.newSetFromMap(WeakHashMap<RetainedMediaUpload, Boolean>())

    // Snapshots this budget wrote; a send that leaves the queues closes its own, so only live ones are counted.
    private val spilledSources = Collections.newSetFromMap(WeakHashMap<StagedUploadSource, Boolean>())

    // Disk the files of further spills may still take in the current pass.
    private var spillRoom = 0L
    private var enforcing = false
    private var rerun = false

    /** Brings every cap back within bounds; [added], a (conversation, upload) slot just queued, is left alone. */
    fun enforce(added: Pair<String, String>? = null) {
        assertMainThread(limits.checksMainThread) { "RetainedUploadBudget.enforce" }
        if (enforcing) {
            rerun = true
            return
        }
        enforcing = true
        try {
            do {
                rerun = false
                val all = owners()
                spillRoom = limits.spilledMaxBytes - spilledBytes(all)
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
        // Every send that can spill goes before any send is evicted; each group keeps its LRU order. Spilling keeps
        // a send's intake hold; a send that cannot spill, such as a captured reply, is evicted as before.
        val (toSpill, toEvict) = releasable.partition { isSpillable(it.upload) }
        for (candidate in toSpill + toEvict) {
            if (excess <= 0L) break
            val bytes = candidate.upload.inMemoryByteCount
            excess -= bytes
            // A spill that would take the snapshots past their disk ceiling evicts the send instead.
            if (candidate in toSpill && bytes <= spillRoom) {
                spillRoom -= bytes
                startSpill(candidate)
            } else {
                candidate.owner.uploads.remove(candidate.key)
            }
        }
    }

    /** Disk held by snapshots this budget wrote that a retained send still uses, plus spills still writing. */
    private fun spilledBytes(owners: List<RetainedUploadOwner>): Long =
        spilling.sumOf { it.inMemoryByteCount } +
            owners.sumOf { owner ->
                owner.uploads.entriesSnapshot().sumOf { (_, upload) ->
                    upload.attachments.sumOf { it.sourceFile?.takeIf(spilledSources::contains)?.byteCount ?: 0L }
                }
            }

    /**
     * Whether nothing else uses this send's bytes right now: no upload job and no MDK acceptance. An intake hold
     * does not count: it only waits for the send to settle.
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
        if (adopted) {
            spilled.orEmpty().mapNotNull { it.sourceFile }.filterTo(spilledSources) { source ->
                from.none { it.sourceFile === source }
            }
            return
        }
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

/**
 * Tripwire for mutable Compose / LRU state that must only be touched on Main.
 * Release call sites inline [BuildConfig.DEBUG] as false and return before
 * touching the Looper or evaluating the optional [context].
 */
internal inline fun assertMainThread(
    checkingEnabled: Boolean = BuildConfig.DEBUG,
    context: () -> String = { "" },
) {
    if (!checkingEnabled) return
    val currentThread = Thread.currentThread()
    if (Looper.getMainLooper().thread !== currentThread) {
        val detail = context().takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""
        throw IllegalStateException("Expected main thread but was ${currentThread.name}$detail")
    }
}
