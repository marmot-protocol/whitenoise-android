package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every timeline publication builds a [PersistentTimelineList] on the main thread, and one message's hash walks its
 * whole Markdown tree. These checks count element hashes and comparisons for the sizes a chat can hold.
 */
class PersistentTimelineListTest {
    private var hashCalls = 0
    private var equalsCalls = 0

    private inner class CountingRow(
        val value: Int,
    ) {
        override fun equals(other: Any?): Boolean {
            equalsCalls += 1
            return other is CountingRow && value == other.value
        }

        override fun hashCode(): Int {
            hashCalls += 1
            return value * 37 + 11
        }
    }

    /** Building, appending, replacing and comparing never hash a row. */
    @Test
    fun publishingNeverHashesARow() =
        SIZES.forEach { size ->
            val rows = rows(size)
            hashCalls = 0
            val built = PersistentTimelineList.from(rows)
            val appended = built.append(CountingRow(size)).appendAll(rows(size))
            val replaced = appended.withReplaced(size / 2, CountingRow(-1))

            assertFalse(built == appended)
            assertFalse(appended == replaced)
            assertTrue(built == PersistentTimelineList.from(rows))
            assertTrue(built == PersistentTimelineList.from(rows(size)))
            assertEquals("rows hashed at $size", 0, hashCalls)
        }

    /** The hash a caller asks for is still the one every [List] with the same rows has. */
    @Test
    fun hashCodeMatchesAnOrdinaryList() {
        assertEquals(ArrayList<CountingRow>().hashCode(), PersistentTimelineList.empty<CountingRow>().hashCode())
        SIZES.forEach { size ->
            val rows = ArrayList(rows(size))
            var list = PersistentTimelineList.from(rows)
            assertEquals(rows.hashCode(), list.hashCode())

            rows.add(CountingRow(size))
            list = list.append(rows.last())
            assertEquals(rows.hashCode(), list.hashCode())

            rows[0] = CountingRow(-1)
            list = list.withReplaced(0, rows[0])
            assertEquals(rows.hashCode(), list.hashCode())
            assertTrue(list == rows && rows == list)
        }
    }

    /** Lists over the same row objects compare by identity, and only a rebuilt row is compared by value. */
    @Test
    fun comparingListsSkipsSharedRows() =
        SIZES.forEach { size ->
            val rows = rows(size)
            val built = PersistentTimelineList.from(rows)

            assertEquals(0, comparisons(expected = true, built, PersistentTimelineList.from(rows)))
            assertEquals(1, comparisons(expected = true, built, built.withReplaced(0, CountingRow(0))))
            assertEquals(size, comparisons(expected = true, built, PersistentTimelineList.from(rows(size))))
        }

    /** A changed newest row or a window that slid by one row is told apart at the first comparison. */
    @Test
    fun comparingDifferentListsStopsAtTheFirstDifferenceFromTheTail() =
        SIZES.forEach { size ->
            val rows = rows(size + 1)
            val built = PersistentTimelineList.from(rows.dropLast(1))

            assertEquals(1, comparisons(expected = false, built, built.withReplaced(size - 1, CountingRow(-1))))
            assertEquals(1, comparisons(expected = false, built, PersistentTimelineList.from(rows.drop(1))))
            assertEquals(1, comparisons(expected = false, built, built.withReplaced(0, CountingRow(-1))))
            assertEquals(0, comparisons(expected = false, built, PersistentTimelineList.from(rows)))
        }

    /** Two versions of one row can share a cheap hash, and a state holding the list must still take the new version. */
    @Test
    fun aChangedRowWithTheSameHashStillPublishes() {
        data class PollRow(
            val id: Int,
            val votes: Int,
        ) {
            override fun hashCode(): Int = id
        }
        val before = PersistentTimelineList.from(List(200) { PollRow(it, votes = 1) })
        listOf(0, 100, 199).forEach { index ->
            val after = before.withReplaced(index, PollRow(index, votes = 2))
            var published by mutableStateOf<List<PollRow>>(before)

            published = after

            assertEquals(before.hashCode(), after.hashCode())
            assertSame(after, published)
        }
    }

    /** New rows each time, so no comparison can stop at the same instance. */
    private fun rows(size: Int): List<CountingRow> = List(size) { CountingRow(it) }

    /** Compares two lists and returns how many rows that compared. */
    private fun comparisons(
        expected: Boolean,
        left: List<CountingRow>,
        right: List<CountingRow>,
    ): Int {
        equalsCalls = 0
        assertEquals(expected, left == right)
        return equalsCalls
    }

    private companion object {
        /** One leaf, a full leaf, the opening window and the most rows a chat retains. */
        val SIZES = listOf(1, 32, 200, 600)
    }
}
