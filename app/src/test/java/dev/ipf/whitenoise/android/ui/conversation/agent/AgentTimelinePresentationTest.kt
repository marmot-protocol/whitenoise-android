package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AgentTimelinePresentation
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTimelinePresentationTest {
    private val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
    private val agentRows = rows.filter { it.projected?.agentItem != null }
    private val plain = rows.first { it.projected?.agentItem == null }

    /** Clears the decoder observer before another test can use it. */
    @After
    fun removeDecodeObserver() {
        AgentItemReader.onDecodeForTest = null
    }

    /** A point lookup never subscribes its reader to other agent rows, while window observers stay live. */
    @Test
    fun itemLookupDoesNotObserveTheTimeline() {
        val loaded = agentRows.first()
        val outside = agentRows.last()
        val window = mutableStateOf(listOf(loaded))
        val presentation = AgentTimelinePresentation { window.value }
        val observed = mutableListOf<Any>()

        Snapshot.observe(readObserver = { observed += it }) {
            assertEquals(loaded.record.messageIdHex, presentation.itemFor(loaded)?.rowId)
            assertEquals(outside.record.messageIdHex, presentation.itemFor(outside)?.rowId)
        }
        assertTrue(observed.isEmpty())
        Snapshot.observe(readObserver = { observed += it }) {
            assertEquals(
                loaded.record.messageIdHex,
                presentation.rows
                    .single()
                    .item
                    ?.rowId,
            )
        }
        assertTrue(observed.isNotEmpty())
    }

    /** A matching version with different presentation fields cannot take the pending native turn. */
    @Test
    fun nativeTurnHandoffRequiresAnExactInputAndEndsWithTheLoadedRow() {
        val turn = agentRows.single { it.projected?.agentItem?.itemType == "turn" }
        val window = mutableStateOf(emptyList<TimelineMessage>())
        val presentation = AgentTimelinePresentation { window.value }
        val native = presentation.latestTurnItemFor(requireNotNull(turn.projected))
        val different = turn.copy(record = turn.record.copy(plaintext = "Different presentation"))

        window.value = listOf(different)
        assertEquals(
            "Different presentation",
            presentation.rows
                .single()
                .item
                ?.text,
        )
        assertNotSame(native, presentation.rows.single().item)
        assertSame(native, presentation.itemFor(turn))

        window.value = listOf(turn)
        assertSame(native, presentation.rows.single().item)
        window.value = emptyList()
        assertTrue(presentation.rows.isEmpty())
        window.value = listOf(turn)
        assertNotSame(native, presentation.rows.single().item)
    }

    /** Ordinary arrivals decode nothing and only the changed turn is decoded on its next revision. */
    @Test
    fun ordinaryArrivalRetainsDecodedRowsAtFiftyAndTwoHundredRows() {
        for (size in listOf(50, 200)) {
            val window = mutableStateOf(List(size - agentRows.size) { ordinaryRow(it) } + agentRows)
            val presentation = AgentTimelinePresentation { window.value }
            val calls = mutableListOf<String>()
            AgentItemReader.onDecodeForTest = { calls += it }
            val original = presentation.rows
            val items = original.map { it.item }
            assertEquals(agentRows.map { it.record.messageIdHex }, calls)
            calls.clear()

            window.value = window.value.drop(1) + ordinaryRow(size)
            assertSame(original, presentation.rows)
            assertEquals(items, presentation.rows.map { it.item })
            assertTrue(calls.isEmpty())

            val turn = agentRows.single { it.projected?.agentItem?.itemType == "turn" }
            val changed = turn.updatedState(AgentItemStateFfi.DONE)
            window.value = window.value.map { if (it.id == turn.id) changed else it }
            val updated = presentation.rows.map { it.item }
            val index = agentRows.indexOf(turn)
            assertEquals(AgentItemState.Done, updated[index]?.state)
            assertSame(updated[index], presentation.itemFor(changed))
            updated.indices.filterNot { it == index }.forEach { assertSame(items[it], updated[it]) }
            assertEquals(listOf(turn.record.messageIdHex), calls)
        }
    }

    /** Presentation updates, deletion and eviction each invalidate the corresponding decoded row. */
    @Test
    fun usesNewPresentationFieldsAndClearsDeletedOrEvictedEntries() {
        val row = agentRows.first()
        val window = mutableStateOf(listOf(row))
        val firstChat = AgentTimelinePresentation { window.value }
        val first = firstChat.rows.single().item
        val projected = requireNotNull(row.projected)
        val cut = MessageTagFfi(listOf("cut", "output", "42"))
        val edited =
            row.copy(
                record = row.record.copy(plaintext = "Updated", tags = listOf(cut)),
                projected = projected.copy(agentItemFirstEventMissing = true, timelineAt = projected.timelineAt + 1uL),
            )
        window.value = listOf(edited)
        val updated = firstChat.rows.single().item
        assertNotSame(first, updated)
        assertEquals("Updated", updated?.text)
        assertEquals(42L, updated?.outputCutLength)
        assertEquals(true, updated?.firstEventMissing)
        assertEquals(projected.timelineAt + 1uL, updated?.timelineAt)

        window.value = listOf(edited.copy(projected = edited.projected?.copy(deleted = true)))
        assertNull(firstChat.rows.single().item)
        window.value = emptyList()
        assertTrue(firstChat.rows.isEmpty())
        window.value = listOf(edited)
        assertNotSame(updated, firstChat.rows.single().item)

        val newChat = AgentTimelinePresentation { window.value }
        assertNotSame(firstChat.rows.single().item, newChat.rows.single().item)
    }

    /** Gives each ordinary filler row its own identity within the fixture window. */
    private fun ordinaryRow(index: Int): TimelineMessage {
        val id = "ordinary-$index"
        return plain.copy(
            id = id,
            record = plain.record.copy(messageIdHex = id),
            projected = plain.projected?.copy(messageIdHex = id),
        )
    }

    /** Advances the projected item without changing unrelated row data. */
    private fun TimelineMessage.updatedState(state: AgentItemStateFfi): TimelineMessage {
        val row = requireNotNull(projected)
        val item = requireNotNull(row.agentItem)
        return copy(projected = row.copy(agentItem = item.copy(state = state, version = item.version + 1uL)))
    }
}
