package dev.ipf.whitenoise.android.ui.share

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessagePickerContent
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Both shipping pickers must keep browsing filters separate from explicit recipients. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class DestinationFolderFilterTest {
    @get:Rule val composeRule = createComposeRule()

    /** Folder/search changes preserve a hidden forward recipient and review reveals it before confirmation. */
    @Test fun forwardFiltersPreserveAndRevealHiddenSelections() = verifyFilterSelection(share = false)

    /** System sharing uses the same browsing semantics without staging when a filter is tapped. */
    @Test fun shareFiltersPreserveAndRevealHiddenSelections() = verifyFilterSelection(share = true)

    /** The first Forward selection shows its pill without a scroll. */
    @Test fun forwardFirstSelectionShowsSelectedPill() = verifyFirstSelectionShowsSelectedPill(share = false)

    /** The first Share selection shows its pill without a scroll. */
    @Test fun shareFirstSelectionShowsSelectedPill() = verifyFirstSelectionShowsSelectedPill(share = true)

    /** A strip at its start reveals the pill each time a selection begins; a scrolled strip stays where it is. */
    private fun verifyFirstSelectionShowsSelectedPill(share: Boolean) {
        val state = state()
        folder(state, setOf(GROUP_B))
        val lastFolder = addExtraFolders(state)
        render(state, share)
        val selectedPill = composeRule.onNodeWithTag("destination.filter.selected")
        repeat(2) {
            composeRule.onNodeWithText("Alice").performClick()
            selectedPill.assertIsDisplayed()
            composeRule.onNodeWithText("Alice").performClick()
            selectedPill.assertDoesNotExist()
        }
        val lastFolderTag = "destination.filter.${lastFolder.id}"
        composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(lastFolderTag))
        composeRule.onNodeWithText("Alice").performClick()
        composeRule.onNodeWithTag(lastFolderTag).assertIsDisplayed()
        selectedPill.assertIsNotDisplayed()
    }

    /** Selected review reveals recipients hidden by an active search without changing the selection. */
    @Test fun forwardSelectedReviewClearsAnUnrelatedSearch() {
        val state = state()
        folder(state, setOf(GROUP_B))
        var committed = emptyList<String>()
        render(state, share = false) { committed = it }
        composeRule.onNodeWithText("Alice").performClick()
        composeRule.onNodeWithContentDescription("Search chats").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("Bob")
        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNode(hasText("Bob") and !hasSetTextAction()).assertIsDisplayed()
        composeRule.onNodeWithTag("destination.filter.selected").performClick()
        composeRule.onNodeWithText("Alice").assertIsSelected()
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.onNodeWithText("Forward to 1 chat").performClick()
        composeRule.waitUntil(5_000) { committed.isNotEmpty() }
        assertEquals(listOf(GROUP_A), committed)
    }

    /** Forward reveals the checked chat and waits for a second tap after filtering by search. */
    @Test fun forwardRequiresReviewWhenSearchHidesSelection() = verifySearchReview(share = false)

    /** Android Share defers draft staging until the searched-away chat has been revealed. */
    @Test fun shareRequiresReviewWhenSearchHidesSelection() = verifySearchReview(share = true)

    /** Renders the hidden and revealed recipient and checks that only confirmation submits. */
    private fun verifySearchReview(share: Boolean) {
        val state = state(complete = true)
        folder(state, setOf(GROUP_B))
        var committed = emptyList<String>()
        render(state, share) { committed = it }
        composeRule.onNodeWithText("Alice").performClick()
        if (!share) composeRule.onNodeWithContentDescription("Search chats").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("Bob")
        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNode(hasText("Bob") and !hasSetTextAction()).assertIsDisplayed()
        val picker = if (share) "share" else "forward"
        val confirm = if (share) "Share to 1 chat" else "Forward to 1 chat"
        composeRule.onNodeWithText(confirm).assertDoesNotExist()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/${picker}_picker_selection_hidden.png")
        composeRule.onNodeWithText("Review selection").assertIsEnabled().performClick()
        composeRule.onNodeWithTag("destination.filter.selected").assertIsDisplayed().assertIsSelected()
        composeRule.onNodeWithText("Alice").assertIsDisplayed().assertIsSelected()
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), committed) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/${picker}_picker_review_selection.png")
        verifyRepeatedReviewRevealsSelectedChip(state, share)
        composeRule.onNodeWithText(confirm).performClick()
        composeRule.waitUntil(5_000) { committed.isNotEmpty() }
        assertEquals(listOf(GROUP_A), committed)
    }

    /** A second review brings the selected chip back after browsing the overflow folders. */
    private fun verifyRepeatedReviewRevealsSelectedChip(
        state: WhiteNoiseAppState,
        share: Boolean,
    ) {
        val lastFolder = composeRule.runOnIdle { addExtraFolders(state) }
        val selectedChip = composeRule.onNodeWithTag("destination.filter.selected")
        val lastFolderTag = "destination.filter.${lastFolder.id}"
        composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(lastFolderTag))
        selectedChip.assertIsNotDisplayed()
        if (!share) composeRule.onNodeWithContentDescription("Search chats").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("Bob")
        composeRule.onNodeWithText("Review selection").performClick()
        selectedChip.assertIsDisplayed().assertIsSelected()
    }

    /** Adds enough folders to overflow the strip and returns the last one. */
    private fun addExtraFolders(state: WhiteNoiseAppState): ChatFolder =
        (1..4)
            .map { index ->
                requireNotNull(
                    state.chatFolderPreferences.commitFolderDraft(
                        ACCOUNT_REF,
                        null,
                        "Extra folder $index",
                        "",
                        setOf(GROUP_B),
                        null,
                    ),
                )
            }.last()

    /** Forward folder membership, rename and deletion update in the mounted picker. */
    @Test fun forwardFolderUpdatesAndDeletionAreLive() = verifyFolderUpdates(share = false)

    /** System-share folder membership, rename and deletion update without reopening the picker. */
    @Test fun shareFolderUpdatesAndDeletionAreLive() = verifyFolderUpdates(share = true)

    /** Accounts with no saved folders do not gain a redundant browsing row in either picker. */
    @Test fun noSavedFoldersLeaveShareDestinationsUsable() {
        val state = state()
        val store = state.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF).forEach { store.deleteFolder(ACCOUNT_REF, it.id) }
        render(state, share = true)
        composeRule.onNodeWithTag("destination.filter.all").assertDoesNotExist()
        composeRule
            .onNodeWithText("Alice")
            .assertIsDisplayed()
            .performClick()
            .assertIsSelected()
    }

    /** Checks search intersection, explicit selection and the all-selected review route on the real surface. */
    private fun verifyFilterSelection(share: Boolean) {
        val state = state()
        val folder = folder(state, setOf(GROUP_B))
        var committed = emptyList<String>()
        render(state, share) { committed = it }
        composeRule.onNodeWithText("Alice").performClick()
        chooseFolder(folder)
        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNodeWithText("Bob").assertIsDisplayed()
        assertEquals(emptyList<String>(), committed)
        if (!share) composeRule.onNodeWithContentDescription("Search chats").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("Alice")
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNodeWithTag("destination.filter.${folder.id}").assertIsSelected()
        composeRule.onNodeWithText("Bob").assertIsDisplayed()
        composeRule.onNodeWithText("Review selection").performClick()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), committed) }
        composeRule.onNodeWithText("Alice").assertIsSelected()
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.onNodeWithText(if (share) "Share to 1 chat" else "Forward to 1 chat").performClick()
        composeRule.waitUntil(5_000) { committed.isNotEmpty() }
        assertEquals(listOf(GROUP_A), committed)
    }

    /** Empty folders retain the All escape hatch; live preferences never mutate recipient selection. */
    private fun verifyFolderUpdates(share: Boolean) {
        val state = state()
        val folder = folder(state, emptySet())
        render(state, share)
        chooseFolder(folder)
        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.onNodeWithTag("destination.filter.all").assertIsDisplayed()
        composeRule.onNodeWithText("Some chats may be missing. Retry or choose All chats.").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.runOnIdle {
            state.chatFolderPreferences.setChatInFolder(ACCOUNT_REF, folder.id, GROUP_A, true)
            state.chatFolderPreferences.renameFolder(ACCOUNT_REF, folder.id, "Renamed")
        }
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("Bob").assertDoesNotExist()
        composeRule.runOnIdle { state.chatFolderPreferences.deleteFolder(ACCOUNT_REF, folder.id) }
        composeRule.onNodeWithTag("destination.filter.all").assertIsSelected()
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("Bob").assertIsDisplayed()
    }

    /** Scrolls only the compact filter row, leaving recipient list scrolling independent. */
    private fun chooseFolder(folder: ChatFolder) {
        val tag = "destination.filter.${folder.id}"
        composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(tag))
        composeRule.onNodeWithTag(tag).performClick()
    }

    /** Builds two eligible synthetic destinations with no native/network work. */
    private fun state(complete: Boolean = false): WhiteNoiseAppState {
        val state =
            emptyAppState(
                profiles =
                    mutableMapOf(
                        PEER_A to profile("Alice"),
                        PEER_B to profile("Bob"),
                        ACCOUNT_HEX to profile("Jordan"),
                    ),
                chatListSubscriptions = if (complete) destinationSubscriptions() else null,
            )
        val snapshot =
            AccountSwitchLocalSnapshot(ACCOUNT_REF, ACCOUNT_HEX, emptyList(), emptyList(), emptyList(), emptyList())
        val controller =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
                initialLocalSnapshot = snapshot,
            )
        controller.applyLocalDirectChat(GROUP_A, ACCOUNT_HEX, PEER_A)
        controller.applyLocalDirectChat(GROUP_B, ACCOUNT_HEX, PEER_B)
        state.attachChatsController(controller)
        return state
    }

    /** Completes the destination read with the same two locally seeded direct chats. */
    private fun destinationSubscriptions() =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, _ -> error("no live window") },
            openChats = { _, _ -> error("no live feed") },
            presentedChatList = { _, _ -> listOf(presentedRow(GROUP_A), presentedRow(GROUP_B)) },
        )

    /** Persists the account-local folder using the same preference transaction as the editor. */
    private fun folder(
        state: WhiteNoiseAppState,
        members: Set<String>,
    ): ChatFolder {
        val store = state.chatFolderPreferences
        store.clearAllForAccount(ACCOUNT_REF)
        store.foldersFor(ACCOUNT_REF)
        return requireNotNull(store.commitFolderDraft(ACCOUNT_REF, null, "Work", "", members, null))
    }

    /** Mounts the actual forward/share content and records only explicit confirmation. */
    private fun render(
        state: WhiteNoiseAppState,
        share: Boolean,
        onCommit: (List<String>) -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            if (share) {
                ShareChatPickerFullScreenContent(
                    appState = state,
                    payload = SharePayload("See you at 6?", emptyList(), "text/plain"),
                    onDismiss = {},
                    onStage = { _, ids ->
                        onCommit(ids)
                        true
                    },
                )
            } else {
                ForwardMessagePickerContent(
                    appState = state,
                    messageCount = 1,
                    attachmentCount = 0,
                    originGroupIdHex = "ff".repeat(32),
                    sourceAccountRef = ACCOUNT_REF,
                    onDismiss = {},
                    onForward = { _, ids ->
                        onCommit(ids)
                        true
                    },
                )
            }
        }
    }
}
