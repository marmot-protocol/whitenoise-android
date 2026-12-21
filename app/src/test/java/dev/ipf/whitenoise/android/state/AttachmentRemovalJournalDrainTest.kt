package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalPageFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Behavioral contract for opaque journal pagination and checkpoint acknowledgement. */
class AttachmentRemovalJournalDrainTest {
    /** Every native removal state is forwarded unchanged before its page is acknowledged. */
    @Test
    fun incrementalPagesEvictEveryIdentityBeforeCommit() =
        runTest {
            val events = mutableListOf<String>()
            val records =
                AttachmentBodyRemovalStateFfi.entries.mapIndexed { index, state -> removal(index.toUInt(), state) }
            var cursor: String? = "C0"
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { cursor },
                    readPage = { position, limit ->
                        assertEquals(256u, limit)
                        events += "read:$position"
                        if (position == "C0") page("C1", records, more = true) else page("C2")
                    },
                    reconcile = { error("unexpected reset") },
                    evict = { records -> records.forEach { events += "evict:${it.attachmentIndex}" } },
                    commit = {
                        cursor = it
                        events += "commit:$it"
                    },
                )
            assertEquals(AttachmentRemovalDrainResult.CAUGHT_UP, drain.drain())
            assertEquals(
                listOf("read:C0", "evict:0", "evict:1", "evict:2", "evict:3", "commit:C1", "read:C1", "commit:C2"),
                events,
            )
        }

    /** Reset high water is saved only after reconciliation and always receives a follow-up read. */
    @Test
    fun missingCursorReconcilesAndCatchesConcurrentRemoval() =
        runTest {
            val events = mutableListOf<String>()
            var cursor: String? = null
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { cursor },
                    readPage = { position, _ ->
                        events += "read:$position"
                        if (position == null) page("H0", reset = true) else page("H1", listOf(removal()))
                    },
                    reconcile = {
                        assertNull(cursor)
                        events += "reconcile"
                    },
                    evict = { events += "evict" },
                    commit = {
                        cursor = it
                        events += "commit:$it"
                    },
                )
            drain.drain()
            assertEquals(listOf("read:null", "reconcile", "commit:H0", "read:H0", "evict", "commit:H1"), events)
        }

    /** A mid-pagination reset discards no checkpoint until its reconciliation succeeds. */
    @Test
    fun midDrainResetUsesCapturedHighWater() =
        runTest {
            var cursor: String? = "C0"
            val reads = mutableListOf<String?>()
            val checkpoints = mutableListOf<String>()
            var resets = 0
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { cursor },
                    readPage = { position, _ ->
                        reads += position
                        when (position) {
                            "C0" -> page("C1", listOf(removal()), more = true)
                            "C1" -> page("H0", reset = true)
                            else -> page("H0")
                        }
                    },
                    reconcile = {
                        assertEquals("C1", cursor)
                        resets++
                    },
                    evict = {},
                    commit = {
                        cursor = it
                        checkpoints += it
                    },
                )
            drain.drain()
            assertEquals(1, resets)
            assertEquals(listOf("C0", "C1", "H0"), reads)
            assertEquals(listOf("C1", "H0"), checkpoints)
        }

    /** A partial eviction failure replays the whole unacknowledged page on the next attempt. */
    @Test
    fun partialEvictionFailureReplaysWholePage() =
        runTest {
            var cursor: String? = "C0"
            var fail = true
            val evicted = mutableListOf<UInt>()
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { cursor },
                    readPage = { _, _ -> page("C1", listOf(removal(0u), removal(4u))) },
                    reconcile = {},
                    evict = { rows ->
                        rows.forEach { row ->
                            if (row.attachmentIndex == 4u && fail) throw IOException("held file")
                            evicted += row.attachmentIndex
                        }
                    },
                    commit = { cursor = it },
                )
            assertTrue(runCatching { drain.drain() }.exceptionOrNull() is IOException)
            assertEquals("C0", cursor)
            fail = false
            drain.drain()
            assertEquals(listOf(0u, 0u, 4u), evicted)
            assertEquals("C1", cursor)
        }

    /** Read, reset, checkpoint failures and cancellation cannot advance a previously trusted checkpoint. */
    @Test
    fun failedStagesAndCancellationPreserveOldCursor() =
        runTest {
            for (stage in listOf("read", "reconcile", "commit", "cancel")) {
                var cursor: String? = "C0"
                val drain =
                    AttachmentRemovalJournalDrain(
                        loadCursor = { cursor },
                        readPage = { _, _ ->
                            if (stage == "read") throw IOException("read")
                            page("H0", reset = true)
                        },
                        reconcile = {
                            if (stage == "reconcile") throw IOException("reconcile")
                            if (stage == "cancel") throw CancellationException("cancel")
                        },
                        evict = {},
                        commit = { if (stage == "commit") throw IOException("commit") else cursor = it },
                    )
                assertTrue(runCatching { drain.drain() }.isFailure)
                assertEquals(stage, "C0", cursor)
            }
        }

    /** Empty terminal repeats are valid, while nonprogress/cycles fail before invalid acknowledgement. */
    @Test
    fun progressGuardRejectsCyclesAndEmptyContinuations() =
        runTest {
            for (bad in listOf(page("C0", more = true), page("C0", listOf(removal())), page("C1", more = true))) {
                val commits = mutableListOf<String>()
                val drain = AttachmentRemovalJournalDrain({ "C0" }, { _, _ -> bad }, {}, {}, { commits += it })
                assertTrue(runCatching { drain.drain() }.isFailure)
                assertTrue(commits.isEmpty())
            }
            val terminal = AttachmentRemovalJournalDrain({ "C0" }, { _, _ -> page("C0") }, {}, {}, {})
            assertEquals(AttachmentRemovalDrainResult.CAUGHT_UP, terminal.drain())
            val cycle =
                AttachmentRemovalJournalDrain(
                    { "C0" },
                    { cursor, _ -> page(if (cursor == "C0") "C1" else "C0", listOf(removal()), more = true) },
                    {},
                    {},
                    {},
                )
            assertTrue(runCatching { cycle.drain() }.isFailure)
        }

    /** A bounded pass preserves its checkpoint and a reset at the bound still requires continuation. */
    @Test
    fun pageBudgetYieldsWithCommittedCheckpoint() =
        runTest {
            var cursor: String? = null
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { cursor },
                    readPage = { _, _ -> page("H0", reset = true) },
                    reconcile = {},
                    evict = {},
                    commit = { cursor = it },
                    maxPages = 1,
                )
            assertEquals(AttachmentRemovalDrainResult.MORE, drain.drain())
            assertEquals("H0", cursor)
        }

    /** An idle unchanged terminal page returns CAUGHT_UP without invoking eviction or committing disk state. */
    @Test
    fun unchangedTerminalPageSkipsEvictAndCommit() =
        runTest {
            var evictions = 0
            var commits = 0
            val drain =
                AttachmentRemovalJournalDrain(
                    loadCursor = { "C0" },
                    readPage = { _, _ -> page("C0") },
                    reconcile = { error("unexpected reset") },
                    evict = { evictions++ },
                    commit = { commits++ },
                )
            assertEquals(AttachmentRemovalDrainResult.CAUGHT_UP, drain.drain())
            assertEquals(0, evictions)
            assertEquals(0, commits)
        }

    /** Constructs a native record retaining its original source-slot index. */
    private fun removal(
        index: UInt = 0u,
        state: AttachmentBodyRemovalStateFfi = AttachmentBodyRemovalStateFfi.REMOVED,
    ) = AttachmentBodyRemovalFfi("group", "display", "source", index, state)

    /** Constructs a page without interpreting the opaque cursor. */
    private fun page(
        cursor: String,
        rows: List<AttachmentBodyRemovalFfi> = emptyList(),
        reset: Boolean = false,
        more: Boolean = false,
    ) = AttachmentBodyRemovalPageFfi(rows, cursor, reset, more)
}
