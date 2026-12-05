package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Surface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The production Folders screen drops a dragged folder on the folder under the finger, from any
 * starting row and scroll position. Rows sit inside the shared settings-list item wrappers, so
 * this fails if drag geometry is measured against a wrapper instead of the list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1200dp-mdpi")
class FolderDragDropTargetCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun everyRowDropsOnTheFolderUnderTheFinger() {
        val ids = (0 until 6).map { "f$it" }
        val moves = mutableListOf<Pair<String, Int>>()
        render(ids) { id, delta -> moves.add(id to delta) }
        val centers = ids.associateWith { handleCenter(it) }
        val expected = mutableListOf<Pair<String, Int>>()
        for (from in ids.indices) {
            for (to in ids.indices) {
                if (from == to) continue
                dragHandle(ids[from], centers.getValue(ids[to]).y - centers.getValue(ids[from]).y)
                expected.add(ids[from] to to - from)
                assertEquals("Drag ${ids[from]} onto ${ids[to]}", expected, moves)
            }
        }
    }

    @Test
    fun theInsertionGapOpensUnderTheFingerBeforeRelease() {
        val ids = (0 until 5).map { "f$it" }
        render(ids) { _, _ -> }
        val held = handleCenter("f1")
        val target = handleCenter("f3")
        val targetTop = handleTop("f3")
        val beyond = handleTop("f4")
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("folder.drag.f1", useUnmergedTree = true).performTouchInput {
            // The drag detector withholds the touch slop from the first movement.
            down(center)
            moveBy(Offset(0f, viewConfiguration.touchSlop + (target.y - held.y) / 2f))
            moveBy(Offset(0f, (target.y - held.y) / 2f))
        }
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.waitForIdle()
        assertEquals("The held handle follows the finger", target.y, handleCenter("f1").y, 1f)
        assertNotEquals("The folder under the finger makes room", targetTop, handleTop("f3"), 1f)
        assertEquals("Folders past the finger stay put", beyond, handleTop("f4"), 1f)
        composeRule.onNodeWithTag("folder.drag.f1", useUnmergedTree = true).performTouchInput { cancel() }
        composeRule.mainClock.autoAdvance = true
    }

    @Test
    @Config(qualifiers = "en-w360dp-h500dp-mdpi")
    fun scrolledRowsDropOnTheFolderUnderTheFinger() {
        val ids = (0 until 20).map { "f$it" }
        val moves = mutableListOf<Pair<String, Int>>()
        render(ids) { id, delta -> moves.add(id to delta) }
        composeRule.onNodeWithTag(CHAT_FOLDERS_CONTENT_TAG).performScrollToIndex(8)
        composeRule.waitForIdle()
        dragHandle("f9", handleCenter("f11").y - handleCenter("f9").y)
        dragHandle("f11", handleCenter("f9").y - handleCenter("f11").y)
        assertEquals(listOf("f9" to 2, "f11" to -2), moves)
    }

    private fun dragHandle(
        id: String,
        distance: Float,
    ) {
        composeRule.onNodeWithTag("folder.drag.$id", useUnmergedTree = true).performTouchInput {
            swipe(center, center + Offset(0f, distance))
        }
        composeRule.waitForIdle()
    }

    private fun handleCenter(id: String): Offset =
        composeRule
            .onNodeWithTag("folder.drag.$id", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot.center

    private fun handleTop(id: String): Float =
        composeRule
            .onNodeWithTag("folder.drag.$id", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot.top

    private fun render(
        ids: List<String>,
        onMove: (String, Int) -> Unit,
    ) {
        val folders =
            ids.mapIndexed { index, id ->
                ChatFolderManageItem(
                    id = id,
                    name = "Folder $id",
                    systemKind = null,
                    chatCount = 0,
                    canMoveUp = index > 0,
                    canMoveDown = index < ids.lastIndex,
                )
            }
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    ChatFoldersContent(
                        state = chatFoldersState(folders),
                        onBack = {},
                        onCreate = {},
                        onMove = onMove,
                        onEdit = {},
                        onDelete = {},
                        onRestoreDefaults = {},
                    )
                }
            }
        }
    }
}
