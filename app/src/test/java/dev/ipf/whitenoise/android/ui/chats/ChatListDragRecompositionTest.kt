package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ChatListDragRecompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A real drag advances the viewport without invalidating the chat-list motion caller. */
    @Test
    fun startingADragLeavesTheListMotionCallerComposed() {
        val itemIds = List(30) { it.toString() }
        var compositions = 0
        lateinit var state: LazyListState
        composeRule.setContent {
            state = rememberLazyListState()
            ChatListHeadReorderMotionHarness(
                itemIds = itemIds,
                listState = state,
                rowHeight = 48.dp,
                onRowsComposed = { _, _ -> compositions++ },
            )
        }
        val before = composeRule.runOnIdle { compositions }
        composeRule.onNodeWithTag(CHAT_LIST_HEAD_REORDER_LIST_TAG).performTouchInput {
            down(center)
            moveTo(center - Offset(0f, height / 3f))
            up()
        }

        composeRule.runOnIdle {
            assertTrue(state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0)
            assertEquals(before, compositions)
        }
    }
}
