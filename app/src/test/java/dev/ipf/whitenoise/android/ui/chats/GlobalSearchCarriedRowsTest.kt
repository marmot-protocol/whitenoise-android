package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.SENDER
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.controller
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** While only the typed text changes, the rows on screen stay until the new query's first batch lands. */
class GlobalSearchCarriedRowsTest {
    private fun store() =
        StoreReader(
            listOf(
                record("g1", "m1", at = 9uL, text = "hello there"),
                record("g1", "m2", at = 8uL, text = "help me"),
                record("g2", "m3", at = 7uL, text = "lunch plans"),
            ),
        )

    private fun keys(state: GlobalSearchResultsState?) = state?.results?.map { it.key }

    /** The new text shows the previous rows, with no progress, until its own first batch replaces them. */
    @Test
    fun typedTextKeepsTheShownRowsUntilTheFirstBatchLands() =
        runTest {
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()

            val next = GlobalSearchResultsQuery(needle = "hell")
            assertEquals(listOf("g1:m1", "g1:m2"), keys(controller.shownState(next)))
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            val carried = controller.shownState(next)
            assertTrue(carried!!.showsCarried)
            assertEquals(listOf("g1:m1", "g1:m2"), keys(carried))

            advanceUntilIdle()
            val landed = controller.shownState(next)
            assertFalse(landed!!.showsCarried)
            assertEquals(listOf("g1:m1"), keys(landed))
            assertTrue(landed.carried.isEmpty())
        }

    /** A first batch with no match replaces the carried rows with the empty state. */
    @Test
    fun aFirstBatchWithNoMatchClearsTheCarriedRows() =
        runTest {
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()

            val next = GlobalSearchResultsQuery(needle = "hex")
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            assertTrue(controller.shownState(next)!!.showsCarried)
            advanceUntilIdle()

            val landed = controller.shownState(next)!!
            assertFalse(landed.showsCarried)
            assertFalse(landed.failed)
            assertTrue(landed.endReached)
            assertTrue(landed.shownRows.isEmpty())
        }

    /** The screen leaving during a carried first read drops the carried rows; the return starts empty. */
    @Test
    fun leavingDuringACarriedFirstReadDropsTheRows() =
        runTest {
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()
            val next = GlobalSearchResultsQuery(needle = "hel")
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            controller.detach()

            assertTrue(controller.state.carried.isEmpty())
            assertNull(controller.shownState(next))
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            assertTrue(controller.shownState(next)!!.shownRows.isEmpty())
        }

    /** A cleared field, a filter change or a scope change shows nothing of the previous query. */
    @Test
    fun clearedTextOrChangedFiltersStartEmpty() =
        runTest {
            val filters = MessageSearchConstraints(senderIds = setOf(SENDER))
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he", constraints = filters))
            advanceUntilIdle()
            assertEquals(2, controller.state.results.size)

            val cleared = GlobalSearchResultsQuery(needle = "", constraints = filters)
            assertNull(controller.shownState(cleared))
            assertNull(controller.shownState(GlobalSearchResultsQuery(needle = "hel")))
            val scoped = GlobalSearchResultsQuery(needle = "hel", groups = setOf("g1"), constraints = filters)
            assertNull(controller.shownState(scoped))

            controller.search(cleared, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            val shown = controller.shownState(cleared)
            assertFalse(shown!!.showsCarried)
            assertTrue(shown.results.isEmpty())
        }

    /** Rows listed for a cleared field by its filters alone stay out of the first typed letter's search. */
    @Test
    fun typingIntoAClearedFieldStartsEmpty() =
        runTest {
            val filters = MessageSearchConstraints(senderIds = setOf(SENDER))
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "", constraints = filters))
            advanceUntilIdle()
            assertEquals(3, controller.state.results.size)

            val typed = GlobalSearchResultsQuery(needle = "h", constraints = filters)
            assertNull(controller.shownState(typed))
            controller.search(typed, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            val shown = controller.shownState(typed)
            assertFalse(shown!!.showsCarried)
            assertTrue(shown.results.isEmpty())
        }

    /** Rows of a session the screen left are rechecked first (#1945); a new text never carries them. */
    @Test
    fun aSessionTheScreenLeftNeverCarriesItsRows() =
        runTest {
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()
            controller.detach()

            val next = GlobalSearchResultsQuery(needle = "hel")
            assertNull(controller.shownState(next))
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            assertTrue(controller.shownState(next)!!.results.isEmpty())
        }

    /** A failed first batch shows its retry boundary, not the previous query's rows. */
    @Test
    fun aFailedFirstBatchDropsTheCarriedRows() =
        runTest {
            val store = store()
            val controller =
                controller({ query -> if (query.search == "hex") throw IOException("offline") else store.page(query) })
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()

            val next = GlobalSearchResultsQuery(needle = "hex")
            controller.search(next, debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)
            assertTrue(controller.shownState(next)!!.showsCarried)
            advanceUntilIdle()

            val failed = controller.shownState(next)!!
            assertTrue(failed.failed)
            assertFalse(failed.showsCarried)
            assertTrue(failed.shownRows.isEmpty())
            assertTrue(failed.results.isEmpty())
        }

    /** A message withdrawn while it is carried leaves the screen at once. */
    @Test
    fun aWithdrawnMessageLeavesTheCarriedRows() =
        runTest {
            val controller = controller(store())
            controller.search(GlobalSearchResultsQuery(needle = "he"))
            advanceUntilIdle()
            controller.search(GlobalSearchResultsQuery(needle = "hel"), debounceMillis = CHAT_LIST_SEARCH_DEBOUNCE_MS)

            val withdrawn = GlobalSearchResultsReducer.withdraw(controller.state, setOf("g1:m1"))
            assertEquals(listOf("g1:m2"), withdrawn.shownRows.map { it.key })
        }
}
