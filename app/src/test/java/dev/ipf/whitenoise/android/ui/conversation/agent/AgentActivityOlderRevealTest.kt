package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A keyed list holds its place when its top row survives an Older page, which leaves the older rows out of view
 * (#6156). The reveal scrolls them into view and leaves the list alone when the top row left the window. The list uses
 * the sheet's own padding, since a row inside the top padding is not the top row.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AgentActivityOlderRevealTest {
    @get:Rule
    val compose = createComposeRule()

    /** An Older page that keeps the previous top row loaded scrolls the older rows above it into view. */
    @Test
    fun olderPageThatKeepsTheTopRowScrollsOlderRowsIntoView() {
        val (state, reveal) = showRows(window(200), topIndex = 21)
        assertEquals("row-221", state.topKey())

        land(reveal, window(100))

        assertTrue("expected rows older than row-221 at the top", state.firstVisibleItemIndex < 121)
        assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "row-221" })
    }

    /**
     * A freshly opened sheet whose top row is the window's oldest still reveals the older rows. Once the page lands,
     * the row above sits inside the list's top padding, so the reveal must follow the state's first visible row.
     */
    @Test
    fun freshOpenAtTheWindowsOldestRowScrollsOlderRowsIntoView() {
        val (state, reveal) = showRows(window(200), topIndex = 0)
        assertEquals("row-200", state.topKey())

        land(reveal, window(100))

        assertTrue("expected rows older than row-200 at the top", state.firstVisibleItemIndex < 100)
        assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "row-200" })
    }

    /**
     * A kept top row taller than the viewport, scrolled further into it than the reveal's share of the viewport, still
     * brings the rows above it into view and stays on screen.
     */
    @Test
    fun olderPageWithATallTopRowScrolledFarIntoItStillRevealsOlderRows() {
        val (state, reveal) = showRows(window(200), topIndex = 21, tall = "row-221")
        val deep = with(compose.density) { 280.dp.roundToPx() }
        compose.runOnIdle { runBlocking { state.scrollToItem(21, deep) } }
        compose.waitForIdle()
        assertEquals("row-221", state.topKey())

        land(reveal, window(100))

        assertTrue("expected rows older than row-221 at the top", state.firstVisibleItemIndex < 121)
        assertTrue(state.layoutInfo.visibleItemsInfo.any { it.key == "row-221" })
    }

    /** An Older page that drops the previous top row leaves the list where it moved to, without scrolling further. */
    @Test
    fun olderPageThatDropsTheTopRowLeavesTheListInPlace() {
        val (state, reveal) = showRows(window(200), topIndex = 150)

        land(reveal, window(100))

        assertEquals(150, state.firstVisibleItemIndex)
    }

    private val rows = mutableStateOf(emptyList<String>())

    /**
     * Shows [initial] 50 dp rows in a 300 dp list with the sheet's padding, [topIndex] at the top, and the [tall] row,
     * when set, 400 dp tall.
     */
    private fun showRows(
        initial: List<String>,
        topIndex: Int,
        tall: String? = null,
    ): Pair<LazyListState, OlderPageReveal> {
        rows.value = initial
        val reveal = OlderPageReveal()
        lateinit var state: LazyListState
        compose.setContent {
            state = rememberLazyListState(initialFirstVisibleItemIndex = topIndex)
            Box(Modifier.height(300.dp)) {
                LazyColumn(state = state, contentPadding = agentActivityListPadding) {
                    items(rows.value, key = { it }) { row ->
                        Text(row, Modifier.fillMaxWidth().height(if (row == tall) 400.dp else 50.dp))
                    }
                }
            }
            RevealOlderRows(state, reveal)
        }
        compose.waitForIdle()
        return state to reveal
    }

    /** Replaces the rows with [older] and reports the landing in one snapshot, as an Older page does. */
    private fun land(
        reveal: OlderPageReveal,
        older: List<String>,
    ) {
        compose.runOnIdle {
            val topKey = reveal.topKey()
            rows.value = older
            reveal.landed(topKey)
        }
        compose.waitForIdle()
    }

    /** Ids of a 200-row window starting at row [start], oldest first. */
    private fun window(start: Int) = List(200) { "row-${start + it}" }

    /** Key of the state's first visible row, which ignores rows that show only inside the top padding. */
    private fun LazyListState.topKey() = layoutInfo.visibleItemsInfo.first { it.index == firstVisibleItemIndex }.key
}
