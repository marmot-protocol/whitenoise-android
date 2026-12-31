package dev.ipf.whitenoise.android.state

/**
 * A caption about to change chunks: [from] carried it and failed or waits to be retried, [to] is about to be sent
 * for the first time and takes it.
 */
internal data class CaptionHandover(
    val from: CollectionChunk,
    val to: CollectionChunk,
)

/**
 * The handover owed before the next chunk is sent. Until the caption is sent it goes with whichever chunk is sent
 * next, so a file MDK accepts always means the caption was accepted with it or before it. A restart no longer knows
 * the caption, and this way it never has one left to send (#6519). Null when the next chunk already has its message
 * or carries the caption itself, and when the caption is sent or gone.
 */
internal val AttachmentCollectionOperation.captionHandover: CaptionHandover?
    get() {
        val next = nextChunk?.takeIf { it.clientToken == null }
        val carrier = chunks.firstOrNull { it.carriesCaption }?.takeUnless { it.state.isSettled }
        return if (next == null || carrier == null || carrier.id == next.id) null else CaptionHandover(carrier, next)
    }

/**
 * Applies [handover]: the taking chunk carries the caption, and the giving chunk loses it together with its token, so
 * its next attempt is a fresh message without the caption. The caller withdraws the message it had queued.
 */
internal fun AttachmentCollectionOperation.withCaptionHandedOver(
    handover: CaptionHandover,
    nowMs: Long,
): AttachmentCollectionOperation =
    copy(
        chunks =
            chunks.map { chunk ->
                when (chunk.id) {
                    handover.to.id -> chunk.copy(carriesCaption = true)
                    handover.from.id ->
                        chunk.copy(
                            carriesCaption = false,
                            clientToken = null,
                            admissionUnresolved = false,
                        )
                    else -> chunk
                }
            },
        updatedAtMs = nowMs,
    )

/**
 * Starts preparing [chunkId], again when an earlier preparation was given up, or returns null when the send no longer
 * stands as the runner read it: another chunk is next, this one already has its message, or the send is paused or
 * cancelled. The runner sends a chunk only from the plan this returns, so what it sends is what the journal says,
 * caption included.
 */
internal fun AttachmentCollectionOperation.withPreparationClaimed(
    chunkId: String,
    nowMs: Long,
): AttachmentCollectionOperation? {
    val unqueued = setOf(CollectionChunkState.PLANNED, CollectionChunkState.PREPARING)
    val next = nextChunk?.takeIf { it.id == chunkId && it.state in unqueued }
    val claimable = next != null && next.clientToken == null && !paused && !cancelRequested
    val preparing = CollectionChunkState.PREPARING to CollectionItemState.PREPARING
    return if (claimable) withChunkState(chunkId, preparing.first, preparing.second, nowMs) else null
}
