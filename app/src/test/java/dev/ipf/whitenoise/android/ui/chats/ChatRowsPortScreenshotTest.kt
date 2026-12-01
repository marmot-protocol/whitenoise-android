package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListDraftPreviewFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real production rows with local synthetic projections; no live messages, keys, identities or network images. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRowsPortScreenshotTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Conflicting stream frames keep the invitation identifiable even with a selected message. */
    @Test fun checkingInvitationLight() = captureCheckingInvitation(dark = false)

    @Test fun checkingInvitationDark() = captureCheckingInvitation(dark = true)

    /** A native disband observation remains visible when the group confirmation stream is stale. */
    @Test
    fun terminalRowBeforeGroupConfirmation() {
        val state = ChatRowPortFixtures.state(context)
        val base = ChatRowPortFixtures.item()
        val item =
            base.copy(
                inviteConfirmationUnresolved = true,
                selectedPreview = SelectedChatPreviewFfi.Message,
                projection = checkNotNull(base.projection).copy(lifecycleState = GroupLifecycleStateFfi.DISBANDED),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                Surface(Modifier.fillMaxSize()) {
                    ChatRow(item = item, appState = state, onClick = {}, onOpenProfile = {})
                }
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.checking_invitation)).assertDoesNotExist()
        composeRule.onNodeWithText(ChatRowPortFixtures.PREVIEW).assertExists()
        val snapshotPath = "src/test/snapshots/chat_row_terminal_before_invite_confirmation_dark.png"
        composeRule.onRoot().captureRoboImage(snapshotPath)
    }

    private fun captureCheckingInvitation(dark: Boolean) {
        val state = ChatRowPortFixtures.state(context)
        val base = ChatRowPortFixtures.item()
        val item = base.copy(inviteConfirmationUnresolved = true, selectedPreview = SelectedChatPreviewFfi.Message)
        val savedDraft = ChatListDraftPreviewFfi("Saved draft", false, 0uL, null)
        val draftItem =
            base.copy(
                group = base.group.copy(groupIdHex = "b".repeat(64)),
                inviteConfirmationUnresolved = true,
                selectedPreview = SelectedChatPreviewFfi.Draft(savedDraft),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface(Modifier.fillMaxSize()) {
                    Column {
                        listOf(item, draftItem).forEach { row ->
                            ChatRow(item = row, appState = state, onClick = {}, onOpenProfile = {})
                        }
                    }
                }
            }
        }
        composeRule.onAllNodesWithText(context.getString(R.string.checking_invitation)).assertCountEquals(2)
        composeRule.onNodeWithText("Saved draft").assertDoesNotExist()
        composeRule.onNodeWithText(ChatRowPortFixtures.PREVIEW).assertDoesNotExist()
        val theme = if (dark) "dark" else "light"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_row_checking_invitation_$theme.png")
    }

    /** Expiry hides the selected message while preserving the chat, unread badge, and native row selection. */
    @Test
    fun expiredSelectedMessagePreview() {
        val state = ChatRowPortFixtures.state(context)
        val original = ChatRowPortFixtures.item(unread = true)
        val projection = checkNotNull(original.projection)
        val row =
            original.copy(
                selectedPreview = SelectedChatPreviewFfi.Message,
                projection =
                    projection.copy(
                        lastMessage =
                            checkNotNull(projection.lastMessage).copy(
                                retentionSeconds = 30uL,
                                retentionExpiresAt = 1uL,
                            ),
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.fillMaxSize()) {
                    Column {
                        ChatRow(item = row, appState = state, onClick = {}, onOpenProfile = {})
                    }
                }
            }
        }
        composeRule.onNodeWithText(ChatRowPortFixtures.PREVIEW).assertDoesNotExist()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_row_expired_selected_preview.png")
    }

    /** The accepted-pending chat-list row replaces its sending clock with the delivered check. */
    @Test
    fun acceptedPendingRowTransitionsFromSendingToSent() {
        val state = ChatRowPortFixtures.state(context)
        val row = mutableStateOf(ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.PENDING))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.fillMaxSize()) {
                    Column {
                        ChatRow(item = row.value, appState = state, onClick = {}, onOpenProfile = {})
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.sending)).assertExists()
        composeRule.runOnIdle {
            row.value = ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.DELIVERED)
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.sending)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.sent)).assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_row_accepted_pending_delivered_light.png")
    }

    /** The last coherent pinned DM and group remain on screen while an incomplete window reopens. */
    @Test fun retainedChatsDuringWindowRecoveryLight() = captureRetainedChats(dark = false)

    @Test fun retainedChatsDuringWindowRecoveryDark() = captureRetainedChats(dark = true)

    private fun captureRetainedChats(dark: Boolean) {
        val state = ChatRowPortFixtures.state(context)
        val dmBase = ChatRowPortFixtures.item(pinned = true, preview = "Last confirmed direct message")
        val groupBase = ChatRowPortFixtures.item(preview = "Last confirmed group message")
        val dm =
            dmBase.copy(
                group = dmBase.group.copy(groupIdHex = "a".repeat(64), name = "Pinned DM"),
                projection =
                    checkNotNull(dmBase.projection).copy(
                        groupIdHex = "a".repeat(64),
                        title = "Pinned DM",
                        groupName = "Pinned DM",
                        conversationKind = ChatConversationKindFfi.DIRECT,
                    ),
            )
        val group =
            groupBase.copy(
                group = groupBase.group.copy(groupIdHex = "b".repeat(64), name = "Active group"),
                projection =
                    checkNotNull(groupBase.projection).copy(
                        groupIdHex = "b".repeat(64),
                        title = "Active group",
                        groupName = "Active group",
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface(Modifier.fillMaxSize()) {
                    Column {
                        listOf(dm, group).forEach { item ->
                            ChatRow(item = item, appState = state, onClick = {}, onOpenProfile = {})
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithText("Pinned DM").assertExists()
        composeRule.onNodeWithText("Active group").assertExists()
        val theme = if (dark) "dark" else "light"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_list_recovery_retained_$theme.png")
    }

    /** Rows light. */
    @Test fun rowsLight() = capture("chat_rows_port_light")

    /** Rows dark. */
    @Test fun rowsDark() = capture("chat_rows_port_dark", dark = true)

    /** Rows amoled. */
    @Test fun rowsAmoled() = capture("chat_rows_port_amoled", dark = true, amoled = true)

    /** Rows large rtl. */
    @Test fun rowsLargeRtl() = capture("chat_rows_port_large_rtl", dark = true, largeRtl = true)

    /** Rows amoled high density. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun rowsAmoledHighDensity() = capture("chat_rows_port_amoled_xxhdpi", dark = true, amoled = true)

    /** Empty new chats light. */
    @Test fun emptyNewChatsLight() = capture("chat_rows_empty_light", empty = Empty.New)

    /** Empty unread dark. */
    @Test fun emptyUnreadDark() = capture("chat_rows_empty_unread_dark", dark = true, empty = Empty.Unread)

    @Test fun emptyArchivedLight() = capture("chat_rows_empty_archived_light", empty = Empty.Archived)

    @Test fun emptyArchivedDark() = capture("chat_rows_empty_archived_dark", dark = true, empty = Empty.Archived)

    /** The empty archived AMOLED fixture. */
    @Test
    fun emptyArchivedAmoled() {
        capture("chat_rows_empty_archived_amoled", dark = true, amoled = true, empty = Empty.Archived)
    }

    @Test
    fun emptyArchivedLargeRtl() {
        capture("chat_rows_empty_archived_large_rtl", dark = true, largeRtl = true, empty = Empty.Archived)
    }

    /** Empty search large rtl. */
    @Test
    fun emptySearchLargeRtl() {
        capture("chat_rows_empty_search_large_rtl", dark = true, largeRtl = true, empty = Empty.Search)
    }

    /** Production rows render native draft, invitation, and empty preview variants. */
    @Test
    fun nativePreviewStates() {
        val state = ChatRowPortFixtures.state(context)
        val draft =
            ChatRowPortFixtures.item().copy(
                selectedPreview =
                    SelectedChatPreviewFfi.Draft(
                        ChatListDraftPreviewFfi("Native draft", false, 0uL, null),
                    ),
            )
        val attachmentDraft =
            ChatRowPortFixtures.item().copy(
                selectedPreview =
                    SelectedChatPreviewFfi.Draft(
                        ChatListDraftPreviewFfi("", false, 2uL, ChatListAttachmentKindFfi.PHOTO),
                    ),
            )
        val invitation =
            ChatRowPortFixtures.item(pending = true).copy(selectedPreview = SelectedChatPreviewFfi.Invitation)
        val empty = ChatRowPortFixtures.item().copy(selectedPreview = SelectedChatPreviewFfi.Empty)
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Column {
                        listOf(draft, attachmentDraft, invitation, empty).forEach { row ->
                            ChatRow(row, state, onClick = {}, onOpenProfile = {})
                        }
                    }
                }
            }
        }

        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_rows_native_preview_states.png")
    }

    /** The five materially different real-row states share the same native ListItem text/gesture surface. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        empty: Empty? = null,
    ) {
        val state = ChatRowPortFixtures.state(context)
        val rows =
            listOf(
                ChatRowPortFixtures.item(unread = true),
                ChatRowPortFixtures.item(pinned = true, retentionSeconds = 86_400uL),
                ChatRowPortFixtures.item(membership = SelfMembershipFfi.REMOVED, unread = true),
                ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.FAILED),
                ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.PENDING),
                ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.DELIVERED),
                ChatRowPortFixtures.item(preview = "Selected chat"),
            )
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(
                    darkTheme = dark,
                    amoled = amoled,
                    fontScale = if (largeRtl) 2f else 1f,
                ) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                        when (empty) {
                            Empty.New -> EmptyChats(onCreate = {})
                            Empty.Unread -> ChatListNoResults(query = "", unreadFolderSelected = true)
                            Empty.Archived -> EmptyArchivedChats()
                            Empty.Search -> ChatListNoResults(query = "unmatched", unreadFolderSelected = false)
                            null ->
                                Column {
                                    rows.forEachIndexed { index, row ->
                                        ChatRow(
                                            item = row,
                                            appState = state,
                                            onClick = {},
                                            onOpenProfile = {},
                                            isMuted = index == 1,
                                            selectionMode = index == rows.lastIndex,
                                            selected = index == rows.lastIndex,
                                        )
                                    }
                                }
                        }
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private enum class Empty { New, Unread, Archived, Search }
}
