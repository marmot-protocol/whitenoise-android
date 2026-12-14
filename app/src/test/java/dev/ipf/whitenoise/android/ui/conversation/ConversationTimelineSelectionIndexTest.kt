package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Whole-timeline selection lookups and row content types cost an arrival nothing until they are read (#4944). */
class ConversationTimelineSelectionIndexTest {
    /** A new index reads no row; the first selection read builds each lookup once and later reads reuse it. */
    @Test
    fun anIndexReadsTheTimelineOnlyWhenASelectionReadsIt() {
        val timeline = CountingTimeline(rows(ROW_COUNT))
        val index = ConversationTimelineSelectionIndex(timeline, selectable(timeline.rows))

        assertEquals("making the index must not read a row", 0, timeline.reads)

        index.timelineSelectionById
        val afterFirstBuild = timeline.reads
        assertEquals("one pass over the rows", ROW_COUNT, afterFirstBuild)
        index.timelineSelectionById
        index.selectableTimelineIds
        assertEquals("a built lookup is kept", afterFirstBuild, timeline.reads)
    }

    /** Each lazy lookup equals what the screen built eagerly before #4944. */
    @Test
    fun lookupsMatchTheEagerScreenDerivations() {
        val rows = rows(ROW_COUNT)
        val selectable = selectable(rows) - rows[1].record.messageIdHex
        val blank = ConversationCoreRecords.receivedRow("").copy(presentationId = "blank-row")
        val timeline = rows + blank
        val index = ConversationTimelineSelectionIndex(timeline, selectable)

        val orderedIds = timeline.map { it.presentationId }
        assertEquals(orderedIds, index.orderedTimelineIds)
        assertEquals(orderedIds.toSet(), index.timelineIdSet)
        assertEquals(
            timeline
                .mapNotNull { row -> selectable[row.record.messageIdHex]?.let { row.presentationId to it } }
                .toMap(),
            index.timelineSelectionById,
        )
        assertEquals(setOf(rows[0].presentationId, rows[2].presentationId), index.selectableTimelineIds)
        assertEquals("a blank id is never invalid", setOf(rows[1].record.messageIdHex), index.invalidVisibleMessageIds)
        assertSame(rows[2], index.visibleRowsByMessageId.getValue(rows[2].record.messageIdHex))
    }

    /** A row's type resolves once per row instance, and a replaced instance resolves again. */
    @Test
    fun contentTypesResolveOnlyRowsTheListAsksForAndOnlyOncePerInstance() {
        val resolved = mutableListOf<String>()
        val types =
            ConversationTimelineContentTypes { item ->
                resolved += item.presentationId
                ConversationTimelineContentType.Text
            }
        val rows = rows(ROW_COUNT)

        types.typeOf(rows[0])
        types.typeOf(rows[0])
        types.typeOf(rows[1])
        assertEquals(listOf(rows[0].presentationId, rows[1].presentationId), resolved)

        val edited = rows[0].copy(record = rows[0].record.copy(plaintext = "edited"))
        types.typeOf(edited)
        types.typeOf(edited)
        assertEquals(listOf(rows[0].presentationId, rows[1].presentationId, rows[0].presentationId), resolved)
    }

    /** A pending media row's type also reads its uploads, so it is never kept. */
    @Test
    fun pendingMediaRowsResolveOnEveryRequest() {
        var resolved = 0
        val types =
            ConversationTimelineContentTypes {
                resolved += 1
                ConversationTimelineContentType.MediaSingle
            }
        val row = ConversationCoreRecords.receivedRow("pending")
        val pendingTag = MessageTagFfi(listOf("_media_pending", "scan.png", "image/png"))
        val pending = row.copy(record = row.record.copy(tags = listOf(pendingTag)))

        types.typeOf(pending)
        types.typeOf(pending)

        assertEquals(2, resolved)
    }

    /** Counts row reads, so a test can see whether a pass over the timeline ran. */
    private class CountingTimeline(
        val rows: List<TimelineMessage>,
    ) : AbstractList<TimelineMessage>() {
        var reads = 0
            private set

        override val size: Int
            get() = rows.size

        override fun get(index: Int): TimelineMessage {
            reads += 1
            return rows[index]
        }
    }

    private fun rows(count: Int): List<TimelineMessage> =
        List(count) { index ->
            val order = index.toULong()
            ConversationCoreRecords.receivedRow("m$index", recordedAt = order, timelineOrder = order)
        }

    private fun selectable(rows: List<TimelineMessage>): Map<String, BatchMessageSelection> =
        rows.associate { row ->
            val id = row.record.messageIdHex
            id to testBatchSelection(id, row.record.recordedAt, row.timelineOrder)
        }

    private companion object {
        const val ROW_COUNT = 3
    }
}
