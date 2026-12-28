package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ChatListItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The chat list's tap and drag holders outlive a list change, so rows keep their callbacks, and still act on the
 * rows shown when the tap or drag runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h640dp-mdpi")
class ChatListLatestInputsTest {
    @get:Rule val composeRule = createComposeRule()

    private var order by mutableStateOf(emptyList<String>())
    private val selected = mutableStateSetOf<String>()
    private val drags = mutableSetOf<ChatListDragSelection>()
    private lateinit var drag: ChatListDragSelection
    private lateinit var listState: LazyListState
    private var listTop = 0f

    /** The head to return to is the one shown at the tap, although the tapped callback is from an earlier list. */
    @Test fun aTapReturnsToTheHeadShownWhenItRuns() {
        order = listOf("a", "b", "c")
        val navigations = mutableSetOf<ChatListNavigation>()
        val opened = mutableListOf<Pair<String, ChatListReturnHead?>>()
        composeRule.setContent {
            navigations +=
                rememberChatListNavigation(order.map(::item), showArchived = false, advancedFolder = false) {
                    chat,
                    _,
                    _,
                    head,
                    ->
                    opened += chat.id to head
                }
        }
        val tapped = composeRule.runOnIdle { navigations.single() }
        changeOrder("c", "a", "b")
        composeRule.runOnIdle { tapped.openGroupFromVisibleList(item("b"), null, false) }
        // The chat left the list between its last draw and the tap: it still opens itself, not its neighbour.
        changeOrder("a", "c")
        composeRule.runOnIdle { tapped.openGroupFromVisibleList(item("b"), null, false) }

        assertEquals(listOf("b" to "c", "b" to "a"), opened.map { (id, head) -> id to head?.headId })
        assertSame("Every list shares one holder", tapped, navigations.single())
    }

    /** A held drag selects the rows between its anchor and the pointer as they are now, not as they were. */
    @Test fun aDragSelectsInTheOrderShownAfterAReorder() {
        showList(listOf("a", "b", "c", "d", "e", "f"))
        composeRule.runOnIdle {
            drag.startChatDrag("b", rowCenter("b"))
            assertTrue(drag.updateChatDragSelection(rowCenter("c")))
        }
        assertEquals(setOf("b", "c"), selected.toSet())

        changeOrder("a", "b", "e", "c", "d", "f")
        composeRule.runOnIdle { drag.updateChatDragSelection(rowCenter("c")) }
        assertEquals(setOf("b", "e", "c"), selected.toSet())
        assertEquals("The reorder kept one drag holder", 1, drags.size)
    }

    /** The edge scroll that was already running when chats moved selects the moved chat too. */
    @Test fun aRunningEdgeScrollSelectsInTheOrderShownAfterAReorder() {
        val ids = List(ROWS) { "chat$it" }
        showList(ids)
        composeRule.runOnIdle { holdAtBottomEdge("chat2") }
        repeat(FEW_FRAMES) { frame() }
        assertTrue("The edge scroll is running", composeRule.runOnIdle { listState.canScrollBackward })

        // The last chat moves up between the anchor and the row after it.
        order = ids.take(3) + ids.last() + ids.subList(3, ROWS - 1)
        repeat(SCROLL_FRAMES) { frame() }
        assertEquals("The scroll reached the end", false, composeRule.runOnIdle { listState.canScrollForward })
        assertEquals((ids - setOf("chat0", "chat1")).toSet(), selected.toSet())
    }

    /** A drag whose first row leaves the list ends and selects nothing. */
    @Test fun aDragEndsWhenItsFirstRowLeavesTheList() {
        val ids = List(ROWS) { "chat$it" }
        showList(ids)
        composeRule.runOnIdle { holdAtBottomEdge("chat2") }
        repeat(FEW_FRAMES) { frame() }
        assertTrue("The edge scroll selects", selected.isNotEmpty())

        order = ids - "chat2"
        repeat(FEW_FRAMES) { frame() }
        assertNull(drag.dragAnchorChatId)
        assertEquals(emptySet<String>(), selected.toSet())
    }

    /** Mounts plain rows under the production drag holder, with the clock stopped so its scroll loop can run. */
    private fun showList(ids: List<String>) {
        order = ids
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { DragList() }
        repeat(FEW_FRAMES) { frame() }
    }

    /** A chat list whose rows can be dragged, reading its inputs from the test. */
    @Suppress("FunctionNaming")
    @Composable
    private fun DragList() {
        listState = rememberLazyListState()
        val inputs = ChatListDragSelection.Inputs(listState, order.toSet(), order)
        val completeSelection = remember { mutableStateOf<ChatListCompleteSelection?>(null) }
        drag = rememberChatListDragSelection("alice", 0, selected, completeSelection, inputs).also { drags += it }
        drag.chatDragSelectionEffects(DATASET, inputs, remember { mutableLongStateOf(0L) })
        LazyColumn(
            state = listState,
            modifier =
                Modifier.fillMaxWidth().height(LIST_HEIGHT.dp).onGloballyPositioned {
                    listTop = it.positionInWindow().y
                    drag.updateListBounds(it)
                },
        ) {
            items(order, key = { it }) { Box(Modifier.fillMaxWidth().height(ROW_HEIGHT.dp)) }
        }
    }

    /** Reorders the list and lets the change settle. */
    private fun changeOrder(vararg ids: String) {
        order = ids.toList()
        repeat(FEW_FRAMES) { frame() }
    }

    /** Applies pending state writes and draws one frame. */
    private fun frame() {
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** Holds a drag at the bottom edge, where the list scrolls by itself. */
    private fun holdAtBottomEdge(anchor: String) = drag.startChatDrag(anchor, listTop + LIST_HEIGHT - 1f)

    /** The window position of the middle of row [id]. */
    private fun rowCenter(id: String): Float {
        val row = listState.layoutInfo.visibleItemsInfo.single { it.key == id }
        return listTop + row.offset + row.size / 2f
    }

    /** A chat row with [id]. */
    private fun item(id: String): ChatListItem {
        val base = ChatRowPortFixtures.item()
        return base.copy(
            group = base.group.copy(groupIdHex = id),
            projection = checkNotNull(base.projection).copy(groupIdHex = id),
        )
    }

    private companion object {
        const val ROWS = 30
        const val ROW_HEIGHT = 40
        const val LIST_HEIGHT = 400
        const val FEW_FRAMES = 5
        const val SCROLL_FRAMES = 120
        val DATASET = ChatListDatasetKey(showArchived = false, folderId = null, query = "")
    }
}
