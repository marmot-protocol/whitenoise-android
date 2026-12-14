package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.chats.BulkLeaveResultContent
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureActions
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureBatchDialog
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureBatchResult
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureOutcome
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureTarget
import dev.ipf.whitenoise.android.ui.chats.ChatListBulkArchiveAction
import dev.ipf.whitenoise.android.ui.chats.ChatListSelectionControls
import dev.ipf.whitenoise.android.ui.chats.captureBulkLeaveKeepHistory
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for bulk leave-and-keep-history controls, review, and mixed result dialog (#5157). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListBulkLeaveScreenshotTest : ShotsComposeTest() {
    @Test
    fun selectionBarWithLeaveGroupsLight() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            ShotsTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ChatListSelectionControls(
                        count = 3,
                        archiveAction = ChatListBulkArchiveAction.Archive,
                        actionsEnabled = true,
                        allVisibleSelected = false,
                        showMarkRead = true,
                        showMarkUnread = false,
                        showMovePinnedUp = false,
                        showMovePinnedDown = false,
                        onArchive = {},
                        onDelete = {},
                        onAddToFolder = {},
                        onMarkRead = {},
                        onMarkUnread = {},
                        onMovePinned = {},
                        onSelectAll = {},
                        onDeselectAll = {},
                        deleteLabel = context.getString(R.string.leave_and_delete),
                        leaveLabel = context.getString(R.string.chats_leave_groups_action),
                        onLeave = {},
                    )
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/bulk_leave_selection_bar_light.png")
    }

    @Test
    fun bulkLeaveReviewMixedLight() {
        val state = emptyAppState()
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        val self = AppGroupMemberRecordFfi("1".repeat(64), null, true)
        val peer = AppGroupMemberRecordFfi("2".repeat(64), null, false)
        val items =
            listOf(
                chatListItemFromProjection(
                    chatRow("g1").copy(title = "Book club", groupName = "Book club"),
                    activeAccountIdHex = self.memberIdHex,
                    members = listOf(self, peer),
                ),
                chatListItemFromProjection(
                    chatRow("g2").copy(title = "Weekend hikes", groupName = "Weekend hikes"),
                    activeAccountIdHex = self.memberIdHex,
                    members = listOf(self, peer),
                ),
                chatListItemFromProjection(
                    chatRow("g3").copy(title = "Solo notes", groupName = "Solo notes"),
                    activeAccountIdHex = self.memberIdHex,
                    members = listOf(self),
                ),
                chatListItemFromProjection(
                    chatRow("g4").copy(title = "Exiting club", groupName = "Exiting club", leaveRequestPending = true),
                    activeAccountIdHex = self.memberIdHex,
                    members = listOf(self, peer),
                ),
            )
        val request = requireNotNull(captureBulkLeaveKeepHistory(items, controller, state, GroupTitleCopy.Default))
        composeRule.setContent {
            ShotsTheme {
                ChatDepartureBatchDialog(request, state, controller, ChatDepartureActions(onDismiss = {}))
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/bulk_leave_review_mixed_light.png")
    }

    @Test
    fun bulkLeaveResultMixedAmoledLargeRtl() {
        val targets =
            listOf(
                ChatDepartureTarget("g1", "Book club", isDm = false),
                ChatDepartureTarget("g2", "Exiting club", isDm = false),
                ChatDepartureTarget("g3", "Core team", isDm = false),
                ChatDepartureTarget("g4", "Solo notes", isDm = false),
            )
        val result =
            ChatDepartureBatchResult(
                outcomes =
                    mapOf(
                        "g1" to ChatDepartureOutcome.COMPLETED,
                        "g2" to ChatDepartureOutcome.PENDING,
                        "g3" to ChatDepartureOutcome.BLOCKED,
                        "g4" to ChatDepartureOutcome.BLOCKED,
                    ),
                blockReasons =
                    mapOf(
                        "g3" to BulkLeaveBlockReason.SOLE_ADMIN,
                        "g4" to BulkLeaveBlockReason.SOLE_MEMBER,
                    ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                WhiteNoiseAlertDialog(
                    onDismissRequest = {},
                    title = { Text(stringResource(R.string.chats_leave_groups_action)) },
                    text = { BulkLeaveResultContent(result, targets, emptyMap()) },
                    confirmButton = {},
                    dismissButton = { TextButton(onClick = {}) { Text(stringResource(R.string.close)) } },
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/bulk_leave_result_mixed_amoled_large_rtl.png")
    }
}
