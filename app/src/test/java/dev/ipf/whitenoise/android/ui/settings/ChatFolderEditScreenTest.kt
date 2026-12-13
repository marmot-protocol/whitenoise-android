package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatFolderEditScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Isolates each editor session from previously stored folders. */
    @Before
    fun clearFolderPreferences() {
        app
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Verifies that exploring Filters cannot autosave a default rule. */
    @Test fun inspectingFiltersAndLeavingPreservesAnExistingManualFolder() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = store.createFolder(ACCOUNT_REF, "Personal")!!.id
        store.setChatInFolder(ACCOUNT_REF, id, "g1", true)
        var closed = false
        renderEditor(appState, { closed = true }, folderId = id)
        editorNode("folder.filters").assertTextContains(app.getString(R.string.folder_manual_only))
        composeRule.onNodeWithTag("folder.includeAll").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.add.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.presets").assertDoesNotExist()
        editorNode("folder.filters").performClick()
        editorNode("folder.presets").assertIsDisplayed()
        editorNode("folder.add.").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.includeAll").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.legacy").assertDoesNotExist()
        assertNull(store.folderRule(ACCOUNT_REF, id))
        editorNode("folder.filters").performClick()
        composeRule.onNodeWithTag("folder.add.").assertDoesNotExist()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app)
        assertNull(reloaded.folderRule(ACCOUNT_REF, id))
        assertEquals(setOf("g1"), reloaded.membershipFor(ACCOUNT_REF, id))
    }

    /** Checks both pending modes when an accepted, unarchived chat has no delivery indicator. */
    @Test fun pendingPreviewCountsSendingChatsAndNeverInfersAbsenceFromDelivery() {
        val appState = appState()
        val chats = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        val sending = ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.PENDING)
        val unknown =
            sending.copy(
                group = sending.group.copy(groupIdHex = "g2"),
                projection = requireNotNull(sending.projection).copy(groupIdHex = "g2", lastMessage = null),
            )
        chats.items = listOf(sending, unknown)
        appState.attachChatsController(chats)
        renderEditor(appState, {}, folderId = null)

        /** Checks the pluralized count on the preview row. */
        fun assertPreview(count: Int) {
            val text = app.resources.getQuantityString(R.plurals.chat_folder_chat_count, count, count)
            editorNode("folder.preview").assertTextContains(text)
        }
        assertPreview(0)
        editorNode("folder.filters").performClick()
        editorNode("folder.presets").performClick()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_pending)).performClick()
        assertPreview(1)
        editorNode("folder.preview").performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
        composeRule.onNodeWithTag("folder.choice.g1").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.choice.g2").assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.done), substring = true).performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
        editorNode("folder.filters").performClick()
        editorNode("folder.filters").assertTextContains(app.getString(R.string.smart_folder_pending)).performClick()
        composeRule.runOnIdle {
            val delivered = ChatRowPortFixtures.item(delivery = ChatListMessageDeliveryStateFfi.DELIVERED)
            chats.items = listOf(delivered, unknown)
        }
        assertPreview(0)
        editorNode("folder.condition.2").performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        val noPending = app.getString(R.string.smart_folder_no_pending)
        composeRule.onNodeWithText(noPending).performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        editorNode("folder.condition.2").assertTextContains(noPending)
        assertPreview(0)
    }

    /** Choosing archived chats first must remove the default archive exclusion. */
    @Test fun firstArchivedFilterReplacesTheDefaultScopeWithoutAnOppositeConstraint() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Archive")
        openFilterSheet()
        composeRule
            .onNodeWithTag("folder.addField.ARCHIVED")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.onNodeWithTag("folder.save").performClick()
        val folder = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.name == "Archive" }
        val rule = appState.chatFolderPreferences.folderRule(ACCOUNT_REF, folder.id)!!
        val root = SmartFolderCodec.decode(rule.smartFilter!!)!!
        val conditions = root.children.filterIsInstance<SmartFolderFilter.Condition>()
        val archived = conditions.filter { it.field == FolderField.ARCHIVED }
        assertEquals(1, archived.size)
        assertEquals(FolderMode.PRESENT, archived.single().mode)
    }

    /** The summary follows changes to the muted-chat setting on an existing unread folder. */
    @Test fun savedFilterSummaryTracksMutedChats() {
        val state = appState()
        state.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        val label = app.getString(R.string.chat_folder_include_muted)
        renderEditor(state, {})
        editorNode("folder.filters").assertTextContains(label, substring = true)
        openSavedFilters()
        toggle(R.string.chat_folder_include_muted).assertIsOff()
        editorNode("folder.filters").performClick()
        editorNode("folder.filters").assertTextContains(app.getString(R.string.smart_folder_quick_unread))
    }

    /** Checks that clearing the last keyword leaves its editor available for a replacement. */
    @Test fun clearingLastSavedFilterKeepsSimpleControlsEditable() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", emptySet(), ChatFolderRule(keyword = "Before"))
        renderEditor(appState, {})
        composeRule.onNodeWithTag("folder.keyword").assertDoesNotExist()
        openSavedFilters()
        editorNode("folder.keyword").performTextReplacement("")
        composeRule.onNodeWithTag("folder.keyword").performTextReplacement("After")
        composeRule.onNodeWithTag("folder.save").assertDoesNotExist()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals("After", store.folderRule(ACCOUNT_REF, id)?.keyword)
    }

    /** A saved switch stays accessible when it is the last one turned off. */
    @Test fun turningOffLastSavedSwitchKeepsItAvailableToTurnOnAgain() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", emptySet(), ChatFolderRule(unreadOnly = true))
        renderEditor(appState, {})
        openSavedFilters()
        toggle(R.string.chat_folder_unread_only).assertIsOff()
        toggle(R.string.chat_folder_unread_only).assertIsOn()
    }

    /** Adding a description leaves a new folder in manual mode. */
    @Test fun optionalDescriptionCanBeAddedAndSavedWithoutChangingManualRules() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Personal")
        composeRule.onNodeWithTag("folder.description").assertDoesNotExist()
        editorNode("folder.addDescription").performClick()
        composeRule.onNodeWithTag("folder.description").performTextReplacement("My notes")
        composeRule.onNodeWithTag("folder.save").performClick()
        val folder = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.name == "Personal" }
        assertEquals("My notes", folder.description)
        assertEquals(null, appState.chatFolderPreferences.folderRule(ACCOUNT_REF, folder.id))
    }

    /** Dismissing the first condition leaves the manual draft ready to save. */
    @Test fun cancellingFirstFilterKeepsManualFolderAndOrdinaryWindow() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Personal")
        openFilterSheet()
        composeRule.onNodeWithTag("folder.addField.UNREAD").performClick()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.save").performClick()
        val folder = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.name == "Personal" }
        assertEquals(null, appState.chatFolderPreferences.folderRule(ACCOUNT_REF, folder.id))
    }

    /** Editing rules leaves an untouched system name free to follow the device language. */
    @Test fun savingAnUntouchedDefaultKeepsItsStoredNameBlank() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        // An untouched default name must keep following locale changes after a rule edit.
        openSavedFilters()
        toggle(R.string.chat_folder_unread_mentions_only)
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val unread = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.id == SYSTEM_UNREAD }
        assertEquals("", unread.name)
    }

    /** A custom name replaces the localized system name. */
    @Test fun typingANewNamePersistsTheRename() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        renderEditor(appState, onClose = {})
        editorNode("folder.name")
            .assertTextContains(app.getString(R.string.chat_list_filter_unread))
            .performTextReplacement("Catch up")
        composeRule.waitForIdle()
        val unread = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.id == SYSTEM_UNREAD }
        assertEquals("Catch up", unread.name)
    }

    /** Later edits preserve a restored member. */
    @Test fun restoringAnExcludedMemberThenEditingKeepsItInTheFolder() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val folderId = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        store.setChatInFolder(ACCOUNT_REF, folderId, "g1", true)
        store.excludeChat(ACCOUNT_REF, folderId, "g1")
        renderEditor(appState, onClose = {})
        editorNode("folder.excludedChats").performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_excluded_unavailable_chat)).performClick()
        composeRule.waitForIdle()
        assertEquals(emptySet<String>(), store.excludedChats(ACCOUNT_REF, folderId))
        editorNode("folder.name").performTextReplacement("Catch up")
        composeRule.waitForIdle()
        assertEquals(setOf("g1"), store.membershipFor(ACCOUNT_REF, folderId))
        assertEquals(emptySet<String>(), store.excludedChats(ACCOUNT_REF, folderId))
    }

    /** Delete confirms the displayed folder before removing it. */
    @Test fun deleteFromEditorConfirmsExactFolder() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        editorNode("folder.name").performTextReplacement("Renamed")
        editorNode("folder.delete").performClick()
        // The rename autosaved, so the confirmation names the folder as it now is.
        composeRule.onNodeWithText(app.getString(R.string.folder_delete_title, "Renamed")).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.folder_delete_detail)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        editorNode("folder.name").assertTextContains("Renamed")
        assertTrue(appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).any { it.id == SYSTEM_UNREAD })
        editorNode("folder.delete").performClick()
        composeRule.onNodeWithTag("folder.delete_confirm").performClick()
        composeRule.waitForIdle()
        assertTrue(closed)
        val remaining = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        assertTrue(remaining.none { it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID })
        assertTrue(remaining.any { it.id == ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID })
        assertTrue(remaining.none { it.name == "Renamed" })
    }

    /** Back dismisses the delete prompt and leaves the folder intact. */
    @Test fun backWhileDeleteConfirmationOpenKeepsEdits() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Unsaved name")
        editorNode("folder.delete").performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithTag("folder.delete_dialog").assertDoesNotExist()
        editorNode("folder.name").assertTextContains("Unsaved name")
        assertTrue(!closed)
        assertTrue(appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).any { it.id == SYSTEM_UNREAD })
    }

    /** Attention switches persist together while direct and group chats are mutually exclusive. */
    @Test fun attentionCategoriesSaveAndGroupDirectChoicesAreExclusive() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        renderEditor(appState, onClose = {})
        openSavedFilters()
        toggle(R.string.chat_folder_unread_mentions_only)
        toggle(R.string.chat_folder_pinned_only)
        toggle(R.string.chat_folder_groups_only)
        toggle(R.string.chat_folder_direct_chats_only)
        composeRule.onNodeWithText(app.getString(R.string.chat_folder_groups_only)).assertIsOff()
        composeRule.onNodeWithText(app.getString(R.string.chat_folder_direct_chats_only)).assertIsOn()
        toggle(R.string.chat_folder_groups_only)
        composeRule.onNodeWithText(app.getString(R.string.chat_folder_direct_chats_only)).assertIsOff()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        val reloaded = ChatFolderPreferences(app)
        assertEquals(
            ChatFolderRule(
                unreadOnly = true,
                includeMuted = true,
                unreadMentionsOnly = true,
                pinnedOnly = true,
                groupsOnly = true,
            ),
            reloaded.folderRule(ACCOUNT_REF, ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID),
        )
    }

    /** Existing-folder edits persist without Save, and Back leaves directly with no discard prompt. */
    @Test fun existingFolderEditsAutosaveAndBackLeavesDirectly() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule.onNodeWithTag("folder.save").assertDoesNotExist()
        openSavedFilters()
        toggle(R.string.chat_folder_unread_mentions_only)
        composeRule.waitForIdle()
        val saved = appState.chatFolderPreferences.folderRule(ACCOUNT_REF, SYSTEM_UNREAD)
        assertEquals(true, saved?.unreadMentionsOnly)
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_discard)).assertDoesNotExist()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app).folderRule(ACCOUNT_REF, ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID)
        assertEquals(true, reloaded?.unreadMentionsOnly)
    }

    /** A blank name shows inline validation, other edits still save, and leaving keeps the last valid name. */
    @Test fun blankNameKeepsLastSavedNameWhileOtherEditsSave() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Catch up")
        composeRule.waitForIdle()
        assertEquals("Catch up", store.foldersFor(ACCOUNT_REF).first { it.id == id }.name)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("  ")
        composeRule.onNodeWithText(app.getString(R.string.folder_name_required)).assertExists()
        editorNode("folder.addDescription").performClick()
        composeRule.onNodeWithTag("folder.description").performTextReplacement("Later")
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val folder = ChatFolderPreferences(app).foldersFor(ACCOUNT_REF).first { it.id == id }
        assertEquals("Catch up", folder.name)
        assertEquals("Later", folder.description)
    }

    /** New folders keep the explicit Save flow, so leaving a dirty new draft still asks before discarding. */
    @Test fun newFolderDraftStillAsksBeforeDiscarding() {
        val appState = appState()
        var closed = false
        renderEditor(appState, onClose = { closed = true }, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Draft")
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_keep_editing)).performClick()
        composeRule.onNodeWithText("Draft").assertExists()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_discard)).performClick()
        // The shared confirmation runs Discard once its exit motion ends.
        composeRule.runOnIdle { assertTrue(closed) }
        assertTrue(ChatFolderPreferences(app).foldersFor(ACCOUNT_REF).none { it.name == "Draft" })
    }

    /** A rename preserves unreadable rules and manual chat selections. */
    @Test fun renamingFolderPreservesUnsupportedRulesAndManualMembership() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        val futureRule = ChatFolderRule(smartFilter = """{"version":99,"root":{}}""")
        val manual = setOf("b".repeat(64))
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", manual, futureRule)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        editorNode("folder.name").performTextReplacement("Future")
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app)
        assertEquals("Future", reloaded.foldersFor(ACCOUNT_REF).first { it.id == id }.name)
        assertEquals(futureRule, reloaded.folderRule(ACCOUNT_REF, id))
        assertEquals(manual, reloaded.membershipFor(ACCOUNT_REF, id))
    }

    /** Creating a manual folder keeps the initial chat selection. */
    @Test fun newManualFolderPreservesOrdinaryWindowRulesAndIncludedChats() {
        val appState = appState()
        val manual = setOf("b".repeat(64))
        var closed = false
        renderEditor(appState, { closed = true }, folderId = null, initialManualChatIds = manual)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Personal")
        editorNode("folder.filters").performClick()
        editorNode("folder.add.").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.save").performClick()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app)
        val folder = reloaded.foldersFor(ACCOUNT_REF).first { it.name == "Personal" }
        assertNull(reloaded.folderRule(ACCOUNT_REF, folder.id))
        assertEquals(manual, reloaded.membershipFor(ACCOUNT_REF, folder.id))
    }

    /** Restoring the same conditions in a different order leaves the saved rule equivalent. */
    @Test fun removingAndRestoringAnActiveConditionLeavesNothingToDiscard() {
        val appState = appState()
        saveValidSmartRule(appState)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        editorNode("folder.filters").performClick()
        editorNode("folder.condition.0").performClick()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_ignore)).performClick()
        editorNode("folder.condition.0").assertTextContains(app.getString(R.string.smart_folder_accepted))
        openFilterSheet(expandFilters = false)
        composeRule.onNodeWithTag("folder.addField.ARCHIVED").performScrollTo().performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        composeRule.onNodeWithText(app.getString(R.string.no)).performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val rule = ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD)!!
        val restored = SmartFolderCodec.decode(rule.smartFilter!!)!!
        assertEquals(defaultSmartFolder().children.toSet(), restored.children.toSet())
    }

    /** An empty group added just before Back, with no recomposition between, keeps the last valid stored rule. */
    @Test fun invalidAdvancedEditBeforeBackKeepsLastValidRule() {
        val appState = appState()
        val saved = saveValidSmartRule(appState)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        addEmptyGroupWithoutRecomposing()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        assertEquals(saved, ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD))
    }

    /** Leaving the screen in the same frame as an invalid advanced edit keeps the last valid stored rule. */
    @Test fun invalidAdvancedEditBeforeDisposalKeepsLastValidRule() {
        val appState = appState()
        val saved = saveValidSmartRule(appState)
        val shown = mutableStateOf(true)
        renderEditor(appState, onClose = {}, shown = shown)
        addEmptyGroupWithoutRecomposing()
        // The edit and the removal reach the same frame, so the editor leaves without recomposing the edit.
        Snapshot.withMutableSnapshot { shown.value = false }
        composeRule.mainClock.autoAdvance = true
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).assertDoesNotExist()
        assertEquals(saved, ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD))
    }

    /**
     * Removing an incomplete group just before Back saves the complete draft it leaves, even though the last
     * composition still saw the incomplete one.
     */
    @Test fun validAdvancedEditBeforeBackStillSaves() {
        val appState = appState()
        val saved = saveValidSmartRule(appState)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        editorNode("folder.filters").performClick()
        openGroupOptions()
        // An incomplete draft, composed: an empty subgroup, then excluding matching chats.
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_group)).performClick()
        editorNode("folder.filters").assertTextContains(app.getString(R.string.smart_folder_empty_group))
        editorNode("folder.not.").performClick()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_not_hint)).performClick()
        composeRule.waitForIdle()
        assertEquals(saved, ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD))
        scrollToEmptyGroupRemoval()
        // Removing the subgroup completes the draft, then Back runs before that recomposes.
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_remove_group)).performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val stored = ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD)
        assertNotEquals(saved, stored)
        val root = SmartFolderCodec.decode(stored?.smartFilter!!)
        assertEquals(true, root?.not)
        assertEquals(defaultSmartFolder().children, root?.children)
    }

    /** Once a repaired rule is saved, putting back the invalid rule the editor opened with does not overwrite it. */
    @Test fun restoringTheOpeningInvalidRuleKeepsTheSavedRepair() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF)
        val repaired = defaultSmartFolder()
        val broken = repaired.copy(children = repaired.children + SmartFolderFilter.Group())
        val brokenRule = ChatFolderRule(smartFilter = SmartFolderCodec.encode(broken))
        store.commitFolderDraft(ACCOUNT_REF, SYSTEM_UNREAD, null, "", emptySet(), brokenRule)
        renderEditor(appState, onClose = {})
        editorNode("folder.filters").performClick()
        scrollToEmptyGroupRemoval()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_remove_group)).performClick()
        composeRule.waitForIdle()
        val storedFilter = { ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD)?.smartFilter }
        assertEquals(repaired, storedFilter()?.let(SmartFolderCodec::decode))
        openGroupOptions()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_group)).performClick()
        composeRule.waitForIdle()
        assertEquals(repaired, storedFilter()?.let(SmartFolderCodec::decode))
    }

    /** Expands the only empty subgroup and scrolls to its Remove group action. */
    private fun scrollToEmptyGroupRemoval() {
        val emptyGroup = app.resources.getQuantityString(R.plurals.smart_folder_group_items, 0, 0)
        val header = hasText(emptyGroup, substring = true) and hasClickAction()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(header)
        composeRule.onNode(header).performClick()
        val removeGroup = app.getString(R.string.smart_folder_remove_group)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(removeGroup))
    }

    /** Stores and reloads a valid rule before testing the next edit. */
    private fun saveValidSmartRule(appState: WhiteNoiseAppState): ChatFolderRule {
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF)
        val saved = ChatFolderRule(smartFilter = SmartFolderCodec.encode(defaultSmartFolder()))
        store.commitFolderDraft(ACCOUNT_REF, SYSTEM_UNREAD, null, "", emptySet(), saved)
        return requireNotNull(store.folderRule(ACCOUNT_REF, SYSTEM_UNREAD))
    }

    /** Reveals the controls for adding or excluding a group. */
    private fun openGroupOptions() {
        editorNode("folder.options.").performClick()
        val addGroup = app.getString(R.string.smart_folder_group)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(addGroup))
    }

    /** Adds an empty, invalid subgroup and stops the clock so no recomposition observes it. */
    private fun addEmptyGroupWithoutRecomposing() {
        editorNode("folder.filters").performClick()
        openGroupOptions()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_group)).performClick()
    }

    /** Saving a condition reveals it in the draft and persists it with the new folder. */
    @Test fun firstSavedConditionImmediatelyShowsTheActiveRules() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Mentions")
        openFilterSheet()
        composeRule.onNodeWithTag("folder.addField.MENTIONS").performClick()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        editorNode("folder.condition.2").assertTextContains(app.getString(R.string.smart_folder_has_mentions))
        composeRule.onNodeWithTag("folder.save").performClick()
        val reloaded = ChatFolderPreferences(app)
        val folder = reloaded.foldersFor(ACCOUNT_REF).first { it.name == "Mentions" }
        assertTrue(reloaded.folderRule(ACCOUNT_REF, folder.id)?.smartFilter != null)
    }

    /** Finds a saved switch by its localized label before tapping it. */
    private fun toggle(label: Int): SemanticsNodeInteraction {
        val text = app.getString(label)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(text))
        return composeRule.onNodeWithText(text).performClick()
    }

    /** Brings a tagged editor control into the viewport before interacting with it. */
    private fun editorNode(tag: String): SemanticsNodeInteraction {
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag(tag))
        return composeRule.onNodeWithTag(tag)
    }

    /** Opens the saved switches through the single Filters row. */
    private fun openSavedFilters() {
        editorNode("folder.filters").performClick()
        editorNode("folder.legacy").performClick()
    }

    /** Opens the chooser and lets the sheet settle before selecting a field. */
    private fun openFilterSheet(expandFilters: Boolean = true) {
        if (expandFilters) editorNode("folder.filters").performClick()
        editorNode("folder.add.").performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
    }

    /** Opens the editor for an existing folder or a new draft and waits for the initial frame. */
    private fun renderEditor(
        appState: WhiteNoiseAppState,
        onClose: () -> Unit,
        folderId: String? = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID,
        initialManualChatIds: Set<String> = emptySet(),
        shown: State<Boolean> = mutableStateOf(true),
    ) {
        composeRule.setUiOtherContent {
            Surface {
                if (shown.value) {
                    ChatFolderEditScreen(
                        appState = appState,
                        accountRef = ACCOUNT_REF,
                        folderId = folderId,
                        onClose = onClose,
                        initialManualChatIds = initialManualChatIds,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Creates a signed-in account for folder preference tests. */
    private fun appState() = UiOtherFixtures.appState(app, ACCOUNT_REF, accounts = listOf(activeAccount()))

    /** Builds the running local-signing active account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)

    private companion object {
        const val ACCOUNT_REF = "acct-a"
        const val SYSTEM_UNREAD = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        val ACCOUNT_HEX = "a".repeat(64)
    }
}
