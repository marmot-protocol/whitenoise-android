package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Issue #5901: only rows that fill a list which has shown nothing yet leave both input guards open.
 * Each test reads the guards in the composition that publishes the change, before any effect could
 * reopen or close them.
 */
@RunWith(RobolectricTestRunner::class)
class ChatListFirstRowsGateTest {
    @get:Rule
    val composeRule = createComposeRule()
    private var list by mutableStateOf(ShownList())
    private val compositions = mutableListOf<Pair<ShownList, OpenGuards>>()

    /** An empty list that fills has no row to move. */
    @Test fun firstRowsLeaveBothGuardsOpen() {
        mount(ShownList())
        assertGuards(OPEN, list.copy(rows = FIRST_ROWS))
    }

    /** The next change is a real reorder of those rows, even before they have finished fading in. */
    @Test fun aReorderRightAfterTheFirstRowsClosesBothGuards() {
        mount(ShownList())
        assertGuards(OPEN, list.copy(rows = FIRST_ROWS))
        assertGuards(CLOSED, list.copy(rows = FIRST_ROWS.reversed()))
    }

    /** Rows that vanish for a moment can return in another order, so a refill is not a first fill. */
    @Test fun rowsReturningToAnEmptiedListCloseBothGuards() {
        mount(ShownList(rows = FIRST_ROWS))
        show(list.copy(rows = emptyList()))
        assertGuards(CLOSED, list.copy(rows = FIRST_ROWS.reversed()))
    }

    /** Leaving an empty folder for a populated one is a folder change, not a first fill. */
    @Test fun aFolderChangeThatBringsTheFirstRowsKeepsThePlacementGuard() {
        mount(ShownList(folderId = "work"))
        assertGuards(OpenGuards(placement = false, head = true), list.copy(folderId = null, rows = FIRST_ROWS))
    }

    /** A folder that empties the list and then fills it can still replace rows the reader was tapping. */
    @Test fun anEmptyFolderFillingAfterRowsWereShownClosesBothGuards() {
        mount(ShownList(rows = FIRST_ROWS))
        show(ShownList(folderId = "work"))
        assertGuards(CLOSED, list.copy(rows = FIRST_ROWS))
    }

    /** Search results were on screen under the finger although their ids never reach the guard. */
    @Test fun rowsReplacingSearchResultsKeepThePlacementGuard() {
        mount(ShownList(query = "alice"))
        assertGuards(OpenGuards(placement = false, head = true), ShownList(rows = FIRST_ROWS))
    }

    /** A search opened over an empty list also ends its first fill, whatever arrived meanwhile. */
    @Test fun rowsArrivingAfterASearchCloseTheGuards() {
        mount(ShownList())
        show(ShownList(query = "alice"))
        show(ShownList())
        assertGuards(CLOSED, list.copy(rows = FIRST_ROWS))
    }

    /** Another account starts its own list, so its first rows are open even after an empty frame. */
    @Test fun anotherAccountsFirstRowsLeaveBothGuardsOpen() {
        mount(ShownList(rows = FIRST_ROWS))
        show(ShownList(accountRef = "account-b"))
        assertGuards(OPEN, list.copy(rows = FIRST_ROWS))
    }

    /** Renders the guards for [initial] as ChatsScreen wires them, then holds the clock. */
    private fun mount(initial: ShownList) {
        list = initial
        composeRule.setContent {
            val shown = list
            val searchActive = shown.query.isNotEmpty()
            val datasetKey = ChatListDatasetKey(false, shown.folderId, shown.query, shown.accountRef)
            val placement =
                rememberChatListRowPlacementGate(
                    orderedRowIds = shown.rows,
                    pinnedBoundaryIndex = null,
                    leadingItemCount = 0,
                    datasetKey = datasetKey,
                    searchActive = searchActive,
                )
            val headReorderInProgress =
                rememberChatListHeadReorderGate(
                    activeHeadId = shown.rows.firstOrNull(),
                    datasetKey = datasetKey,
                    isActiveList = !searchActive,
                    scrollCorrectionInProgress = false,
                    rowPlacement = placement,
                )
            val guards = OpenGuards(placement = !placement.inProgress, head = !headReorderInProgress)
            SideEffect { compositions += shown to guards }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
    }

    /** Publishes [next] and composes it in one frame. */
    private fun show(next: ShownList) {
        composeRule.runOnUiThread { list = next }
        composeRule.runOnIdle { }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { }
    }

    /** Shows [next] and checks the guards in its very first composition. */
    private fun assertGuards(
        expected: OpenGuards,
        next: ShownList,
    ) {
        show(next)
        assertEquals(expected, compositions.first { (shown, _) -> shown == next }.second)
    }

    /** One published chat list; [rows] stays empty during a search, as it does in ChatsScreen. */
    private data class ShownList(
        val rows: List<String> = emptyList(),
        val folderId: String? = null,
        val query: String = "",
        val accountRef: String = "account-a",
    )

    /** Which input guards were open. */
    private data class OpenGuards(
        val placement: Boolean,
        val head: Boolean,
    )

    private companion object {
        val FIRST_ROWS = listOf("A", "B", "C")
        val OPEN = OpenGuards(placement = true, head = true)
        val CLOSED = OpenGuards(placement = false, head = false)
    }
}
