package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainMotionSource
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageActionKind
import dev.ipf.whitenoise.android.ui.conversation.messages.messageActionKinds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageMultiSelectCoverageTest {
    @Test
    fun longPressMenuOffersSelectEntry() {
        fun actions(canSelect: Boolean) =
            messageActionKinds(
                canReply = false,
                canEdit = false,
                canSelect = canSelect,
                canSelectText = false,
                canCopyText = false,
                canSpeak = false,
                canForward = false,
                canSave = false,
                canInfo = false,
            )

        assertEquals(listOf(MessageActionKind.Select), actions(canSelect = true))
        assertTrue(actions(canSelect = false).isEmpty())
    }

    /** Selection affordances belong to the revealed transcript and cannot expose a hidden notification route. */
    @Test
    fun conversationOwnsSelectionActionsAndBottomSelectionBar() {
        val screenSource = source("ConversationScreen.kt")
        val topBarSource = source("ConversationTopBar.kt")
        val bottomBarSource = source("ConversationBottomBar.kt")

        assertTrue(screenSource.contains("selectedMessages"))
        assertTrue(topBarSource.contains("MessageSelectionBar("))
        assertTrue(bottomBarSource.contains("MessageSelectionBottomBar("))
        assertTrue(screenSource.contains("batchCopyText(actionItems)"))
        assertTrue(screenSource.contains("batchForwardPayloads(actionItems)"))
        assertTrue(screenSource.contains("batchSelectionActionAvailability("))
        // Selection hides the jump controls one by one through their exit motion; pagination never adds an overlay.
        assertTrue(screenSource.contains("if (transcriptReadyToReveal)"))
        assertTrue(screenSource.contains("visible = !selectionMode && readAloudFollow.showResumeAction"))
        assertTrue(screenSource.contains("val showMentionJump = !selectionMode && unreadMentionCount > 0"))
        assertTrue(
            screenSource.replace(Regex("\\s+"), " ").contains("val showNewestJump = conversationJumpToNewestVisible("),
        )
        assertTrue(screenSource.contains("visible = !selectionMode && showNewestJump"))
    }

    @Test
    fun batchSelectionStateKeysOnControllerIdentity() {
        val source = source("ConversationScreen.kt").replace(Regex("\\s+"), " ")
        val mainShell = mainShellSource().replace(Regex("\\s+"), " ")
        // The owner account is the conversation's own ref (pinned during a
        // notification-routed early open), never the in-flight active ref.
        val chatRuntimeIdentity = "chat.id, conversationAccountRef, appState.runtimeGeneration"
        val controllerIdentity = "controller, $chatRuntimeIdentity"

        assertTrue(source.contains("val selectedMessages = presentationState.selectedMessages"))
        assertTrue(source.contains("surfaceState ?: rememberConversationSurfaceState("))
        assertTrue(source.contains("controllerIdentity = controller"))
        assertTrue(mainShell.contains("rememberConversationSurfaceState("))
        assertTrue(mainShell.contains("controllerIdentity = selectedConversationController"))
        assertTrue(mainShell.contains("chatId = controllerChatId"))
        assertTrue(mainShell.contains("accountRef = conversationAccountRef"))
        assertTrue(mainShell.contains("chatId = openChat.id"))
        assertTrue(mainShell.contains("accountRef = accountRef"))
        assertTrue(mainShell.contains("runtimeGeneration = appState.runtimeGeneration"))
        assertTrue(mainShell.contains("surfaceState = selectedConversationSurfaceState"))
        assertTrue(source.contains("rememberConversationBatchSelectionUiState("))
        assertTrue(source.contains("chatId = chat.id"))
        assertTrue(source.contains("activeAccountRef = conversationAccountRef"))
        assertTrue(source.contains("runtimeGeneration = appState.runtimeGeneration"))
        assertTrue(
            source.contains(
                "val batchActionStates = remember($chatRuntimeIdentity) { ConversationBatchActionStates() }",
            ),
        )
        assertTrue(
            source.contains(
                "val batchDeleteStates = remember($controllerIdentity) { " +
                    "ConversationBatchDeleteStates(controller.batchDeletePresentation) }",
            ),
        )
        assertTrue(source.contains("var showBatchDeleteConfirm by batchDeleteStates.showConfirm"))
    }

    /** Selected actions remain remembered and consumers read the derived state where they use it. */
    @Test
    fun batchSelectionDerivationsStayRemembered() {
        val source = source("ConversationBatchSelection.kt").functionBody("rememberConversationBatchSelectionUiState")
        val keys =
            Regex("""return\s+remember\(([^)]*)\)""")
                .find(source)
                ?.groupValues
                ?.get(1)
                .orEmpty()

        val stateKeys = listOf("orderedSelections", "composerGate", "restrictLocalActions")
        assertTrue(
            "The remembered UI state follows selected rows and action policy without idle profile ticks",
            stateKeys.all { it in keys } && "profileRevisionForCompose" !in keys,
        )
        assertTrue(
            "Selection consumers derive labels and actions only when their state is read",
            "derivedStateOf(structuralEqualityPolicy())" in source &&
                "orderedSelections.value" in source &&
                "if (selections.isNotEmpty())" in source &&
                "appState.profileRevisionForCompose" in source &&
                "appState.displayName(selection.action.senderId)" in source,
        )
        assertTrue(
            source.contains(
                "copyText = batchCopyText(actionItems)",
            ),
        )
        assertTrue(
            source.contains(
                "forwardPayloads = forwardPayloads",
            ),
        )
        assertTrue(
            source.contains(
                "batchSelectionActionAvailability(actionItems, composerGate, restrictLocalActions)",
            ),
        )
    }

    @Test
    fun selectedMessageInfoUsesRetainedSnapshotOutsideTimelineWindow() {
        val source = source("ConversationScreen.kt")

        assertTrue(source.contains("batchInfoSelection"))
        assertTrue(source.contains("actionStates = batchActionStates"))
        assertTrue(source.contains("var infoSelection by actionStates.infoSelection"))
        assertTrue(source.contains("batch.infoSelection = batch.ui.selections.singleOrNull()"))
        assertFalse(source.contains("renderedTimeline.firstOrNull { it.record.messageIdHex == infoMessageId }"))
    }

    @Test
    fun forwardingClearsSelectionThroughThePickerDismissalBoundary() {
        val source = source("ConversationScreen.kt").replace(Regex("\\s+"), " ")
        val batchSource = source("ConversationBatchSelection.kt").replace(Regex("\\s+"), " ")
        val forwardHost =
            batchSource
                .substringAfter("internal fun ConversationBatchForwardHost(")
                .substringBefore("/**")
        val sheetHost =
            batchSource
                .substringAfter("internal fun BatchForwardSheetHost(")
                .substringBefore("internal fun canSubmitBatchForward(")

        assertTrue("ConversationBatchForwardHost(batch, controller, appState)" in source)
        assertTrue("onDismiss = { batch.forwardSnapshot = null batch.selectedMessages.clear() }" in forwardHost)
        // The picker forwards the payloads captured when it opened, not the live selection.
        assertTrue("payloads = payloads" in sheetHost)
        assertTrue("actionStates = batchActionStates" in source)
        assertTrue("var forwardSnapshot by actionStates.forwardSnapshot" in source)
        assertTrue("batch.forwardSnapshot = batch.ui.forwardPayloads" in source)
        assertTrue("sourceAccountRef = controller.boundAccountRef" in sheetHost)
        assertFalse(
            Regex("onForward.*selectedMessages\\.clear\\(\\)").containsMatchIn(forwardHost),
        )
        assertFalse(
            Regex("onForward.*selectedMessages\\.clear\\(\\)").containsMatchIn(sheetHost),
        )
    }

    /** Batch selection draws a leading gutter and tints behind the bubble content instead of over it. */
    @Test
    fun bubbleSelectionUsesLeadingGutterWithTintBehindContent() {
        val actionMenu = source("messages/MessageBubbleActionMenu.kt")
        val source = source("messages/MessageBubble.kt")

        assertTrue(source.contains("selectionMode: Boolean"))
        assertTrue(source.contains("batchSelectable: Boolean"))
        assertTrue(source.contains("selected: Boolean"))
        assertTrue(source.contains("onToggleSelection: () -> Unit"))
        assertTrue(source.contains("MessageBubbleSelectionGutter("))
        assertTrue(source.contains("messageBubbleSelectionRow("))
        assertTrue(source.contains("messageBubbleSelectionGutterWidth"))
        assertTrue(source.contains("if (mine) Spacer(Modifier.weight(1f))"))
        assertTrue(!source.contains(".matchParentSize()"))
        assertTrue(actionMenu.contains("canSelect = !localActionsRestricted && batchSelectable"))
        assertTrue(actionMenu.contains("val batchSelectable = inputs.batchSelectable"))
        assertTrue(
            source.replace(Regex("\\s+"), " ").contains(
                "MessageBubbleOverlayInputs( menuOpen = isActionMenuOpen, selectionMode = selectionMode, " +
                    "textSelectionMode = textSelectionMode, batchSelectable = batchSelectable,",
            ),
        )
    }

    /** Every action-menu entry point is gated on selection mode and resets the long-press anchor before opening. */
    @Test
    fun selectionModeBlocksEveryMessageActionMenuEntryPoint() {
        val actionMenu = source("messages/MessageBubbleActionMenu.kt").replace(Regex("\\s+"), " ")
        val source = source("messages/MessageBubble.kt").replace(Regex("\\s+"), " ")
        val pressState = source("messages/MessageBubbleState.kt").replace(Regex("\\s+"), " ")
        val childLongPress =
            source.substringAfter("val onChildLongPress = ", "").substringBefore("val bodyTextToRender")

        assertTrue(actionMenu.contains("expanded = isActionMenuOpen && !selectionMode && !textSelectionMode"))
        assertTrue(
            childLongPress.contains(
                "remember( textSelectionMode, selectionMode, displayedBody, " +
                    "record.contentTokens.truncated, onActionMenuOpenChange, )",
            ),
        )
        assertTrue(
            childLongPress.contains(
                "if (!selectionMode && !textSelectionMode && !pressState.mousePrimaryHold.interrupted) { " +
                    "pressState.openAnchoredMenu(onActionMenuOpenChange)",
            ),
        )
        assertTrue(source.contains("onLongClick = { if (!deleted) onChildLongPress() }"))
        assertTrue(source.contains("onMediaLongPress = onChildLongPress,"))
        assertTrue(source.contains("val rowMerged = !selectionMode && !textSelectionMode"))
        assertTrue(
            "The secondary click opener must use the current row and conversation selection gates",
            source.contains(
                "onSecondaryClick = { pressState.openAnchoredMenu(onActionMenuOpenChange) }, " +
                    "acceptsSecondaryClick = { rowMerged && acceptsSecondaryClick() }",
            ),
        )
        assertTrue(
            pressState.contains(
                "fun openAnchoredMenu(onOpenChange: (Boolean) -> Unit) { longPressWindowPosition = null " +
                    "selectionSeedVisibleOffset = null actionMenuAnchorBounds = messageBoundsInWindow() " +
                    "onOpenChange(true) }",
            ),
        )
    }

    /** Delete for me and delete for everyone share the bubble's single in-flight guard. */
    @Test
    fun messageBubbleUsesOneGuardForBothDeleteMutations() {
        val state = source("messages/MessageBubbleState.kt")
        val source =
            source("messages/MessageBubbleActions.kt")
                .substringAfter("fun requestDelete()")
                .substringBefore("fun reactWithEmoji")

        assertFalse(state.contains("deleteForMeInFlight") || source.contains("deleteForMeInFlight"))
        assertFalse(state.contains("deleteForEveryoneInFlight") || source.contains("deleteForEveryoneInFlight"))
        assertTrue(state.contains("var deleteInFlight by mutableStateOf(false)"))
        assertTrue(source.split(Regex("if \\(surfaces\\.deleteInFlight(?: \\|\\| [^)]*)?\\) return")).size - 1 == 2)
        assertTrue(source.split("surfaces.deleteInFlight = true").size - 1 == 2)
        assertTrue(source.split("surfaces.deleteInFlight = false").size - 1 == 2)
    }

    /** Reads a conversation source file from either the module or the repository working directory. */
    private fun source(relativePath: String): String = mainMotionSource("ui/conversation/$relativePath")

    private fun mainShellSource(): String = mainMotionSource("ui/navigation/MainShell.kt")
}
