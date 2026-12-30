package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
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
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.noChatRowActions
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatDepartureReviewScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The actual bulk review renders every same-named destination and the captured actor. */
    @Test fun bulkDepartureNamesEachCapturedGroupAndActor() {
        val items =
            listOf("garden-one", "garden-two").map {
                chatListItemFromProjection(chatRow(it).copy(title = "Garden club", groupName = "Garden club"))
            }
        renderBulkDeparture(items)
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onAllNodesWithText("Garden club").assertCountEquals(2)
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_departure_bulk_review_light.png")
    }

    /** A selection with a direct chat still received says that chat is forgotten on this device, not only left. */
    @Test fun bulkDepartureWithReceivingDirectChatNamesTheForget() {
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
        renderBulkDeparture(listOf(dm, group))
        composeRule
            .onNodeWithText(context.getString(R.string.chat_departure_forget_dm), substring = true)
            .assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_departure_bulk_forget_dm_light.png")
    }

    /** The question draws a direct chat's initials on the same color as its row behind it, in the light theme. */
    @Test fun directChatKeepsItsRowColorLight() {
        renderDirectChatDepartureOverItsRow(darkTheme = false)
        captureScreenRoboImage("src/test/snapshots/group_departure_direct_chat_row_color_light.png")
    }

    /** The question draws a direct chat's initials on the same color as its row behind it, in the dark theme. */
    @Test fun directChatKeepsItsRowColorDark() {
        renderDirectChatDepartureOverItsRow(darkTheme = true)
        captureScreenRoboImage("src/test/snapshots/group_departure_direct_chat_row_color_dark.png")
    }

    /** Bulk leave and group details use the same official account identity when choosing a successor. */
    @Test fun bulkSuccessorShowsTheRosterBadge() {
        val state = emptyAppState()
        val support = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        state.profiles.npubs.put(support, SupportContact.NPUB)
        val members =
            listOf(
                AppGroupMemberRecordFfi(support, null, false),
                AppGroupMemberRecordFfi("b".repeat(64), null, false),
            )
        val target = ChatDepartureTarget("garden-one", "Garden club", false)
        val ui = ChatDepartureUi().apply { decision = ChatDepartureDecision(target, members) }
        composeRule.setFeatureShotContent { ChatDepartureSuccessor(ui, state, ACCOUNT_REF) }
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertIsDisplayed()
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
        composeRule.setFeatureShotContent(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
            ChatDepartureSuccessor(ui, state, ACCOUNT_REF)
        }
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onNodeWithTag("group.members.review.destination").assertExists()
        composeRule.onNodeWithTag("group.members.review.member").assertExists()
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

    private fun renderBulkDeparture(items: List<ChatListItem>) {
        val state = emptyAppState()
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        val request = PendingChatDeparture(items, controller, state, GroupTitleCopy.Default)
        composeRule.setFeatureShotContent {
            ChatDepartureBatchDialog(request, state, controller, ChatDepartureActions(onDismiss = {}))
        }
    }

    /** Asks about leaving a direct chat without a picture while its chat row stays visible behind the question. */
    private fun renderDirectChatDepartureOverItsRow(darkTheme: Boolean) {
        val state = emptyAppState()
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        val source = PresentationSourceFfi.PEER_FALLBACK
        val item =
            chatListItemFromProjection(
                chatRow("33".repeat(32)).copy(
                    title = "",
                    groupName = "",
                    conversationKind = ChatConversationKindFfi.DIRECT,
                ),
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal("Maya"),
                    avatar = SelectedAvatarFfi.Placeholder("placeholder-key", source),
                    titleSource = source,
                    avatarSource = source,
                    peerId = "22".repeat(32),
                    resolution = PresentationResolutionFfi.CACHED,
                ),
                null,
                activeAccountIdHex = "11".repeat(32),
            ).copy(actions = noChatRowActions())
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        val request = PendingChatDeparture(listOf(item), controller, state, GroupTitleCopy.Default)
        composeRule.setFeatureShotContent(darkTheme = darkTheme) {
            Surface(Modifier.fillMaxSize()) {
                ChatRow(item = item, appState = state, onClick = {}, onOpenProfile = {})
            }
            ChatDepartureBatchDialog(request, state, controller, ChatDepartureActions(onDismiss = {}))
        }
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
    }
}
