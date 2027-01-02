package dev.ipf.whitenoise.android.state

import java.nio.charset.StandardCharsets
import java.util.UUID

/** Most media and document occurrences one composer operation may hold, across every intake path (#2576). */
internal const val ATTACHMENT_COLLECTION_MAX_ITEMS = 100

/**
 * Most attachments one chunk carries in a single message. MarmotKit publishes no event-size limit, so this
 * keeps every message at the album size the composer has always sent, well inside the event envelope.
 */
internal const val ATTACHMENT_CHUNK_MAX_ITEMS = 10

/** Whether an occurrence came from the visual album or the document shelf; documents travel one per message. */
internal enum class CollectionItemKind {
    MEDIA,
    DOCUMENT,
}

/** Where one occurrence stands in a collection send. Published, cancelled and skipped never change again. */
internal enum class CollectionItemState {
    QUEUED,
    PREPARING,
    UPLOADING,
    PUBLISHED,
    FAILED,
    CANCELLED,
    SKIPPED,
    ;

    /** True once the item can no longer be sent or retried by this operation. */
    val isSettled: Boolean
        get() = this == PUBLISHED || this == CANCELLED || this == SKIPPED
}

/** Where one chunk stands. Accepted means MDK durably owns its message, whether or not relays have it yet. */
internal enum class CollectionChunkState {
    PLANNED,
    PREPARING,
    UPLOADING,
    ACCEPTED,
    FAILED,
    CANCELLED,
    SKIPPED,
    ;

    /** True once nothing in the chunk can be sent again. */
    val isSettled: Boolean
        get() = this == ACCEPTED || this == CANCELLED || this == SKIPPED
}

/**
 * Native draft identity used to settle an attachment independently of newer edits. [fileName] is recorded only for a
 * reply's staged rows, whose restart cleanup then also requires the draft row's file name and MIME type to match.
 */
internal data class CollectionStoredDraft(
    val attachmentId: String,
    val byteCount: Long,
    val mediaType: String,
    val fileBacked: Boolean = true,
    val consumed: Boolean = false,
    val inlineSha256: String? = null,
    val fileName: String? = null,
)

/**
 * Captures the native row this attachment was sent from, independently of any later edit that reuses its ID. An inline
 * row is named by the body the draft holds, not by bytes send preparation cleaned or moved to a file. Call off Main.
 */
internal fun PendingAttachment.captureDraftSource(): CollectionStoredDraft? {
    val file = draftFile ?: nativeDraftFileBody
    val id = file?.attachmentId ?: nativeDraftAttachmentId ?: return null
    val inline = nativeInlineBody()
    return CollectionStoredDraft(
        id,
        inline?.byteCount ?: byteCount,
        mediaType,
        fileBacked = file != null,
        inlineSha256 = inline?.sha256,
    )
}

/**
 * The saved state of the native draft a send's caption was read from, bound to the send token that carried it.
 * The draft's creation and update times name that exact save without putting any of its text on disk, so a restart
 * can clear the caption MDK accepted only while nothing has saved the draft since. For tagged sends,
 * [replyTarget] and [taggedContentDigest] distinguish explicit new reply and text transformations. For a reply,
 * [replyTargetInjected] says staging put [replyTarget] in place of [priorReplyTarget], so a newer save still carrying
 * it gets [priorReplyTarget] back.
 */
internal data class CollectionSentCaption(
    val clientToken: String,
    val draftCreatedAtMs: Long,
    val draftUpdatedAtMs: Long,
    val replyTarget: String? = null,
    val taggedContentDigest: String? = null,
    val replyTargetInjected: Boolean = false,
    val priorReplyTarget: String? = null,
)

/**
 * One staged occurrence: [id] is the composer's stable occurrence id, so duplicate URIs stay distinct. [heldMediaType]
 * is set once [uri] names the operation's own copy of the body, and says what that copy is.
 */
internal data class CollectionItem(
    val id: String,
    val uri: String,
    val kind: CollectionItemKind,
    val state: CollectionItemState = CollectionItemState.QUEUED,
    val storedDraft: CollectionStoredDraft? = null,
    val heldMediaType: String? = null,
) {
    /** The type to read the operation's own copy as, or null while the provider still answers for the pick. */
    val ownedMediaType: String?
        get() = heldMediaType ?: storedDraft?.takeIf { it.fileBacked }?.mediaType

    /** An app-private original or staged body the journal can retain without a native draft row. */
    val holdsPrivateSource: Boolean
        get() =
            ownedMediaType != null ||
                (".fileprovider/" in uri && isOutgoingOriginalName(uri.substringAfterLast('/')))
}

/**
 * One planned message. [id] is derived from the operation and its ordered item ids, so the same plan
 * always yields the same chunk ids. [clientToken] is the MDK send token, recorded before upload starts.
 */
internal data class CollectionChunk(
    val id: String,
    val index: Int,
    val itemIds: List<String>,
    val carriesCaption: Boolean,
    val clientToken: String? = null,
    val state: CollectionChunkState = CollectionChunkState.PLANNED,
)

/** An item's size as the planner sees it; [bytes] is null when the provider would not say. */
internal data class PlannedCollectionItem(
    val id: String,
    val kind: CollectionItemKind,
    val bytes: Long?,
)

/** What the composer offers to a collection operation, before any chunk exists. */
internal data class CollectionPlanLimits(
    val maxChunkBytes: Long = ConversationController.MEDIA_RETAINED_MAX_BYTES,
    val maxItemsPerChunk: Int = ATTACHMENT_CHUNK_MAX_ITEMS,
)

/**
 * Splits ordered items into ordered chunks. Visual items share an album until the next one would pass
 * [CollectionPlanLimits.maxChunkBytes] or [CollectionPlanLimits.maxItemsPerChunk]; a document, an item larger
 * than the byte bound, or one of unknown size travels alone. Only chunk 0 carries the caption. The result
 * depends only on the inputs, so a restored operation replans to identical chunk ids.
 */
internal fun planAttachmentChunks(
    operationId: String,
    items: List<PlannedCollectionItem>,
    limits: CollectionPlanLimits = CollectionPlanLimits(),
    generation: Int = 0,
): List<CollectionChunk> {
    val groups = mutableListOf<List<String>>()
    var album = mutableListOf<String>()
    var albumBytes = 0L
    val flush = {
        if (album.isNotEmpty()) groups += album.toList()
        album = mutableListOf()
        albumBytes = 0L
    }
    items.forEach { item ->
        val bytes = item.bytes
        val travelsAlone = item.kind == CollectionItemKind.DOCUMENT || bytes == null || bytes > limits.maxChunkBytes
        if (travelsAlone) {
            flush()
            groups += listOf(item.id)
        } else {
            if (album.size >= limits.maxItemsPerChunk || albumBytes + bytes > limits.maxChunkBytes) flush()
            album += item.id
            albumBytes += bytes
        }
    }
    flush()
    return groups.mapIndexed { index, ids ->
        CollectionChunk(
            id = collectionChunkId(operationId, generation, ids),
            index = index,
            itemIds = ids,
            carriesCaption = index == 0,
        )
    }
}

/** A name-based UUID over the operation, plan generation and ordered item ids. */
internal fun collectionChunkId(
    operationId: String,
    generation: Int,
    itemIds: List<String>,
): String {
    val seed =
        buildString {
            append(operationId).append('\u0000').append(generation)
            itemIds.forEach { append('\u0000').append(it) }
        }
    return UUID.nameUUIDFromBytes(seed.toByteArray(StandardCharsets.UTF_8)).toString()
}

/** Why a collection is no longer moving forward on its own. */
internal enum class CollectionOperationPhase {
    /** Chunks are being prepared or sent in order; a failed one is set aside and the next goes on. */
    RUNNING,

    /** Every chunk still unsent has failed, so the send waits until they are retried, skipped or cancelled. */
    BLOCKED,

    /** Restored after the process ended; nothing is sent until the user resumes or discards it. */
    PAUSED,

    /** Every chunk is accepted, cancelled or skipped. */
    FINISHED,
}

/** Memory-only caption ownership across a live pause. Never serialize or log the text or draft. */
internal class LiveCollectionCaption(
    val text: String?,
    val draftClear: DraftSendClearToken?,
    /** Text the composer owned before the outgoing caption acquired its agent address. */
    val draftText: String? = null,
) {
    /** Closed-chat albums keep their original admission guard across Resume. */
    var destination: DetachedAlbumDestination? = null

    /** The sender can finish cleanup before a collector sees the accepted operation. */
    @Volatile var accepted: Boolean = false
        private set

    /** Called by the registry while committing the transition, never by a speculative plan. */
    fun recordAcceptance() {
        accepted = true
    }
}

/**
 * One user-initiated send of up to [ATTACHMENT_COLLECTION_MAX_ITEMS] occurrences into one conversation.
 * Only metadata goes to the journal. [liveCaption] survives upload eviction in this process alone.
 * [unrecoverableItemIds] lists items a restored operation can no longer read and so will not send. [sentEarly] says
 * Send took photos the composer had not prepared, so only this operation can still send them.
 */
internal data class AttachmentCollectionOperation(
    val id: String,
    val accountRef: String,
    val groupIdHex: String,
    val items: List<CollectionItem>,
    val chunks: List<CollectionChunk>,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val paused: Boolean = false,
    val unrecoverableItemIds: Set<String> = emptySet(),
    val cancelRequested: Boolean = false,
    val cleanupOnly: Boolean = false,
    val sentCaption: CollectionSentCaption? = null,
    val sentEarly: Boolean = false,
    /** Group-agent npubs addressed by this collection so follow-up chunks keep reaching them without caption prose. */
    val followUpAgentMentions: List<String> = emptyList(),
    /** In-memory only. Restore must leave this ID alone while the journal admits it. */
    val admitting: Boolean = false,
    val liveCaption: LiveCollectionCaption? = null,
    /** Identifies the native save of an unsent caption without storing its text or asserting MDK acceptance. */
    val draftCaptionProof: String? = null,
) {
    /** Mention prefix carried by follow-up chunks (and resumed runs without prose), or null when unaddressed. */
    val followUpCaption: String?
        get() =
            followUpAgentMentions
                .mapNotNull { it.trim().removePrefix("@").takeIf(String::isNotEmpty) }
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.joinToString(" ") { "@$it" }

    /** The timeline row identity of [chunk], keyed on its plan position so a replan keeps the row. */
    fun presentationId(chunk: CollectionChunk): String = "collection:$id:${chunk.index}"

    /** Every item the operation started with; it never shrinks, so progress cannot run backwards. */
    val total: Int
        get() = items.size

    /** Items whose message MDK has accepted. */
    val published: Int
        get() = items.count { it.state == CollectionItemState.PUBLISHED }

    /** Items that will not change again, the numerator of the progress bar. */
    val settled: Int
        get() = items.count { it.state.isSettled }

    /**
     * The chunk to send now: the one already being prepared or uploaded, else the first still planned. Chunks go one
     * at a time in plan order, a failed one never holds those behind it (#6519), and one queued again for Retry
     * waits for the chunk in flight.
     */
    val nextChunk: CollectionChunk?
        get() {
            val inFlight = setOf(CollectionChunkState.PREPARING, CollectionChunkState.UPLOADING)
            return chunks.firstOrNull { it.state in inFlight }
                ?: chunks.firstOrNull { it.state == CollectionChunkState.PLANNED }
        }

    /** The unsettled chunk whose queued message carries [token], wherever it stands in the queue. */
    fun unsentChunk(token: String): CollectionChunk? {
        val unsent = chunks.filterNot { it.state.isSettled }
        return unsent.firstOrNull { it.clientToken == token }
    }

    /** The chunks set aside after a failure, which wait for Retry, Skip or Cancel while the others go on. */
    val failedChunks: List<CollectionChunk>
        get() = chunks.filter { it.state == CollectionChunkState.FAILED }

    /** Items a failed chunk still holds, the count a summary names as failed. */
    val failed: Int
        get() {
            val held = failedChunks.flatMapTo(hashSetOf()) { it.itemIds }
            return items.count { it.id in held && !it.state.isSettled }
        }

    /** The chunk whose row carries the send's Details: the one being sent, else the first failed one. */
    val controlChunk: CollectionChunk?
        get() = nextChunk ?: failedChunks.firstOrNull()

    /** Nothing is left to send, retry, skip or cancel. */
    val isFinished: Boolean
        get() = chunks.all { it.state.isSettled }

    /** Only accepted originals may be removed. Several shelf occurrences can share one native ID. */
    val pendingDraftFiles: List<CollectionStoredDraft>
        get() =
            items
                .filter { it.storedDraft != null }
                .groupBy { it.storedDraft?.attachmentId }
                .values
                .mapNotNull { picks ->
                    picks.first().storedDraft?.takeIf {
                        !it.consumed && picks.all { pick -> pick.state == CollectionItemState.PUBLISHED }
                    }
                }

    /** The captured caption once MDK accepted the chunk that carried it, until its native draft is cleaned. */
    val pendingSentCaption: CollectionSentCaption?
        get() =
            sentCaption?.takeIf { caption ->
                chunks.any { it.clientToken == caption.clientToken && it.state == CollectionChunkState.ACCEPTED }
            }

    /** Some accepted originals, or the accepted caption, have not yet been removed from their native draft. */
    val needsStoredDraftCleanup: Boolean
        get() = pendingDraftFiles.isNotEmpty() || pendingSentCaption != null

    /** A chunk MDK might still own must remain probeable while it can account for a native draft attachment. */
    private val hasUnresolvedDraftToken: Boolean
        get() {
            val drafts = items.filter { !it.state.isSettled && it.storedDraft?.consumed == false }
            return chunks.any { chunk ->
                !chunk.state.isSettled && chunk.clientToken != null && drafts.any { it.id in chunk.itemIds }
            }
        }

    /** The token a captured caption is bound to is still one MDK might own. */
    private val hasUnresolvedCaptionToken: Boolean
        get() {
            val token = sentCaption?.clientToken ?: return false
            return chunks.any { it.clientToken == token && !it.state.isSettled }
        }

    /** Accepted IDs and unresolved tokens can still establish ownership after process death. */
    val mayNeedStoredDraftCleanup: Boolean
        get() = needsStoredDraftCleanup || hasUnresolvedDraftToken || hasUnresolvedCaptionToken

    /** A paused native token must resolve before its stored draft can safely regain ownership. */
    val canDiscard: Boolean
        get() = !paused || !hasUnresolvedDraftToken

    /** Keeps unfinished photos that the composer could not save until the person resumes or discards them. */
    val outlivesExpiry: Boolean
        get() =
            phase != CollectionOperationPhase.FINISHED &&
                items.any {
                    val privateSource = !it.state.isSettled && it.storedDraft == null && it.holdsPrivateSource
                    it.uri.isNotEmpty() && (sentEarly || privateSource)
                }

    /** The operation's coarse state for presentation and the runner. */
    val phase: CollectionOperationPhase
        get() =
            when {
                isFinished -> CollectionOperationPhase.FINISHED
                paused -> CollectionOperationPhase.PAUSED
                nextChunk == null -> CollectionOperationPhase.BLOCKED
                else -> CollectionOperationPhase.RUNNING
            }
}

/**
 * Stable occurrence ids for the document shelf, which holds plain URIs: the nth copy of a URI always gets
 * the same id, so a document keeps its identity across reorder, removal of other items and restoration.
 */
internal fun collectionDocumentIds(uris: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return uris.map { uri ->
        val ordinal = (seen[uri] ?: 0) + 1
        seen[uri] = ordinal
        "doc-" + UUID.nameUUIDFromBytes("$uri\u0000$ordinal".toByteArray(StandardCharsets.UTF_8))
    }
}
