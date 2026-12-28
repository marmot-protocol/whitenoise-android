package dev.ipf.whitenoise.android.ui.navigation

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.composableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Typing in global search composes the field and the results, not the app frame or unchanged rows (#5951). A changed
 * chat composes its own row, not the others, and a move leaves a held row menu usable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MainShellSearchTypingTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val shell = MountedContractShell(composeRule)

    /** A character that keeps every result runs neither the frame nor a row. */
    @Test
    fun unchangedResultsComposeNoRowAndNoFrame() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            openSearch("Return")
            val runs = type("Return c")
            assertTrue("The chat screen presents the typed text", SCREEN in runs)
            assertEquals("The app frame", 0, runs.count { it == FRAME })
            assertEquals("Rows with unchanged content", 0, runs.count { it == ROW })
            composeRule.onNodeWithTag("chat.row.${fixture.rows.first().groupIdHex}").assertIsDisplayed()
        }
    }

    /** A character that narrows the results still updates them without the frame. */
    @Test
    fun changedResultsUpdateWithoutTheFrame() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            openSearch("Return chat")
            val runs = type("Return chat 0")
            assertEquals("The app frame", 0, runs.count { it == FRAME })
            composeRule.onNodeWithTag("chat.row.${fixture.rows[0].groupIdHex}").assertIsDisplayed()
            composeRule.onAllNodesWithTag("chat.row.${fixture.rows[1].groupIdHex}").assertCountEquals(0)
        }
    }

    /** The conversation beside the list is not part of a search edit. */
    @Config(qualifiers = "en-w1280dp-h800dp-mdpi")
    @Test
    fun typingBesideAnOpenConversationDoesNotComposeIt() {
        shell.withMountedShell(mutableStateOf(EXPANDED_WIDTH)) { fixture, holder ->
            shell.openTarget(fixture, holder)
            openSearch("Return")
            val runs = type("Return c")
            assertTrue("The chat screen presents the typed text", SCREEN in runs)
            assertEquals("The app frame", 0, runs.count { it == FRAME })
            assertEquals("The conversation", 0, runs.count { it == CONVERSATION })
            assertEquals("Rows with unchanged content", 0, runs.count { it == ROW })
        }
    }

    /** A menu opened under the earlier text cannot act on the list that replaced it, even when its row is unchanged. */
    @Test
    fun aMenuOpenedUnderTheEarlierTextIsRefused() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            openSearch("Return")
            val row = "chat.row.${fixture.rows.first().groupIdHex}"
            composeRule.onNodeWithTag(row).performSemanticsAction(SemanticsActions.OnLongClick) { it() }
            val select =
                composeRule
                    .onNodeWithTag(SELECT_ACTION)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action
            type("Return c")
            composeRule.runOnIdle { requireNotNull(select).invoke() }
            composeRule.onAllNodesWithTag(SELECTION_BAR).assertCountEquals(0)
        }
    }

    /** A new message in one chat runs that chat's row and no other. */
    @Test
    fun aChangedPreviewRunsOnlyItsOwnRow() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            val runs =
                replaceRows(fixture) { rows ->
                    rows.map { row -> if (row == rows[2]) row.withNewMessage(row.activitySortAt) else row }
                }
            assertTrue("The chat screen presents the changed list", SCREEN in runs)
            assertEquals("Rows placed", CHANGED_ROW_RUNS, runs.count { it == PLACED_ROW })
            assertEquals("Rows of the list", CHANGED_ROW_RUNS, runs.count { it == ROW })
        }
    }

    /** A chat that moves to the top places every row once more and runs no other row's content. */
    @Test
    fun aChatMovingToTheTopRunsNoUnchangedRowContent() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            val runs =
                replaceRows(fixture) { rows ->
                    listOf(rows[3].withNewMessage(rows.first().activitySortAt + 1uL)) + (rows - rows[3])
                }
            assertTrue("The chat screen presents the changed list", SCREEN in runs)
            assertEquals("Rows placed", fixture.rows.size - 1 + CHANGED_ROW_RUNS, runs.count { it == PLACED_ROW })
            assertEquals("Rows of the list", CHANGED_ROW_RUNS, runs.count { it == ROW })
        }
    }

    /** A chat moving to the top while a finger holds another row's menu open leaves that menu open and usable. */
    @Test
    fun aHeldMenuTakesInputAfterAnotherChatMoves() {
        shell.withMountedShell(mutableStateOf(360.dp)) { fixture, _ ->
            val held = "chat.row.${fixture.rows[1].groupIdHex}"
            composeRule.onNodeWithTag(held).performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                moveBy(Offset.Zero)
            }
            assertFalse("The finger still owns the menu", menuTakesInput())

            replaceRows(fixture) { rows ->
                listOf(rows[3].withNewMessage(rows.first().activitySortAt + 1uL)) + (rows - rows[3])
            }

            assertTrue("The menu takes input with the finger still down", menuTakesInput())
            composeRule.onNodeWithTag(held).performTouchInput { up() }
            shell.settle()
            composeRule.onNodeWithTag(SELECT_ACTION).performClick()
            shell.settle()
            composeRule.onNodeWithTag(held).assertIsSelected()
        }
    }

    /** Whether the window of the open row menu can take focus, which its buttons and keys need. */
    private fun menuTakesInput(): Boolean {
        val root = composeRule.onNodeWithTag(SELECT_ACTION).fetchSemanticsNode().root as ViewRootForTest
        val window = root.view.rootView.layoutParams as WindowManager.LayoutParams
        return window.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
    }

    /** Publishes [change] of the fixture's rows and returns every composable that ran for it. */
    private fun replaceRows(
        fixture: ReturnFixture,
        change: (List<ChatListRowFfi>) -> List<ChatListRowFfi>,
    ): List<String> =
        composableRuns {
            composeRule.runOnIdle { fixture.activeWindow.replaceRows(change(fixture.rows)) }
            shell.awaitCondition {
                composeRule.onAllNodesWithText(CHANGED_TITLE, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            shell.settle()
        }

    private fun ChatListRowFfi.withNewMessage(sortAt: ULong) =
        copy(
            // The fixture's window presents no preview text, so the title shows that the change arrived.
            title = CHANGED_TITLE,
            groupName = CHANGED_TITLE,
            lastMessage = StateRecords.chatListPreview(messageIdHex = "ab".repeat(32), plaintext = "A new message"),
            activitySortAt = sortAt,
        )

    /** Opens global search and enters [query], leaving its results settled. */
    private fun openSearch(query: String) {
        composeRule
            .onNodeWithContentDescription(composeRule.activity.getString(R.string.chat_list_search_open))
            .performClick()
        shell.settle()
        type(query)
        shell.settle()
    }

    /** Replaces the search text and returns every composable that ran for it. */
    private fun type(query: String): List<String> =
        composableRuns {
            composeRule.onNodeWithTag("chats.searchField").performTextReplacement(query)
            shell.settle()
        }

    private companion object {
        val EXPANDED_WIDTH = 661.dp
        const val FRAME = "MainShell"
        const val SCREEN = "ChatsScreen"
        const val ROW = "ChatListRowContent"
        const val PLACED_ROW = "ChatListPlacedRow"

        /** The changed chat's item is published twice, so its own row runs twice. */
        const val CHANGED_ROW_RUNS = 2
        const val CHANGED_TITLE = "Changed chat"
        const val CONVERSATION = "ConversationScreen"
        const val SELECT_ACTION = "chat.action.Select"
        const val SELECTION_BAR = "chats.selectionControls"
    }
}
