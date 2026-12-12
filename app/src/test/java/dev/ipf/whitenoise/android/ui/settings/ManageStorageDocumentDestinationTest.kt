package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationMode
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreference
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ManageStorageDocumentDestinationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun storageSettingDisplaysCurrentDestinationAndSelectsOptions() {
        val selected = mutableListOf<DocumentSaveDestinationMode>()
        composeRule.setUiOtherContent {
            ManageStorageContent(
                appState = WhiteNoiseAppState(context),
                state = ManageStorageUiState(),
                onBack = {},
                actions =
                    ManageStorageActions(
                        onRefresh = {},
                        onAction = {},
                        onOpenList = {},
                        onLoadMoreChats = {},
                        documentDestination =
                            StorageDocumentDestinationState(
                                preference =
                                    DocumentSaveDestinationPreference(
                                        mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                                        folderTreeUri = "content://test/tree/projects",
                                        folderDisplayName = "Projects",
                                    ),
                                folderAvailable = true,
                            ),
                        onSelectDocumentDestination = { selected += it },
                    ),
            )
        }

        composeRule
            .onNodeWithTag("storage.list")
            .performScrollToNode(hasTestTag("storage.document_destination.action"))
        composeRule.onNodeWithText("Projects", substring = true, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("storage.document_destination.action").performClick()
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.storage_document_destination_ask)).performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()

        assertEquals(listOf(DocumentSaveDestinationMode.ASK_EACH_TIME), selected)
    }

    @Test
    fun revokedChosenFolderShowsUnavailableStateAndAllowsRechoosing() {
        val selected = mutableListOf<DocumentSaveDestinationMode>()
        composeRule.setUiOtherContent {
            ManageStorageContent(
                appState = WhiteNoiseAppState(context),
                state = ManageStorageUiState(),
                onBack = {},
                actions =
                    ManageStorageActions(
                        onRefresh = {},
                        onAction = {},
                        onOpenList = {},
                        onLoadMoreChats = {},
                        documentDestination =
                            StorageDocumentDestinationState(
                                preference =
                                    DocumentSaveDestinationPreference(
                                        mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                                        folderTreeUri = "content://test/tree/deleted",
                                        folderDisplayName = "Old Folder",
                                    ),
                                folderAvailable = false,
                            ),
                        onSelectDocumentDestination = { selected += it },
                    ),
            )
        }

        composeRule
            .onNodeWithTag("storage.list")
            .performScrollToNode(hasTestTag("storage.document_destination.action"))
        composeRule
            .onNodeWithText(
                context.getString(R.string.storage_document_destination_folder_unavailable_value),
                substring = true,
                useUnmergedTree = true,
            ).assertIsDisplayed()
        composeRule.onNodeWithTag("storage.document_destination.action").performClick()
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(context.getString(R.string.storage_document_destination_choose_folder))
            .performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()

        assertEquals(listOf(DocumentSaveDestinationMode.CHOSEN_FOLDER), selected)
    }
}
