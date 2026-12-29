package dev.ipf.whitenoise.android.state

/**
 * The chunk that takes over a caption left on a skipped chunk: the first one still unsent and not in flight. It may
 * have queued its message without the caption, so [withCaptionRehomed] has it build a fresh one. Null when the
 * caption has an unsent chunk or nothing is left to carry it, which leaves the caption in the composer draft.
 */
internal val AttachmentCollectionOperation.strandedCaptionHeir: CollectionChunk?
    get() {
        val stranded = chunks.firstOrNull { it.carriesCaption }?.state == CollectionChunkState.SKIPPED
        val waiting = setOf(CollectionChunkState.PLANNED, CollectionChunkState.FAILED)
        return chunks.firstOrNull { it.state in waiting }.takeIf { stranded }
    }

/**
 * Moves a stranded caption onto [heirId] and clears that chunk's token, so its next attempt is a fresh message that
 * carries the caption. The caller withdraws the message the chunk had queued without it.
 */
internal fun AttachmentCollectionOperation.withCaptionRehomed(
    heirId: String,
    nowMs: Long,
): AttachmentCollectionOperation =
    copy(
        chunks =
            chunks.map { chunk ->
                when {
                    chunk.id == heirId -> chunk.copy(carriesCaption = true, clientToken = null)
                    chunk.carriesCaption -> chunk.copy(carriesCaption = false)
                    else -> chunk
                }
            },
        updatedAtMs = nowMs,
    )
