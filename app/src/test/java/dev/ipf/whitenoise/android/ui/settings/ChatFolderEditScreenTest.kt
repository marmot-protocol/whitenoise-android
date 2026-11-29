package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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

    @Before
    fun clearFolderPreferences() {
        app
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun firstArchivedFilterReplacesTheDefaultScopeWithoutAnOppositeConstraint() {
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

    @Test
    fun clearingLastSavedFilterKeepsSimpleControlsEditable() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", emptySet(), ChatFolderRule(keyword = "Before"))
        renderEditor(appState, {})
        val content = composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
        content.performScrollToNode(hasTestTag("folder.legacyEdit"))
        composeRule.onNodeWithTag("folder.legacyEdit").performClick()
        content.performScrollToNode(hasTestTag("folder.keyword"))
        composeRule.onNodeWithTag("folder.keyword").performTextReplacement("")
        composeRule.onNodeWithTag("folder.keyword").performTextReplacement("After")
        composeRule.onNodeWithTag("folder.save").assertDoesNotExist()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals("After", store.folderRule(ACCOUNT_REF, id)?.keyword)
    }

    @Test
    fun turningOffLastSavedSwitchKeepsItAvailableToTurnOnAgain() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", emptySet(), ChatFolderRule(unreadOnly = true))
        renderEditor(appState, {})
        val content = composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
        content.performScrollToNode(hasTestTag("folder.legacyEdit"))
        composeRule.onNodeWithTag("folder.legacyEdit").performClick()
        val label = app.getString(R.string.chat_folder_unread_only)
        content.performScrollToNode(hasText(label))
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithText(label).assertIsOff()
        content.performScrollToNode(hasText(label))
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithText(label).assertIsOn()
    }

    @Test
    fun optionalDescriptionCanBeAddedAndSavedWithoutChangingManualRules() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Personal")
        composeRule.onNodeWithTag("folder.description").assertDoesNotExist()
        composeRule
            .onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
            .performScrollToNode(hasTestTag("folder.addDescription"))
        composeRule.onNodeWithTag("folder.addDescription").performClick()
        composeRule.onNodeWithTag("folder.description").performTextReplacement("My notes")
        composeRule.onNodeWithTag("folder.save").performClick()
        val folder = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).first { it.name == "Personal" }
        assertEquals("My notes", folder.description)
        assertEquals(null, appState.chatFolderPreferences.folderRule(ACCOUNT_REF, folder.id))
    }

    @Test
    fun cancellingFirstFilterKeepsManualFolderAndOrdinaryWindow() {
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

    @Test
    fun savingAnUntouchedDefaultKeepsItsStoredNameBlank() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false

        renderEditor(appState, onClose = { closed = true })
        // Leave with the prefilled localized label untouched after a rule tweak,
        // not a rename: the stored name must stay blank so the folder keeps
        // following locale changes.
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.legacyEdit"))
        composeRule.onNodeWithTag("folder.legacyEdit").performClick()
        val label = app.getString(R.string.chat_folder_unread_mentions_only)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(label))
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()

        assertTrue(closed)
        val unread =
            appState.chatFolderPreferences
                .foldersFor(ACCOUNT_REF)
                .first { it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID }
        assertEquals("", unread.name)
    }

    @Test
    fun typingANewNamePersistsTheRename() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)

        renderEditor(appState, onClose = {})
        composeRule
            .onNodeWithText(app.getString(R.string.chat_list_filter_unread))
            .performTextReplacement("Catch up")
        composeRule.waitForIdle()

        val unread =
            appState.chatFolderPreferences
                .foldersFor(ACCOUNT_REF)
                .first { it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID }
        assertEquals("Catch up", unread.name)
    }

    @Test
    fun deleteFromEditorConfirmsExactFolder() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })

        composeRule
            .onNodeWithText(app.getString(R.string.chat_list_filter_unread))
            .performTextReplacement("Renamed")
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.delete"))
        composeRule.onNodeWithTag("folder.delete").performClick()
        // The rename autosaved, so the confirmation names the folder as it now is.
        composeRule.onNodeWithText(app.getString(R.string.folder_delete_title, "Renamed")).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.folder_delete_detail)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithText("Renamed").assertExists()
        val folderStillExists =
            appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).any {
                it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
            }
        assertTrue(folderStillExists)

        composeRule.onNodeWithTag("folder.delete").performClick()
        composeRule.onNodeWithTag("folder.delete_confirm").performClick()
        composeRule.waitForIdle()
        assertTrue(closed)
        val remaining = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        assertTrue(remaining.none { it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID })
        assertTrue(remaining.any { it.id == ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID })
        assertTrue(remaining.none { it.name == "Renamed" })
    }

    @Test
    fun backWhileDeleteConfirmationOpenKeepsEdits() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule
            .onNodeWithText(app.getString(R.string.chat_list_filter_unread))
            .performTextReplacement("Unsaved name")
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.delete"))
        composeRule.onNodeWithTag("folder.delete").performClick()

        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()

        composeRule.onNodeWithTag("folder.delete_dialog").assertDoesNotExist()
        composeRule.onNodeWithText("Unsaved name").assertExists()
        assertTrue(!closed)
        val folderStillExists =
            appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).any {
                it.id == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
            }
        assertTrue(folderStillExists)
    }

    @Test
    fun attentionCategoriesSaveAndGroupDirectChoicesAreExclusive() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        renderEditor(appState, onClose = {})
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.legacyEdit"))
        composeRule.onNodeWithTag("folder.legacyEdit").performClick()

        fun toggle(label: Int) {
            val text = app.getString(label)
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(text))
            composeRule.onNodeWithText(text).performClick()
        }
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
    @Test
    fun existingFolderEditsAutosaveAndBackLeavesDirectly() {
        val appState = appState()
        appState.chatFolderPreferences.foldersFor(ACCOUNT_REF)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule.onNodeWithTag("folder.save").assertDoesNotExist()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.legacyEdit"))
        composeRule.onNodeWithTag("folder.legacyEdit").performClick()
        val label = app.getString(R.string.chat_folder_unread_mentions_only)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(label))
        composeRule.onNodeWithText(label).performClick()
        composeRule.waitForIdle()
        val saved =
            appState.chatFolderPreferences.folderRule(ACCOUNT_REF, ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID)
        assertEquals(true, saved?.unreadMentionsOnly)
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_discard)).assertDoesNotExist()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app).folderRule(ACCOUNT_REF, ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID)
        assertEquals(true, reloaded?.unreadMentionsOnly)
    }

    /** A blank name shows inline validation, other edits still save, and leaving keeps the last valid name. */
    @Test
    fun blankNameKeepsLastSavedNameWhileOtherEditsSave() {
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
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.addDescription"))
        composeRule.onNodeWithTag("folder.addDescription").performClick()
        composeRule.onNodeWithTag("folder.description").performTextReplacement("Later")
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val folder = ChatFolderPreferences(app).foldersFor(ACCOUNT_REF).first { it.id == id }
        assertEquals("Catch up", folder.name)
        assertEquals("Later", folder.description)
    }

    /** New folders keep the explicit Save flow, so leaving a dirty new draft still asks before discarding. */
    @Test
    fun newFolderDraftStillAsksBeforeDiscarding() {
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

    @Test
    fun renamingFolderPreservesUnsupportedRulesAndManualMembership() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        val futureRule = ChatFolderRule(smartFilter = """{"version":99,"root":{}}""")
        val manual = setOf("b".repeat(64))
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", manual, futureRule)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        composeRule.onNodeWithText(app.getString(R.string.chat_list_filter_unread)).performTextReplacement("Future")
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app)
        assertEquals("Future", reloaded.foldersFor(ACCOUNT_REF).first { it.id == id }.name)
        assertEquals(futureRule, reloaded.folderRule(ACCOUNT_REF, id))
        assertEquals(manual, reloaded.membershipFor(ACCOUNT_REF, id))
    }

    @Test
    fun newManualFolderPreservesOrdinaryWindowRulesAndIncludedChats() {
        val appState = appState()
        val manual = setOf("b".repeat(64))
        var closed = false
        renderEditor(appState, { closed = true }, folderId = null, initialManualChatIds = manual)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Personal")
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.add."))
        composeRule.onNodeWithTag("folder.legacyEdit").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.save").performClick()
        assertTrue(closed)
        val reloaded = ChatFolderPreferences(app)
        val folder = reloaded.foldersFor(ACCOUNT_REF).first { it.name == "Personal" }
        assertNull(reloaded.folderRule(ACCOUNT_REF, folder.id)?.smartFilter)
        assertEquals(manual, reloaded.membershipFor(ACCOUNT_REF, folder.id))
    }

    /** Clearing and re-picking a saved quick choice reorders the rule but is not an edit, so Back just closes. */
    @Test
    fun reselectingAClearedQuickChoiceLeavesNothingToDiscard() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        val id = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        store.foldersFor(ACCOUNT_REF)
        val saved = ChatFolderRule(smartFilter = SmartFolderCodec.encode(defaultSmartFolder()))
        store.commitFolderDraft(ACCOUNT_REF, id, null, "", emptySet(), saved)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        val archived = "folder.quick.ARCHIVED.NONE"
        repeat(2) {
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag(archived))
            composeRule.onNodeWithTag(archived).performClick()
        }
        composeRule.onNodeWithTag(archived).assertIsSelected()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_discard)).assertDoesNotExist()
        assertTrue(closed)
    }

    /** An empty group added just before Back, with no recomposition between, keeps the last valid stored rule. */
    @Test
    fun invalidAdvancedEditBeforeBackKeepsLastValidRule() {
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
    @Test
    fun invalidAdvancedEditBeforeDisposalKeepsLastValidRule() {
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
    @Test
    fun validAdvancedEditBeforeBackStillSaves() {
        val appState = appState()
        val saved = saveValidSmartRule(appState)
        var closed = false
        renderEditor(appState, onClose = { closed = true })
        openAdvancedGroupOptions()
        // An incomplete draft, composed: an empty subgroup, then excluding matching chats.
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_group)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.not."))
        composeRule.onNodeWithTag("folder.not.").performClick()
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
    @Test
    fun restoringTheOpeningInvalidRuleKeepsTheSavedRepair() {
        val appState = appState()
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF)
        val repaired = defaultSmartFolder()
        val broken = repaired.copy(children = repaired.children + SmartFolderFilter.Group())
        val brokenRule = ChatFolderRule(smartFilter = SmartFolderCodec.encode(broken))
        store.commitFolderDraft(ACCOUNT_REF, SYSTEM_UNREAD, null, "", emptySet(), brokenRule)
        renderEditor(appState, onClose = {})
        if (composeRule.onAllNodesWithTag("folder.quick.advanced").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("folder.quick.advanced").performClick()
        }
        scrollToEmptyGroupRemoval()
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_remove_group)).performClick()
        composeRule.waitForIdle()
        val storedFilter = { ChatFolderPreferences(app).folderRule(ACCOUNT_REF, SYSTEM_UNREAD)?.smartFilter }
        assertEquals(repaired, storedFilter()?.let(SmartFolderCodec::decode))
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.options."))
        composeRule.onNodeWithTag("folder.options.").performClick()
        val addGroup = app.getString(R.string.smart_folder_group)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(addGroup))
        composeRule.onNodeWithText(addGroup).performClick()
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

    private fun saveValidSmartRule(appState: WhiteNoiseAppState): ChatFolderRule {
        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF)
        val saved = ChatFolderRule(smartFilter = SmartFolderCodec.encode(defaultSmartFolder()))
        store.commitFolderDraft(ACCOUNT_REF, SYSTEM_UNREAD, null, "", emptySet(), saved)
        return requireNotNull(store.folderRule(ACCOUNT_REF, SYSTEM_UNREAD))
    }

    private fun openAdvancedGroupOptions() {
        composeRule
            .onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
            .performScrollToNode(hasTestTag("folder.quick.advanced"))
        composeRule.onNodeWithTag("folder.quick.advanced").performClick()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.options."))
        composeRule.onNodeWithTag("folder.options.").performClick()
        val addGroup = app.getString(R.string.smart_folder_group)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(addGroup))
    }

    /** Adds an empty, invalid subgroup and stops the clock so no recomposition observes it. */
    private fun addEmptyGroupWithoutRecomposing() {
        openAdvancedGroupOptions()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText(app.getString(R.string.smart_folder_group)).performClick()
    }

    /** A new folder's first filter opens quick controls, and the condition tree appears only behind Advanced. */
    @Test
    fun newFolderEntersAutomaticRulesOnlyAfterExplicitChoice() {
        val appState = appState()
        renderEditor(appState, {}, folderId = null)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Advanced")
        openFilterSheet()
        composeRule.onNodeWithTag("folder.addField.MENTIONS").performClick()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.onNodeWithTag("folder.quick.MENTIONS.PRESENT").assertIsSelected()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule
            .onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
            .performScrollToNode(hasTestTag("folder.quick.advanced"))
        composeRule.onNodeWithTag("folder.quick.advanced").performClick()
        composeRule.onNodeWithTag("folder.group.").assertExists()
        composeRule.onNodeWithTag("folder.save").performClick()
        val reloaded = ChatFolderPreferences(app)
        val folder = reloaded.foldersFor(ACCOUNT_REF).first { it.name == "Advanced" }
        assertTrue(reloaded.folderRule(ACCOUNT_REF, folder.id)?.smartFilter != null)
    }

    private fun openFilterSheet() {
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.add."))
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
    }

    private fun renderEditor(
        appState: WhiteNoiseAppState,
        onClose: () -> Unit,
        folderId: String? = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID,
        initialManualChatIds: Set<String> = emptySet(),
        shown: State<Boolean> = mutableStateOf(true),
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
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
        }
        composeRule.waitForIdle()
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = app,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = listOf(activeAccount()),
            activeAccountRef = ACCOUNT_REF,
        )

    /** Builds the running local-signing active account summary. */
    private fun activeAccount() =
        AccountSummaryFfi(
            label = ACCOUNT_REF,
            accountIdHex = ACCOUNT_HEX,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private class InMemoryDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "acct-a"
        const val SYSTEM_UNREAD = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        val ACCOUNT_HEX = "a".repeat(64)
    }
}
