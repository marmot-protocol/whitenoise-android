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
 * (#6156). The reveal scrolls them into view and leaves the list alone when the top row left the window.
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

        val top = state.layoutInfo.visibleItemsInfo.first()
        assertTrue("expected rows older than row-221 at the top, got ${top.key}", top.index < 121)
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

    /** Shows [initial] rows 50 dp tall in a 300 dp list scrolled so [topIndex] is at the top. */
    private fun showRows(
        initial: List<String>,
        topIndex: Int,
    ): Pair<LazyListState, OlderPageReveal> {
        rows.value = initial
        val reveal = OlderPageReveal()
        lateinit var state: LazyListState
        compose.setContent {
            state = rememberLazyListState(initialFirstVisibleItemIndex = topIndex)
            Box(Modifier.height(300.dp)) {
                LazyColumn(state = state) {
                    items(rows.value, key = { it }) { Text(it, Modifier.fillMaxWidth().height(50.dp)) }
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

    /** Key of the list's top visible row. */
    private fun LazyListState.topKey() = layoutInfo.visibleItemsInfo.first().key
}
