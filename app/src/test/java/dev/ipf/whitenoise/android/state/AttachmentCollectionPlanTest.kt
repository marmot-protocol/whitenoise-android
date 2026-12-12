package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.CollectionChunkState.ACCEPTED
import dev.ipf.whitenoise.android.state.CollectionChunkState.CANCELLED
import dev.ipf.whitenoise.android.state.CollectionChunkState.FAILED
import dev.ipf.whitenoise.android.state.CollectionChunkState.SKIPPED
import dev.ipf.whitenoise.android.state.CollectionChunkState.UPLOADING
import dev.ipf.whitenoise.android.state.CollectionItemKind.DOCUMENT
import dev.ipf.whitenoise.android.state.CollectionItemKind.MEDIA
import dev.ipf.whitenoise.android.state.CollectionItemState.PUBLISHED
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.withTokenStatuses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure coverage for the collection chunk planner and operation state transitions (#2576). */
class AttachmentCollectionPlanTest {
    private val mib = 1024L * 1024L

    private fun media(
        count: Int,
        bytes: Long?,
        prefix: String = "m",
    ) = List(count) { PlannedCollectionItem("$prefix$it", MEDIA, bytes) }

    private fun operation() = miscCollectionOperation(itemPrefix = "d", uriFor = { _, i -> "content://doc/${i.id}" })

    private fun mediaOperation(
        count: Int,
        limits: CollectionPlanLimits = CollectionPlanLimits(),
        paused: Boolean = false,
    ): AttachmentCollectionOperation {
        val planned = media(count, 10L)
        return AttachmentCollectionOperation(
            id = "op",
            accountRef = "a",
            groupIdHex = "g",
            items = planned.map { CollectionItem(it.id, "content://m/${it.id}", it.kind) },
            chunks = planAttachmentChunks("op", planned, limits),
            createdAtMs = 0L,
            updatedAtMs = 0L,
            paused = paused,
        )
    }

    @Test
    fun hundredSmallItemsSplitIntoOrderedAlbumsOfTen() {
        val chunks = planAttachmentChunks("op", media(100, 1_000L))
        assertEquals(10, chunks.size)
        assertEquals(List(100) { "m$it" }, chunks.flatMap { it.itemIds })
        assertTrue(chunks.all { it.itemIds.size == ATTACHMENT_CHUNK_MAX_ITEMS })
        assertEquals(listOf(true) + List(9) { false }, chunks.map { it.carriesCaption })
        assertEquals((0 until 10).toList(), chunks.map { it.index })
    }

    @Test
    fun albumsStopAtTheRetainedPlaintextCeiling() {
        assertEquals(listOf(8, 4), planAttachmentChunks("op", media(12, 4 * mib)).map { it.itemIds.size })
        assertEquals(listOf(5, 1), planAttachmentChunks("op", media(6, 6 * mib)).map { it.itemIds.size })
    }

    @Test
    fun documentsOversizedAndUnknownItemsTravelAlone() {
        val items =
            listOf(
                PlannedCollectionItem("a", MEDIA, 10L),
                PlannedCollectionItem("b", MEDIA, 40 * mib),
                PlannedCollectionItem("c", MEDIA, 10L),
                PlannedCollectionItem("d", MEDIA, null),
                PlannedCollectionItem("e", MEDIA, 10L),
                PlannedCollectionItem("f", DOCUMENT, 10L),
                PlannedCollectionItem("g", DOCUMENT, 10L),
            )
        assertEquals(
            listOf("a", "b", "c", "d", "e", "f", "g").map(::listOf),
            planAttachmentChunks("op", items).map { it.itemIds },
        )
    }

    @Test
    fun chunkIdsAreDeterministicFromOrderedItemIds() {
        val first = planAttachmentChunks("op", media(25, 10L))
        val again = planAttachmentChunks("op", media(25, 10L))
        assertEquals(first.map { it.id }, again.map { it.id })
        assertNotEquals(first.map { it.id }, planAttachmentChunks("other", media(25, 10L)).map { it.id })
        assertNotEquals(first.first().id, planAttachmentChunks("op", media(25, 10L).reversed()).first().id)
        assertEquals(first.size, first.map { it.id }.toSet().size)
    }

    @Test
    fun repeatedDocumentUrisGetDistinctStableIds() {
        val ids = collectionDocumentIds(listOf("content://a", "content://b", "content://a"))
        assertEquals(3, ids.toSet().size)
        assertEquals(ids, collectionDocumentIds(listOf("content://a", "content://b", "content://a")))
        assertEquals(ids[0], collectionDocumentIds(listOf("content://a"))[0])
    }

    @Test
    fun progressIsMonotonicAndPublishedIsAbsorbing() {
        var operation = operation()
        val first = operation.chunks[0].id
        operation = operation.withChunkState(first, ACCEPTED, PUBLISHED, 1L)
        val settled = operation.settled
        operation = operation.withChunkState(first, FAILED, CollectionItemState.FAILED, 2L)
        assertEquals(PUBLISHED, operation.items[0].state)
        assertEquals(settled, operation.settled)
        assertEquals(3, operation.total)
    }

    @Test
    fun failedChunkBlocksUntilSkipped() {
        var operation = operation()
        val second = operation.chunks[1]
        operation =
            operation
                .withChunkState(operation.chunks[0].id, ACCEPTED, PUBLISHED, 1L)
                .withChunkState(second.id, FAILED, CollectionItemState.FAILED, 2L)
        assertEquals(CollectionOperationPhase.BLOCKED, operation.phase)
        operation = operation.skipItems(second.itemIds.toSet(), 3L)
        assertEquals(CollectionOperationPhase.RUNNING, operation.phase)
        assertEquals(operation.chunks[2].id, operation.nextChunk?.id)
    }

    @Test
    fun lateAcceptanceAfterCancelReconcilesAsSent() {
        var operation = operation()
        val first = operation.chunks[0].id
        operation =
            operation
                .withChunkState(first, UPLOADING, CollectionItemState.UPLOADING, 1L)
                .cancelUnaccepted(2L)
        assertEquals(UPLOADING, operation.chunks[0].state)
        assertEquals(CANCELLED, operation.chunks[2].state)
        operation =
            operation
                .withChunkState(first, CANCELLED, CollectionItemState.CANCELLED, 3L)
                .withChunkState(first, ACCEPTED, PUBLISHED, 4L)
        assertEquals(PUBLISHED, operation.items[0].state)
        assertEquals(CollectionOperationPhase.FINISHED, operation.phase)
    }

    @Test
    fun resumeReplansOnlyChunksThatLostItems() {
        val base = mediaOperation(4, CollectionPlanLimits(maxItemsPerChunk = 2), paused = true)
        val tokened = base.withChunkToken(base.chunks[0].id, "t0", 1L)
        val resumed = tokened.resumedWithout(setOf("m3"), generation = 1, nowMs = 2L)
        assertFalse(resumed.paused)
        assertEquals(tokened.chunks[0].id, resumed.chunks[0].id)
        assertEquals("t0", resumed.chunks[0].clientToken)
        assertNotEquals(tokened.chunks[1].id, resumed.chunks[1].id)
        assertEquals(listOf("m2"), resumed.chunks[1].itemIds)
        assertEquals(CollectionItemState.SKIPPED, resumed.items.single { it.id == "m3" }.state)
        assertTrue(resumed.chunks[0].carriesCaption)
    }

    @Test
    fun skippedCaptionChunkHandsTheCaptionOn() {
        val operation = operation()
        val first = operation.chunks[0]
        val skipped = operation.skipItems(first.itemIds.toSet(), 1L)
        assertEquals(SKIPPED, skipped.chunks[0].state)
        assertEquals(listOf(false, true, false), skipped.chunks.map { it.carriesCaption })
        val accepted = operation.withChunkState(first.id, ACCEPTED, PUBLISHED, 1L)
        assertEquals(
            listOf(true, false, false),
            accepted.skipItems(operation.chunks[1].itemIds.toSet(), 2L).chunks.map { it.carriesCaption },
        )
    }

    @Test
    fun tokenStatusesApplyOnlyToChunksStillHoldingTheProbedToken() {
        val base = operation()
        val probed = base.withChunkToken(base.chunks[0].id, "t0", 1L).withChunkToken(base.chunks[1].id, "t1", 1L)
        val changed = probed.replanned(probed.chunks[1].id, 2L)
        val statuses = mapOf("t0" to CollectionTokenStatus.ACCEPTED, "t1" to CollectionTokenStatus.ACCEPTED)
        val applied = changed.withTokenStatuses(statuses, 3L)
        assertEquals(ACCEPTED, applied.chunks[0].state)
        assertEquals(changed.chunks[1], applied.chunks[1])
    }

    @Test
    fun acceptanceLeavesSkippedItemsSkipped() {
        val base = mediaOperation(3)
        val accepted =
            base.skipItems(setOf("m1"), 1L).withChunkState(base.chunks.single().id, ACCEPTED, PUBLISHED, 2L)
        assertEquals(listOf(PUBLISHED, CollectionItemState.SKIPPED, PUBLISHED), accepted.items.map { it.state })
        assertEquals(2, accepted.published)
    }
}
