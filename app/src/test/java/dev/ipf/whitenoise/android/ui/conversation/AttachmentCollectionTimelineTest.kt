package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.initialConversationTimeline
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.resumedWithout
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.withChunkState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentCollectionTimelineTest {
    /** Paging reuses pending row counts until an operation, the rendered rows, or the active owner changes. */
    @Test
    fun pagingCountsFollowCollectionHandoffsAndOwnerChanges() {
        val operation = operation()
        val registered = MutableStateFlow(mapOf(operation.id to operation))
        val pagingRows = ConversationPagingRows(registered)
        val initial = CountingPagingTimeline(listOf(message("ordinary", "ordinary", MessageStatus.Sent)))
        val queued = pagingRows.read(initial, false, operation.accountRef, operation.groupIdHex)
        assertEquals(2, queued.pendingAttachmentCount)
        val initialRowReads = initial.rowsRead
        assertTrue(initialRowReads > 0)
        repeat(120) {
            val current = pagingRows.read(initial, false, operation.accountRef, operation.groupIdHex)
            assertEquals(2, current.pendingAttachmentCount)
        }
        assertEquals(initialRowReads, initial.rowsRead)

        val bridgeKey = operation.presentationId(operation.chunks.first())
        val confirmed = listOf(message("confirmed", bridgeKey, MessageStatus.Sent))
        val handedOff = pagingRows.read(confirmed, false, operation.accountRef, operation.groupIdHex)
        assertEquals(1, handedOff.pendingAttachmentCount)

        val finished =
            operation.chunks.fold(operation) { current, chunk ->
                current.withChunkState(chunk.id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, 1L)
            }
        registered.value = mapOf(operation.id to finished)
        val completed = pagingRows.read(confirmed, false, operation.accountRef, operation.groupIdHex)
        assertEquals(0, completed.pendingAttachmentCount)
        registered.value = mapOf(operation.id to operation)
        val active = pagingRows.read(confirmed, false, operation.accountRef, operation.groupIdHex)
        assertEquals(1, active.pendingAttachmentCount)
        assertEquals(0, pagingRows.read(confirmed, false, null, operation.groupIdHex).pendingAttachmentCount)
    }

    /** The whole plan shows at once, with the album grouped. */
    @Test
    fun showsTheEntireOrderedPlanAndGroupsTheAlbumBeforeSeeding() {
        val operation = operation()
        val projection = collectionTimeline(listOf(operation), emptyList())
        assertEquals(
            listOf(listOf("photo-a", "photo-b"), listOf("file")),
            projection.pendingRows.map { it.chunk.itemIds },
        )
        assertEquals(emptyMap<String, AttachmentCollectionOperation>(), projection.controlsByRow)
        val trailing =
            conversationTimelineTrailingRowCount(
                hasBottomError = true,
                pendingAttachmentCount = projection.pendingRows.size,
            )
        assertEquals(3, conversationTimelineListIndex(0, 1, trailing))
        assertEquals(0, conversationTimelineTailListIndex(1, trailing, hasPendingAttachments = true))
    }

    /** A confirmed bridge replaces its queued row without shifting the cached photo's list index. */
    @Test
    fun keepsTheCachedPhotoIndexWhenAQueuedRowBecomesAConfirmedBridge() {
        val operation = operation()
        val seed =
            initialConversationTimeline(
                preview =
                    StateRecords.chatListPreview(
                        messageIdHex = "22".repeat(32),
                        sender = "33".repeat(32),
                        attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                        attachmentCount = 1u,
                    ),
                groupIdHex = "11".repeat(16),
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
                cachedThumbnailDimensions = { _, _ -> 640 to 480 },
            ).single()
        assertEquals("640x480", seed.seedVisualMedia.single().dim)
        val beforeHandoff = collectionTimeline(listOf(operation), listOf(seed))
        val initialTrailing =
            conversationTimelineTrailingRowCount(false, pendingAttachmentCount = beforeHandoff.pendingRows.size)
        assertEquals(2, beforeHandoff.pendingRows.size)
        assertEquals(0, conversationTimelineTailListIndex(1, initialTrailing, hasPendingAttachments = true))

        val bridge = message("confirmed-photo", beforeHandoff.pendingRows.first().key, MessageStatus.Sent)
        val confirmedPhoto = seed.copy(isInitialSeed = false, seedVisualMedia = emptyList())
        val afterHandoff = collectionTimeline(listOf(operation), listOf(confirmedPhoto, bridge))
        val finalTrailing =
            conversationTimelineTrailingRowCount(false, pendingAttachmentCount = afterHandoff.pendingRows.size)
        assertEquals(beforeHandoff.pendingRows.last().key, afterHandoff.pendingRows.single().key)
        assertEquals(operation, afterHandoff.controlsByRow[bridge.presentationId])
        assertEquals(0, conversationTimelineTailListIndex(2, finalTrailing, hasPendingAttachments = true))
        assertEquals(
            conversationTimelineListIndex(0, 1, initialTrailing),
            conversationTimelineListIndex(0, 2, finalTrailing),
        )
    }

    /** A failed message row is set aside, so the send's controls move on to the file that is going next. */
    @Test
    fun aFailedRowMatchedByItsTokenLeavesTheControlsWithTheNextFile() {
        val operation = operation()
        val first = operation.chunks.first().copy(clientToken = "active-token", state = CollectionChunkState.FAILED)
        val failed = operation.copy(chunks = listOf(first, operation.chunks.last()))
        val existing = message("active-token", "existing-row", MessageStatus.Failed)
        val projection = collectionTimeline(listOf(failed), listOf(existing))
        assertEquals(listOf(failed.chunks.last()), projection.pendingRows.map { it.chunk })
        assertEquals(listOf(true), projection.pendingRows.map { it.showsDetails })
        assertEquals(emptyMap<String, AttachmentCollectionOperation>(), projection.controlsByRow)
    }

    /** Once only failed files are left, one summary row closes the send under all of its messages. */
    @Test
    fun aSendWithOnlyFailuresLeftEndsInOneSummaryRow() {
        val operation = operation()
        val first = operation.chunks.first().copy(clientToken = "active-token", state = CollectionChunkState.FAILED)
        val ended =
            operation
                .copy(chunks = listOf(first, operation.chunks.last()))
                .withChunkState(operation.chunks.last().id, CollectionChunkState.FAILED, CollectionItemState.FAILED, 1L)
        val existing = message("active-token", "existing-row", MessageStatus.Failed)
        val rows = collectionTimeline(listOf(ended), listOf(existing)).pendingRows
        assertEquals(listOf(false, true), rows.map { it.isSummary })
        assertEquals(listOf(false, false), rows.map { it.showsDetails })
        assertEquals("collection:selection:summary", rows.last().key)
        assertEquals(2, rows.map { it.key }.toSet().size)
        val sending = operation.withChunkState(first.id, CollectionChunkState.FAILED, CollectionItemState.FAILED, 1L)
        val stillSending = collectionTimeline(listOf(sending), emptyList()).pendingRows
        assertEquals(listOf(false, false), stillSending.map { it.isSummary })
    }

    /** Optimistic and confirmed rows replace the same placeholder. */
    @Test
    fun optimisticAndConfirmedRowsReplaceTheSamePlaceholder() {
        val operation = operation()
        val first = operation.chunks.first()
        val key = operation.presentationId(first)
        val optimistic = message("temporary-token", key, MessageStatus.Pending)
        val confirmed = message("confirmed-id", key, MessageStatus.Sent)
        for (row in listOf(optimistic, confirmed)) {
            val projection = collectionTimeline(listOf(operation), listOf(row))
            assertEquals(listOf(operation.chunks.last()), projection.pendingRows.map { it.chunk })
            assertEquals(operation, projection.controlsByRow[key])
        }
        val accepted =
            operation.withChunkState(first.id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, 1L)
        val projection = collectionTimeline(listOf(accepted), listOf(confirmed))
        assertEquals(listOf(accepted.chunks.last()), projection.pendingRows.map { it.chunk })
        assertEquals(emptyMap<String, AttachmentCollectionOperation>(), projection.controlsByRow)
    }

    /** Dropping a later album item keeps the row key. */
    @Test
    fun replanAfterLosingOneAlbumItemPreservesTheOutgoingRowKey() {
        val operation = operation()
        val first = operation.chunks.first()
        val retry = operation.resumedWithout(setOf("photo-b"), generation = 1, nowMs = 2L)
        val oldKeys = collectionTimeline(listOf(operation), emptyList()).pendingRows.map { it.key }
        val retryKeys = collectionTimeline(listOf(retry), emptyList()).pendingRows.map { it.key }
        assertNotEquals(first.id, retry.chunks.first().id)
        assertEquals(oldKeys, retryKeys)
    }

    /** Dropping the first album item keeps the row key. */
    @Test
    fun replanAfterLosingTheFirstAlbumItemPreservesTheOutgoingRowKey() {
        val operation = operation()
        val retry = operation.resumedWithout(setOf("photo-a"), generation = 1, nowMs = 2L)
        val oldKeys = collectionTimeline(listOf(operation), emptyList()).pendingRows.map { it.key }
        val retryKeys = collectionTimeline(listOf(retry), emptyList()).pendingRows.map { it.key }
        assertEquals(oldKeys, retryKeys)
    }

    /** A three-item operation: two photos and one document. */
    private fun operation(): AttachmentCollectionOperation {
        val items =
            listOf(
                PlannedCollectionItem("photo-a", CollectionItemKind.MEDIA, 1024L),
                PlannedCollectionItem("photo-b", CollectionItemKind.MEDIA, 1024L),
                PlannedCollectionItem("file", CollectionItemKind.DOCUMENT, 1024L),
            )
        return AttachmentCollectionOperation(
            id = "selection",
            accountRef = "account",
            groupIdHex = "group",
            items = items.map { CollectionItem(it.id, "content://fixture/${it.id}", it.kind) },
            chunks = planAttachmentChunks("selection", items),
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
    }

    /** A timeline row with the given presentation identity. */
    private fun message(
        id: String,
        presentationId: String,
        status: MessageStatus,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record = timelineAppMessage(id),
            status = status,
            presentationId = presentationId,
        )
}
