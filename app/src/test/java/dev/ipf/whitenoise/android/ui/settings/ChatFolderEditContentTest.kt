package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Contract of the folder editor form: Save gating, rule switches, and the rows that open pickers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1400dp-mdpi")
class ChatFolderEditContentTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Core configuration is visible before secondary display preferences. */
    @Test fun membershipAndPreviewPrecedeDisplayPreferences() {
        render(state = editState(name = "Work"))
        composeRule.onNodeWithTag("folder.name").assertExists()
        val content = composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
        val tags =
            listOf("folder.preview", "folder.filters", "folder.includedChats", "folder.sort", "folder.showWhenEmpty")
        val positions =
            tags.map { tag ->
                content.performScrollToNode(hasTestTag(tag))
                val scroll = content.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                val top =
                    composeRule
                        .onNodeWithTag(tag)
                        .fetchSemanticsNode()
                        .boundsInRoot.top
                scroll to top
            }
        assertTrue(
            positions.zipWithNext().all { (earlier, later) ->
                earlier.first < later.first || (earlier.first == later.first && earlier.second < later.second)
            },
        )
    }

    /** Every sort mode is reachable and the default Chats all-active rule remains editable. */
    @Test fun sortingAndAllActiveControlsRouteEdits() {
        val selected = mutableListOf<ChatFolderSort>()
        var includeAll = true
        render(
            editState("Chats").copy(includeAll = true),
            onSort = { selected += it },
            onIncludeAll = { includeAll = it },
        )
        ChatFolderSort.entries.forEach { sort ->
            composeRule.onNodeWithTag("folder.sort.${sort.name}").assertDoesNotExist()
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.sort"))
            composeRule.onNodeWithTag("folder.sort").performClick()
            composeRule
                .onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
                .performScrollToNode(hasTestTag("folder.sort.${sort.name}"))
            composeRule.onNodeWithTag("folder.sort.${sort.name}").performClick()
        }
        assertEquals(ChatFolderSort.entries, selected)
        openSavedFilters()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.includeAll"))
        composeRule.onNodeWithTag("folder.includeAll").assertIsOn().performClick()
        assertEquals(false, includeAll)
    }

    /** Checks that a manual folder can include active chats through the preset menu. */
    @Test fun manualFolderOffersAllActiveThroughPresets() {
        var includeAll = false
        render(editState("Work"), onIncludeAll = { includeAll = it })
        composeRule.onNodeWithTag("folder.filters").performClick()
        composeRule.onNodeWithTag("folder.includeAll").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.legacy").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.presets").performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_all_active)).performClick()
        composeRule.runOnIdle { assertTrue(includeAll) }
    }

    @Test fun saveDisabledWhenNameBlank() {
        render(state = editState(name = "   "))
        composeRule.onNodeWithText(app.getString(R.string.save)).assertIsNotEnabled()
    }

    /** The screen title reads New folder exactly once; there is no separate details heading. */
    @Test fun editorUsesTheScreenTitleOnly() {
        render(state = editState(name = "Work"))
        composeRule.onAllNodesWithText(app.getString(R.string.folder_new_title)).assertCountEquals(1)
        composeRule.onAllNodesWithText(app.getString(R.string.details)).assertCountEquals(0)
    }

    /** Save is enabled once the name has text. */
    @Test fun saveEnabledWhenNameNonBlank() {
        render(state = editState(name = "Work"))
        composeRule.onNodeWithText(app.getString(R.string.save)).assertIsEnabled()
    }

    /** Category labels expose checked state through their single switch target. */
    @Test fun switchRowsExposeLabelsAndCheckedState() {
        render(state = editState(name = "Work", unreadOnly = true, groupsOnly = true))
        openSavedFilters()
        val categories =
            listOf(
                R.string.chat_folder_unread_only to true,
                R.string.chat_folder_unread_mentions_only to false,
                R.string.chat_folder_pinned_only to false,
                R.string.chat_folder_groups_only to true,
                R.string.chat_folder_direct_chats_only to false,
                R.string.chat_folder_archived_only to false,
                R.string.chat_folder_include_muted to false,
            )
        categories.forEach { (label, checked) ->
            val text = app.getString(label)
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(text))
            val node = composeRule.onNodeWithText(text)
            if (checked) node.assertIsOn() else node.assertIsOff()
        }
    }

    /** Included chats shows its count and opens the chat picker. */
    @Test fun manualChatsRowOpensPicker() {
        var opened = false
        render(state = editState(name = "Work", manualChatCount = 3), onOpenManualChats = { opened = true })
        val included = hasText(app.getString(R.string.smart_folder_always_include))
        composeRule.onNode(included and hasText("3") and hasClickAction()).performClick()
        assertEquals(true, opened)
    }

    /** Excluded chats appears only while the folder has exclusions, then opens its list. */
    @Test fun excludedChatsRowShowsOnlyWithExclusionsAndOpens() {
        render(state = editState(name = "Work", isNew = false))
        composeRule.onAllNodesWithText(app.getString(R.string.folder_excluded_chats)).assertCountEquals(0)
    }

    @Test fun excludedChatsRowOpensList() {
        var opened = false
        render(
            state = editState(name = "Work", isNew = false, excludedChatCount = 2),
            onOpenExcluded = { opened = true },
        )
        composeRule
            .onAllNodes(hasText(app.getString(R.string.folder_excluded_chats)) and hasText("2") and hasClickAction())[0]
            .performClick()
        assertEquals(true, opened)
    }

    /** People shows its count and opens the people picker. */
    @Test fun peopleRowOpensPicker() {
        var opened = false
        render(state = editState(name = "Work", peopleCount = 2), onOpenPeople = { opened = true })
        openSavedFilters()
        val people = hasText(app.getString(R.string.chat_folder_people)) and hasClickAction() and hasText("2")
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(people)
        composeRule
            .onAllNodes(hasText(app.getString(R.string.chat_folder_people)) and hasText("2") and hasClickAction())[0]
            .performClick()
        assertEquals(true, opened)
    }

    /** Preview shows how many chats the draft matches and opens the preview list. */
    @Test fun previewRowShowsCountAndOpens() {
        var opened = false
        render(state = editState(name = "Work", previewCount = 4), onOpenPreview = { opened = true })
        val count = app.resources.getQuantityString(R.plurals.chat_folder_chat_count, 4, 4)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(count))
        val preview = hasText(app.getString(R.string.folder_loaded_preview))
        composeRule.onAllNodes(preview and hasText(count) and hasClickAction())[0].performClick()
        assertEquals(true, opened)
    }

    /** An error message renders beneath the fields in the error colour. */
    @Test fun errorTextIsShownWhenPresent() {
        render(state = editState(name = "Work", error = app.getString(R.string.folder_save_failed)))
        composeRule.onNodeWithText(app.getString(R.string.folder_save_failed)).assertExists()
    }

    @Test fun deleteActionIsHiddenForNewFolders() {
        render(state = editState(name = "New", isNew = true))
        composeRule.onNodeWithTag("folder.delete").assertDoesNotExist()
    }

    @Test fun deleteActionIsAvailableForExistingFolders() {
        var deleteRequested = false
        render(state = editState(name = "Work", isNew = false), onDelete = { deleteRequested = true })
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.delete"))
        composeRule.onNodeWithTag("folder.delete").assertIsEnabled().performClick()
        assertEquals(true, deleteRequested)
    }

    @Test fun deleteFailureShowsErrorAndKeepsRetryAvailable() {
        var retryRequested = false
        render(
            state = editState(name = "Work", isNew = false, error = app.getString(R.string.folder_delete_failed)),
            onDelete = { retryRequested = true },
        )
        composeRule.onNodeWithText(app.getString(R.string.folder_delete_failed)).assertExists()
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.delete"))
        composeRule.onNodeWithTag("folder.delete").assertIsEnabled().performClick()
        assertEquals(true, retryRequested)
    }

    /** Opens the saved switches through the single Filters row. */
    private fun openSavedFilters() {
        val content = composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
        content.performScrollToNode(hasTestTag("folder.filters"))
        composeRule.onNodeWithTag("folder.filters").performClick()
        composeRule.onNodeWithTag("folder.includeAll").assertDoesNotExist()
        content.performScrollToNode(hasTestTag("folder.legacy"))
        composeRule.onNodeWithTag("folder.legacy").performClick()
    }

    private fun editState(
        name: String,
        description: String = "",
        keyword: String = "",
        unreadOnly: Boolean = false,
        includeMuted: Boolean = false,
        groupsOnly: Boolean = false,
        archivedOnly: Boolean = false,
        manualChatCount: Int = 0,
        excludedChatCount: Int = 0,
        peopleCount: Int = 0,
        previewCount: Int = 0,
        isNew: Boolean = true,
        error: String? = null,
    ) = ChatFolderEditFormState(
        isNew = isNew,
        name = TextFieldState(name),
        description = TextFieldState(description),
        keyword = TextFieldState(keyword),
        unreadOnly = unreadOnly,
        includeMuted = includeMuted,
        groupsOnly = groupsOnly,
        archivedOnly = archivedOnly,
        manualChatCount = manualChatCount,
        excludedChatCount = excludedChatCount,
        peopleCount = peopleCount,
        previewCount = previewCount,
        canSave = name.isNotBlank(),
        error = error,
    )

    /** Composes the surface under test with the given fixture. */
    private fun render(
        state: ChatFolderEditFormState,
        onOpenManualChats: () -> Unit = {},
        onOpenPeople: () -> Unit = {},
        onOpenPreview: () -> Unit = {},
        onSave: () -> Unit = {},
        onDelete: () -> Unit = {},
        onBack: () -> Unit = {},
        onSort: (ChatFolderSort) -> Unit = {},
        onIncludeAll: (Boolean) -> Unit = {},
        onOpenExcluded: () -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            Surface {
                ChatFolderEditContent(
                    state = state,
                    people = emptyList(),
                    resolveKey = { null },
                    onRulesChange = {},
                    onUnreadOnlyChange = {},
                    onIncludeMutedChange = {},
                    onGroupsOnlyChange = {},
                    onArchivedOnlyChange = {},
                    onUnreadMentionsOnlyChange = {},
                    onDirectChatsOnlyChange = {},
                    onPinnedOnlyChange = {},
                    onOpenManualChats = onOpenManualChats,
                    onOpenPeople = onOpenPeople,
                    onOpenPreview = onOpenPreview,
                    onOpenExcluded = onOpenExcluded,
                    onSave = onSave,
                    onDelete = onDelete,
                    onBack = onBack,
                    onSortChange = onSort,
                    onIncludeAllChange = onIncludeAll,
                )
            }
        }
    }
}
