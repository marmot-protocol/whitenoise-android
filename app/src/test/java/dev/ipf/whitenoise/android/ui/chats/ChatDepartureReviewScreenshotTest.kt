package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.noChatRowActions
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatDepartureReviewScreenshotTest : ShotsComposeTest() {
    /** The actual bulk review renders every same-named destination and the captured actor. */
    @Test fun bulkDepartureNamesEachCapturedGroupAndActor() {
        val state = emptyAppState()
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        val items =
            listOf("garden-one", "garden-two").map {
                chatListItemFromProjection(chatRow(it).copy(title = "Garden club", groupName = "Garden club"))
            }
        val request = PendingChatDeparture(items, controller, state, GroupTitleCopy.Default)
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatDepartureBatchDialog(request, state, controller, ChatDepartureActions(onDismiss = {}))
            }
        }
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onAllNodesWithText("Garden club").assertCountEquals(2)
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_departure_bulk_review_light.png")
    }

    /** A selection with a direct chat still received says that chat is forgotten on this device, not only left. */
    @Test fun bulkDepartureWithReceivingDirectChatNamesTheForget() {
        val state = emptyAppState()
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        val dm =
            chatListItemFromProjection(
                chatRow("dm-one").copy(
                    title = "Alice",
                    groupName = "Alice",
                    conversationKind = ChatConversationKindFfi.DIRECT,
                ),
            ).copy(actions = noChatRowActions())
        val group =
            chatListItemFromProjection(chatRow("garden-one").copy(title = "Garden club", groupName = "Garden club"))
        val request = PendingChatDeparture(listOf(dm, group), controller, state, GroupTitleCopy.Default)
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatDepartureBatchDialog(request, state, controller, ChatDepartureActions(onDismiss = {}))
            }
        }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule
            .onNodeWithText(context.getString(R.string.chat_departure_forget_dm), substring = true)
            .assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_departure_bulk_forget_dm_light.png")
    }

    /** The actual final successor review keeps its actions reachable in large RTL AMOLED. */
    @Test fun successorReviewLargeRtlKeepsActorGroupAndCombinedAction() {
        val state = emptyAppState()
        val successor = AppGroupMemberRecordFfi("b".repeat(64), null, false)
        val decision = ChatDepartureDecision(ChatDepartureTarget("garden-one", "Garden club", false), listOf(successor))
        val ui =
            ChatDepartureUi().apply {
                this.decision = decision
                selected = successor
            }
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                ChatDepartureSuccessor(ui, state, ACCOUNT_REF)
            }
        }
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onNodeWithTag("group.members.review.destination").assertExists()
        composeRule.onNodeWithTag("group.members.review.member").assertExists()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onNodeWithText(context.getString(R.string.group_action_transfer_and_leave)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
        composeRule
            .onRoot()
            .captureRoboImage("src/test/snapshots/group_departure_successor_review_amoled_large_rtl.png")
        composeRule.onNodeWithContentDescription("Public key (hex), ${successor.memberIdHex}").assertDoesNotExist()
        composeRule.onAllNodesWithText(successor.memberIdHex, substring = true).assertCountEquals(0)
        // At twice the font size the member and the group don't fit on screen together, so reach each one.
        composeRule.onNodeWithText("Unknown").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Garden club").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.group_action_transfer_and_leave)).assertIsDisplayed()
        composeRule
            .onRoot()
            .captureRoboImage("src/test/snapshots/group_departure_successor_identity_amoled_large_rtl.png")
    }
}
