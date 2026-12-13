package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationMode
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreference
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreferences
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentTreeAccess
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ManageStorageDocumentDestinationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        DocumentSaveDestinationPreferences.setDefaultDownloads(context, MutableTreeAccess())
    }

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

    @Test
    fun destinationStateRefreshesFolderAvailabilityOnLifecycleResume() {
        val treeAccess = MutableTreeAccess(accessible = true)
        val folderUri = Uri.parse("content://dev.ipf.whitenoise.test.saf/tree/primary%3AProjects")
        assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context, folderUri, treeAccess))
        treeAccess.accessibilityChecks = 0

        val lifecycleOwner =
            object : LifecycleOwner {
                val registry = LifecycleRegistry.createUnsafe(this)
                override val lifecycle: Lifecycle = registry
            }
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED

        val initialCheck = CountDownLatch(1)
        treeAccess.onChecked = { initialCheck.countDown() }
        var latestState: StorageDocumentDestinationState? = null
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val current = rememberStorageDocumentDestinationState(treeAccess)
                SideEffect { latestState = current }
            }
        }
        composeRule.waitForIdle()
        assertTrue(initialCheck.await(5, TimeUnit.SECONDS))
        composeRule.waitForIdle()
        val initialState = checkNotNull(latestState)
        assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, initialState.preference.mode)
        assertFalse(initialState.folderAccessLost)
        val checksBeforePause = treeAccess.accessibilityChecks

        composeRule.runOnIdle { lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }
        val resumeCheck = CountDownLatch(1)
        treeAccess.accessible = false
        treeAccess.onChecked = { resumeCheck.countDown() }
        composeRule.runOnIdle { lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.waitForIdle()
        assertTrue(resumeCheck.await(5, TimeUnit.SECONDS))
        composeRule.waitForIdle()

        assertTrue(treeAccess.accessibilityChecks > checksBeforePause)
        assertTrue(checkNotNull(latestState).folderAccessLost)
    }

    @Test
    fun reopeningDestinationStateWhileSlowValidationHoldsLockDoesNotBlockMainThread() {
        val validationEntered = CountDownLatch(1)
        val allowValidationFinish = CountDownLatch(1)
        val postValidationCheck = CountDownLatch(1)
        val folderUri = Uri.parse("content://dev.ipf.whitenoise.test.saf/tree/primary%3ASlowFolder")
        val slowAccess =
            MutableTreeAccess(accessible = true).apply {
                onChecked = {
                    if (validationEntered.count > 0) {
                        validationEntered.countDown()
                        allowValidationFinish.await(5, TimeUnit.SECONDS)
                    } else {
                        postValidationCheck.countDown()
                    }
                }
            }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val setterFuture =
                executor.submit<Boolean> {
                    DocumentSaveDestinationPreferences.setChosenFolder(context, folderUri, slowAccess)
                }
            assertTrue(validationEntered.await(5, TimeUnit.SECONDS))

            val stateUpdated = CountDownLatch(1)
            var latestState: StorageDocumentDestinationState? = null
            composeRule.setUiOtherContent {
                val current = rememberStorageDocumentDestinationState(slowAccess)
                SideEffect {
                    latestState = current
                    if (current.preference.mode == DocumentSaveDestinationMode.CHOSEN_FOLDER) {
                        stateUpdated.countDown()
                    }
                }
            }
            // Composition must finish on the main thread even while mutationLock is held by slow validation.
            composeRule.waitForIdle()
            assertEquals(DocumentSaveDestinationMode.DEFAULT_DOWNLOADS, checkNotNull(latestState).preference.mode)

            allowValidationFinish.countDown()
            assertTrue(setterFuture.get(5, TimeUnit.SECONDS))
            assertTrue(postValidationCheck.await(5, TimeUnit.SECONDS))
            composeRule.waitForIdle()
            assertTrue(stateUpdated.await(5, TimeUnit.SECONDS))
            assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, checkNotNull(latestState).preference.mode)
            assertFalse(checkNotNull(latestState).folderAccessLost)
        } finally {
            allowValidationFinish.countDown()
            executor.shutdownNow()
        }
    }

    private class MutableTreeAccess(
        @Volatile var accessible: Boolean = true,
    ) : DocumentTreeAccess {
        @Volatile var accessibilityChecks: Int = 0

        @Volatile var onChecked: (() -> Unit)? = null

        override fun takePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) = Unit

        override fun releasePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) = Unit

        override fun isAccessible(
            context: Context,
            treeUri: Uri,
        ): Boolean {
            accessibilityChecks += 1
            val result = accessible
            onChecked?.invoke()
            return result
        }

        override fun resolveDisplayName(
            context: Context,
            treeUri: Uri,
        ): String = "Projects"

        override fun listChildDisplayNames(
            context: Context,
            treeUri: Uri,
        ): Set<String> = emptySet()

        override fun createDocument(
            context: Context,
            treeUri: Uri,
            mimeType: String,
            displayName: String,
        ): Uri? = null

        override fun deleteDocument(
            context: Context,
            documentUri: Uri,
        ): Boolean = true
    }
}
