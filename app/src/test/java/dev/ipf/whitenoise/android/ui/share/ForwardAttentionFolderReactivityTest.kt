package dev.ipf.whitenoise.android.ui.share

import android.os.Looper
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.BlockListMirror
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessagePickerContent
import dev.ipf.whitenoise.android.ui.conversation.messages.PickerStateListener
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** New category rules must update a mounted forward picker as its authoritative rows change. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ForwardAttentionFolderReactivityTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test fun unreadMentionFolderTracksReadPinAndDirectStateWithoutRemounting() {
        val appState = emptyAppState(profiles = mutableMapOf(PEER_B to profile("Person B")))
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        seedAttentionChats(controller, ACCOUNT_REF, ACCOUNT_HEX)
        appState.attachChatsController(controller)
        val folder =
            createAttentionFolder(
                appState,
                ACCOUNT_REF,
                ChatFolderRule(unreadMentionsOnly = true, directChatsOnly = true, pinnedOnly = true),
            )
        val mentioned = attentionRow(GROUP_B)
        try {
            renderPicker(appState)
            val chip = composeRule.onNodeWithTag("destination.filter.${folder.id}")
            val filterTag = "destination.filter.${folder.id}"
            composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(filterTag))
            composeRule.onNodeWithTag(filterTag).performClick().assertIsSelected()
            // The folder pill remains available while its visible chat membership changes.
            val excludedRows =
                listOf(
                    mentioned.copy(unreadMention = false, unreadMentionCount = 0uL), // ordinary unread
                    mentioned.copy(
                        hasUnread = false,
                        unreadCount = 0uL,
                        unreadMention = false,
                        unreadMentionCount = 0uL,
                    ),
                    mentioned.copy(
                        hasUnread = false,
                        unreadCount = 0uL,
                        unreadMention = false,
                        unreadMentionCount = 0uL,
                        manuallyMarkedUnread = true,
                    ),
                    mentioned.copy(pinned = false),
                    mentioned.copy(conversationKind = ChatConversationKindFfi.GROUP),
                )
            excludedRows.forEach { excluded ->
                publishAndAwaitRevision(controller, excluded)
                chip.assertExists()
                composeRule.onNodeWithText("Person B").assertDoesNotExist()
                composeRule.onNodeWithTag(filterTag).assertIsSelected()
                publishAndAwaitRevision(controller, mentioned)
                chip.assertExists()
                composeRule.onNodeWithText("Person B").assertExists()
            }
        } finally {
            cleanUp(appState, listOf(controller))
        }
    }

    @Test
    @Suppress("LongMethod") // One fixture owns both accounts, controller cleanup, and row assertions.
    fun accountSwitchUsesTheDestinationUnreadMentionsForTheSameChatIds() {
        val otherAccountRef = "bob"
        val otherAccountHex = "d0".repeat(32)
        val appState =
            emptyAppState(
                profiles = mutableMapOf(PEER_A to profile("Person A"), PEER_B to profile("Person B")),
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(otherAccountRef, otherAccountHex)),
            )
        val activeController = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        seedAttentionChats(activeController, ACCOUNT_REF, ACCOUNT_HEX)
        appState.attachChatsController(activeController)
        val folders =
            listOf(ACCOUNT_REF, otherAccountRef).associateWith { owner ->
                createAttentionFolder(appState, owner, ChatFolderRule(unreadMentionsOnly = true))
            }
        var destinationController: ChatsController? = null
        var selectedOwner: String? = null
        try {
            renderPicker(
                appState,
                onPickerStateChanged = { owner, _, _ -> selectedOwner = owner },
                controllerFactory = { state ->
                    ChatsController(state, otherAccountRef) { _, _ -> emptyList() }.also { destinationController = it }
                },
                controllerBinder = { controller, owner ->
                    seedAttentionChats(controller, owner, otherAccountHex, hasMention = false)
                },
            )
            val activeChip = composeRule.onNodeWithTag("destination.filter.${folders.getValue(ACCOUNT_REF).id}")
            val destinationChip =
                composeRule.onNodeWithTag("destination.filter.${folders.getValue(otherAccountRef).id}")
            scrollToFolder(folders.getValue(ACCOUNT_REF).id)
            activeChip.assertExists()
            composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG).performClick()
            composeRule.onNodeWithText(otherAccountRef).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                selectedOwner == otherAccountRef && destinationController != null
            }
            activeChip.assertDoesNotExist()
            scrollToFolder(folders.getValue(otherAccountRef).id)
            destinationChip.assertExists()
            destinationChip.performClick().assertIsSelected()
            composeRule.onNodeWithText("Person A").assertDoesNotExist()
            composeRule.onNodeWithText("Person B").assertDoesNotExist()
            val destination = requireNotNull(destinationController)
            publishAndAwaitRevision(destination, attentionRow(GROUP_A), otherAccountRef)
            destinationChip.assertIsSelected()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("Person A").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Person A").assertExists()
            composeRule.onNodeWithText("Person B").assertDoesNotExist()
            publishAndAwaitRevision(destination, attentionRow(GROUP_B), otherAccountRef)
            destinationChip.assertIsSelected()
            composeRule.onNodeWithText("Person A").assertExists()
            composeRule.onNodeWithText("Person B").assertExists()
            activeChip.assertDoesNotExist()
            composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG).performClick()
            composeRule.onNodeWithText(ACCOUNT_REF).performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { selectedOwner == ACCOUNT_REF }
            scrollToFolder(folders.getValue(ACCOUNT_REF).id)
            activeChip.assertExists()
            destinationChip.assertDoesNotExist()
        } finally {
            cleanUp(appState, listOfNotNull(activeController, destinationController))
        }
    }

    private fun scrollToFolder(folderId: String) {
        composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag("destination.filter.$folderId"))
    }

    private fun seedAttentionChats(
        controller: ChatsController,
        ownerRef: String,
        ownerHex: String,
        hasMention: Boolean = true,
    ) {
        listOf(GROUP_A to PEER_A, GROUP_B to PEER_B).forEach { (groupId, peerId) ->
            controller.applyLocalDirectChat(groupId, ownerHex, peerId)
            controller.publishRow(
                attentionRow(groupId).copy(
                    unreadMention = hasMention,
                    unreadMentionCount = if (hasMention) 1uL else 0uL,
                ),
                ownerRef,
            )
        }
    }

    private fun createAttentionFolder(
        appState: WhiteNoiseAppState,
        ownerRef: String,
        rule: ChatFolderRule,
    ) = appState.chatFolderPreferences.let { store ->
        store.clearAllForAccount(ownerRef)
        store.foldersFor(ownerRef)
        requireNotNull(
            store.commitFolderDraft(
                accountRef = ownerRef,
                folderId = null,
                name = "$ownerRef mentions",
                description = "",
                manualChatIds = emptySet(),
                rule = rule,
            ),
        )
    }

    private fun renderPicker(
        appState: WhiteNoiseAppState,
        onPickerStateChanged: PickerStateListener = { _, _, _ -> },
        controllerFactory: (WhiteNoiseAppState) -> ChatsController = { ChatsController(it) },
        controllerBinder: suspend (ChatsController, String) -> Unit = { _, _ -> },
    ) {
        composeRule.setUiOtherContent {
            Surface {
                ForwardMessagePickerContent(
                    appState = appState,
                    messageCount = 1,
                    attachmentCount = 0,
                    originGroupIdHex = "ff".repeat(32),
                    sourceAccountRef = ACCOUNT_REF,
                    onDismiss = {},
                    onForward = { _, _ -> true },
                    onPickerStateChanged = onPickerStateChanged,
                    controllerFactory = controllerFactory,
                    controllerBinder = controllerBinder,
                )
            }
        }
    }

    private fun cleanUp(
        appState: WhiteNoiseAppState,
        controllers: List<ChatsController>,
    ) {
        composeRule.runOnIdle {
            appState.accounts.forEach { appState.chatFolderPreferences.clearAllForAccount(it.label) }
            appState.attachChatsController(null)
            controllers.forEach(ChatsController::onCleared)
        }
    }

    /** Wait for the production controller's debounced publication rather than racing its next frame. */
    private fun publishAndAwaitRevision(
        controller: ChatsController,
        row: ChatListRowFfi,
        accountRef: String = ACCOUNT_REF,
    ) {
        var previousRevision = 0L
        composeRule.runOnIdle {
            previousRevision = controller.forwardTargetsRevision
            controller.publishRow(row, accountRef)
            val blocks = BlockListMirror().apply { install(BlockListSnapshotFfi(0uL, emptyList()), accountRef) }
            val target = controller.forwardTargets(blocks).first { it.id == row.groupIdHex }
            val published = requireNotNull(target.projection)
            assertEquals(row.hasUnread, published.hasUnread)
            assertEquals(row.unreadMention, published.unreadMention)
            assertEquals(row.pinned, published.pinned)
            assertEquals(row.conversationKind, published.conversationKind)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            // Compose's frame clock does not advance the controller's Android Handler delay.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            controller.forwardTargetsRevision > previousRevision
        }
    }

    /** Use the ordered native stream reducer with a complete authoritative read watermark. */
    private fun ChatsController.publishRow(
        row: ChatListRowFfi,
        ownerAccountRef: String = ACCOUNT_REF,
    ) {
        applyChatListSubscriptionUpdate(
            accountRef = ownerAccountRef,
            update = ChatListSubscriptionUpdateFfi.Row(row = row, trigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH),
        )
    }

    private fun attentionRow(groupId: String): ChatListRowFfi =
        chatRow(groupId).copy(
            hasUnread = true,
            unreadCount = 1uL,
            unreadMention = true,
            unreadMentionCount = 1uL,
            pinned = true,
            lastReadTimelineAt = 0uL,
            lastReadMessageIdHex = "00".repeat(32),
        )
}
