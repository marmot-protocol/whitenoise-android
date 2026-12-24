package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Issue #5901: the first chats to fill an empty Chats screen take a tap on their first composed
 * frame, while a real reorder of visible chats still drops taps until its rows settle (#1828).
 * Every test mounts the production screen and holds the animation clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListFirstRowsInputCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val openedIds = mutableListOf<String>()
    private var controller: ChatsController? = null

    /** Ends the controller's work before the next test. */
    @After fun clearController() {
        composeRule.mainClock.autoAdvance = true
        composeRule.runOnIdle { controller?.onCleared() }
    }

    /** The tap lands on a row below the head in the frame that first shows it. */
    @Test fun aRowInTheFirstPopulatedFrameOpensItsOwnChat() {
        val controller = mountEmptyChats()
        publishFirstRows(controller)
        composeRule.mainClock.advanceTimeByFrame()

        tap(ROW_IDS[2])

        composeRule.runOnIdle { assertEquals(listOf(ROW_IDS[2]), openedIds) }
    }

    /** The first row is the new list head, which the head reorder guard watches. */
    @Test fun theHeadInTheFirstPopulatedFrameOpensItsOwnChat() {
        val controller = mountEmptyChats()
        publishFirstRows(controller)
        composeRule.mainClock.advanceTimeByFrame()

        tap(ROW_IDS.first())

        composeRule.runOnIdle { assertEquals(listOf(ROW_IDS.first()), openedIds) }
    }

    /** A finger already down on the empty screen never chose the chat that appears beneath it. */
    @Test fun aPressBegunOnTheEmptyScreenOpensNoChat() {
        val controller = mountEmptyChats()
        val press = Offset(x = 180f, y = 420f)
        composeRule.onRoot().performTouchInput { down(press) }
        publishFirstRows(controller)
        composeRule.mainClock.advanceTimeByFrame()
        assertTrue("the press must be over a chat", ROW_IDS.any { rowBounds(it).contains(press) })

        composeRule.onRoot().performTouchInput { up() }

        composeRule.runOnIdle { assertEquals(emptyList<String>(), openedIds) }
    }

    /** Rows crossing on screen drop the tap, and the settled list opens the chat that is tapped. */
    @Test fun aReorderAfterTheFirstRowsKeepsTheGuardUntilItSettles() {
        val controller = mountEmptyChats()
        publishFirstRows(controller)
        composeRule.mainClock.advanceTimeByFrame()
        val promoted = ROW_IDS.last()
        val settledTop = rowBounds(ROW_IDS.first()).top

        promote(controller, promoted)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertNotEquals("the promoted chat must still be moving", settledTop, rowBounds(promoted).top)
        tap(promoted)
        tap(ROW_IDS[1])
        composeRule.runOnIdle { assertEquals("a moving row opened a chat", emptyList<String>(), openedIds) }

        composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + 500L)
        assertEquals("the promoted chat must settle at the head", settledTop, rowBounds(promoted).top)
        tap(ROW_IDS[1])
        composeRule.runOnIdle { assertEquals(listOf(ROW_IDS[1]), openedIds) }
    }

    /** A press on a first row that a reorder then moves is cancelled rather than sent to its neighbour. */
    @Test fun aReorderDuringAPressOnTheFirstRowsOpensNoChat() {
        val controller = mountEmptyChats()
        publishFirstRows(controller)
        composeRule.mainClock.advanceTimeByFrame()
        val press = rowBounds(ROW_IDS[1]).center
        composeRule.onRoot().performTouchInput { down(press) }

        promote(controller, ROW_IDS.last())
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().performTouchInput { up() }

        composeRule.runOnIdle { assertEquals(emptyList<String>(), openedIds) }
    }

    /** Mounts Chats for an account whose local list is ready and empty, then holds the clock. */
    private fun mountEmptyChats(): ChatsController {
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT, ACCOUNT_HEX)),
            )
        val controller =
            ChatsController(
                appState = appState,
                initialAccountRef = ACCOUNT,
                memberSnapshotLoader = { _, _ -> emptyList() },
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        accountRef = ACCOUNT,
                        activeAccountIdHex = ACCOUNT_HEX,
                        rows = emptyList(),
                        groups = emptyList(),
                        memberIds = emptyList(),
                        profiles = emptyList(),
                    ),
            ).also { this.controller = it }
        appState.attachChatsController(controller)
        composeRule.setUiOtherContent {
            Surface {
                ChatsScreen(
                    appState = appState,
                    controller = controller,
                    onOpenSettings = {},
                    onOpenGroup = { item, _, _, _ -> openedIds += item.group.groupIdHex },
                )
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.chat_rows_no_chats_title)).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        return controller
    }

    /** Publishes every first row to the controller without composing any of them. */
    private fun publishFirstRows(controller: ChatsController) {
        composeRule.runOnUiThread {
            ROW_IDS.forEachIndexed { index, id ->
                controller.applyChatListRow(row(id, sortAt = (ROW_IDS.size - index).toULong()))
            }
        }
        awaitOrder(controller, ROW_IDS)
        composeRule.onNodeWithTag(rowTag(ROW_IDS.first())).assertDoesNotExist()
    }

    /** Gives [id] the newest activity, which moves it to the head on the next frame. */
    private fun promote(
        controller: ChatsController,
        id: String,
    ) {
        composeRule.runOnUiThread { controller.applyChatListRow(row(id, sortAt = 100uL)) }
        awaitOrder(controller, listOf(id) + (ROW_IDS - id))
    }

    /** Waits for the controller to publish [ids] in order while the frame clock stays held. */
    private fun awaitOrder(
        controller: ChatsController,
        ids: List<String>,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            // The controller publishes on Android Main, which runs apart from the held frame clock.
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            controller.items.map { it.id } == ids
        }
        composeRule.runOnIdle { }
    }

    /** Sends one complete tap to the visible row for [id] without advancing the clock. */
    private fun tap(id: String) {
        composeRule.onNodeWithTag(rowTag(id)).assertIsDisplayed().performTouchInput { click() }
    }

    /** Current bounds of the row for [id], including any placement motion. */
    private fun rowBounds(id: String) = composeRule.onNodeWithTag(rowTag(id)).fetchSemanticsNode().boundsInRoot

    /** Test tag the chat list puts on each row. */
    private fun rowTag(id: String) = "chat.row.$id"

    /** A minimal stable group row ordered by [sortAt]. */
    private fun row(
        id: String,
        sortAt: ULong,
    ): ChatListRowFfi =
        UiOtherFixtures.chatListRow(id, "Chat ${id.first()}").copy(
            groupName = "Chat ${id.first()}",
            conversationCreatedAt = 1uL,
            activitySortAt = sortAt,
            updatedAt = sortAt,
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    private companion object {
        const val ACCOUNT = "account"
        val ACCOUNT_HEX = "a".repeat(64)
        val ROW_IDS = List(6) { index -> (index + 1).toString().repeat(64) }
    }
}
