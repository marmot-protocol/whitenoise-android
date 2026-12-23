package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.composableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Typing in global search composes the field and the results, not the app frame or unchanged rows (#5951). */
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
        const val CONVERSATION = "ConversationScreen"
        const val SELECT_ACTION = "chat.action.Select"
        const val SELECTION_BAR = "chats.selectionControls"
    }
}
