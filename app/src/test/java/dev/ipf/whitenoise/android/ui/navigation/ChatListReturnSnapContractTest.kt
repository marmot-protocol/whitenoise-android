package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Returning from a conversation opened from the chat list through the production shell and chat screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w1280dp-h800dp-mdpi")
class ChatListReturnSnapContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()

    private val shell = MountedContractShell(composeRule)

    /**
     * A chat promoted beneath an unchanged pinned head while a scrolled reader was in a conversation is shown at the
     * top on return (#1313, #3280).
     */
    @Test
    fun aChatPromotedBeneathThePinsIsShownOnReturn() {
        val fixture =
            ReturnFixture(
                rowCount = ROW_COUNT,
                customizeRow = { index, row -> if (index == 0) row.copy(pinned = true, pinnedPosition = 0u) else row },
            )
        shell.withMountedShell(mutableStateOf(COMPACT_WIDTH), fixture) { _, holder ->
            val head = fixture.rows.first().groupIdHex
            shell.awaitCondition { shown(head) }
            composeRule
                .onNodeWithTag(LIST_TAG)
                .performScrollToNode(hasTestTag("chat.row.${fixture.target.groupIdHex}"))
            shell.settle()
            assertTrue("the reader scrolled away from the head", !shown(head))

            shell.openTarget(fixture, holder)
            val promoted = fixture.rows[PROMOTED_INDEX].copy(activitySortAt = 1_000uL, updatedAt = 1_000uL)
            val others = fixture.rows.filterIndexed { index, _ -> index != PROMOTED_INDEX }
            // Native order: the pinned head, then the promoted chat above every other unpinned row.
            fixture.activeWindow.replaceRows(listOf(others.first(), promoted) + others.drop(1))
            val controller =
                holder.chatsController(ConversationTimelineTestIds.ACCOUNT_REF, fixture.appState.runtimeGeneration)
            // The hidden list keeps draining native rows and recomputes its order once it is visible again.
            shell.awaitCondition {
                controller.chatRows.firstOrNull { it.groupIdHex == promoted.groupIdHex }?.activitySortAt == 1_000uL
            }

            Espresso.pressBack()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            composeRule.onNodeWithTag("chat.row.${promoted.groupIdHex}").assertIsDisplayed()
            composeRule.onNodeWithTag("chat.row.$head").assertIsDisplayed()
            assertEquals("the pinned head stays first", head, controller.items.first().id)
            assertEquals("the promoted chat leads the unpinned rows", promoted.groupIdHex, controller.items[1].id)
        }
    }

    /** Whether the row of chat [groupIdHex] is composed in the list. */
    private fun shown(groupIdHex: String): Boolean {
        val rows = composeRule.onAllNodesWithTag("chat.row.$groupIdHex").fetchSemanticsNodes()
        return rows.isNotEmpty()
    }

    private companion object {
        val COMPACT_WIDTH = 660.dp
        const val ROW_COUNT = 30
        const val PROMOTED_INDEX = 12
        const val LIST_TAG = "chats.list"
    }
}
