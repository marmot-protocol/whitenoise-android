package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.controller
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The first character after a blank needle reads at once; later keystrokes still wait out the debounce. */
class GlobalSearchLeadingEdgeTest {
    private fun store() = StoreReader(listOf(record("g1", "m1", at = 9uL, text = "hello there")))

    /** No wait for the first keystroke, and the rows land without advancing the debounce. */
    @Test
    fun firstKeystrokeReadsWithoutDebounce() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = ""), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            runCurrent()
            val blankReads = store.queries.size

            val first = GlobalSearchResultsQuery(needle = "h")
            controller.search(first, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            runCurrent()
            assertEquals(blankReads + 1, store.queries.size)
            assertEquals(listOf("g1:m1"), controller.shownState(first)?.results?.map { it.key })
        }

    /** A keystroke after a non-blank needle still waits, and a newer one replaces it inside the window. */
    @Test
    fun laterKeystrokesStillDebounce() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "h"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            runCurrent()
            val reads = store.queries.size

            controller.search(GlobalSearchResultsQuery(needle = "he"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            advanceTimeBy(CHAT_LIST_SEARCH_DEBOUNCE_MS - 1)
            runCurrent()
            assertEquals(reads, store.queries.size)

            controller.search(GlobalSearchResultsQuery(needle = "hel"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            advanceTimeBy(CHAT_LIST_SEARCH_DEBOUNCE_MS - 1)
            runCurrent()
            assertEquals(reads, store.queries.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(reads + 1, store.queries.size)
            assertTrue(store.queries.last().search == "hel")
        }

    /** Clearing the field and typing again is a new first keystroke. */
    @Test
    fun typingAgainAfterClearingReadsAtOnce() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "he"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            controller.search(GlobalSearchResultsQuery(needle = ""), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            runCurrent()
            val reads = store.queries.size
            controller.search(GlobalSearchResultsQuery(needle = "x"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            runCurrent()
            assertEquals(reads + 1, store.queries.size)
        }
}
