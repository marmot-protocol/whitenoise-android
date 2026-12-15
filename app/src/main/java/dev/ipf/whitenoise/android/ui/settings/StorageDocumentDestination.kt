@file:Suppress("FunctionNaming", "MatchingDeclarationName") // Compose functions use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.conversation.media.AndroidDocumentTreeAccess
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationMode
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreference
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreferences
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentTreeAccess
import dev.ipf.whitenoise.android.ui.conversation.media.openDocumentTreeIntent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI snapshot of the explicit chat-document save destination setting (#5166). */
internal data class StorageDocumentDestinationState(
    val preference: DocumentSaveDestinationPreference = DocumentSaveDestinationPreference(),
    val folderAvailable: Boolean = true,
) {
    val folderAccessLost: Boolean
        get() = preference.mode == DocumentSaveDestinationMode.CHOSEN_FOLDER && !folderAvailable
}

/** Observes the device's document save destination and checks persisted folder access off the main thread. */
@Composable
internal fun rememberStorageDocumentDestinationState(): StorageDocumentDestinationState {
    val access = AndroidDocumentTreeAccess
    return rememberStorageDocumentDestinationState(access)
}

@Composable
internal fun rememberStorageDocumentDestinationState(
    access: DocumentTreeAccess,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): StorageDocumentDestinationState {
    val context = LocalContext.current
    val revision by DocumentSaveDestinationPreferences.revision.collectAsStateWithLifecycle()
    var resumeGeneration by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeGeneration += 1 }
    var state by remember(context) { mutableStateOf(StorageDocumentDestinationState()) }
    LaunchedEffect(context, revision, resumeGeneration, access, ioDispatcher) {
        state =
            withContext(ioDispatcher) {
                val preference = DocumentSaveDestinationPreferences.read(context)
                val treeUri = preference.parsedFolderTreeUri
                val folderAvailable =
                    when {
                        preference.mode != DocumentSaveDestinationMode.CHOSEN_FOLDER -> true
                        treeUri == null -> false
                        else -> access.isAccessible(context, treeUri)
                    }
                StorageDocumentDestinationState(preference = preference, folderAvailable = folderAvailable)
            }
    }
    return state
}

/** Handles choosing Downloads, Ask each time, or picking a persistent writable folder via SAF. */
@Composable
internal fun rememberStorageDocumentDestinationHandler(
    appState: WhiteNoiseAppState,
    preference: DocumentSaveDestinationPreference,
    treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
): (DocumentSaveDestinationMode) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val folderLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val pickedUri = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }
            if (pickedUri == null) {
                appState.presentTransient(R.string.storage_document_destination_cancelled)
                return@rememberLauncherForActivityResult
            }
            persistDestinationChoice(
                scope = scope,
                appState = appState,
                failureTitleRes = R.string.storage_document_destination_folder_failed,
            ) { DocumentSaveDestinationPreferences.setChosenFolder(context, pickedUri, treeAccess) }
        }
    return remember(context, appState, preference, folderLauncher, treeAccess, scope) {
        { mode ->
            when (mode) {
                DocumentSaveDestinationMode.DEFAULT_DOWNLOADS ->
                    persistDestinationChoice(
                        scope = scope,
                        appState = appState,
                        failureTitleRes = R.string.public_jpeg_preview_save_failed,
                    ) { DocumentSaveDestinationPreferences.setDefaultDownloads(context, treeAccess) }
                DocumentSaveDestinationMode.ASK_EACH_TIME ->
                    persistDestinationChoice(
                        scope = scope,
                        appState = appState,
                        failureTitleRes = R.string.public_jpeg_preview_save_failed,
                    ) { DocumentSaveDestinationPreferences.setAskEachTime(context, treeAccess) }
                DocumentSaveDestinationMode.CHOSEN_FOLDER ->
                    launchDocumentTreePicker(
                        launch = { folderLauncher.launch(openDocumentTreeIntent(preference.parsedFolderTreeUri)) },
                        onFailure = { appState.present(R.string.storage_document_destination_folder_failed) },
                    )
            }
        }
    }
}

private fun persistDestinationChoice(
    scope: CoroutineScope,
    appState: WhiteNoiseAppState,
    failureTitleRes: Int,
    persist: () -> Boolean,
) {
    scope.launch {
        val saved = withContext(Dispatchers.IO) { persist() }
        if (saved) {
            appState.presentTransient(R.string.storage_document_destination_saved)
        } else {
            appState.present(failureTitleRes)
        }
    }
}

private inline fun launchDocumentTreePicker(
    launch: () -> Unit,
    onFailure: () -> Unit,
) {
    try {
        launch()
    } catch (_: ActivityNotFoundException) {
        onFailure()
    } catch (_: SecurityException) {
        onFailure()
    } catch (_: IllegalStateException) {
        onFailure()
    } catch (_: IllegalArgumentException) {
        onFailure()
    }
}

/** Storage section for choosing where explicit chat document saves are written. */
internal fun LazyListScope.storageDocumentDestinationItems(
    destination: StorageDocumentDestinationState,
    onOpenPicker: () -> Unit,
) {
    item(key = "storage.saved_documents.header") {
        SettingsSection(stringResource(R.string.storage_saved_documents))
    }
    item(key = "search.ManageStorage.7") {
        SettingsGroup(modifier = Modifier.testTag("storage.document_destination")) {
            row("document_destination") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.storage_document_destination_title),
                    subtitle = storageDocumentDestinationSubtitle(destination),
                    value = storageDocumentDestinationValue(destination),
                    onClick = onOpenPicker,
                    modifier = Modifier.testTag("storage.document_destination.action"),
                    explanation = stringResource(R.string.explanation_privacy_storage_document_destination),
                    leading = { SettingsLeadingIcon(R.drawable.ic_folder_open) },
                )
            }
        }
    }
}

@Composable
private fun storageDocumentDestinationValue(destination: StorageDocumentDestinationState): String =
    when (destination.preference.mode) {
        DocumentSaveDestinationMode.DEFAULT_DOWNLOADS ->
            stringResource(R.string.storage_document_destination_downloads)
        DocumentSaveDestinationMode.CHOSEN_FOLDER ->
            if (destination.folderAccessLost) {
                stringResource(R.string.storage_document_destination_folder_unavailable_value)
            } else {
                destination.preference.folderDisplayName
                    ?: stringResource(R.string.storage_document_destination_chosen_folder)
            }
        DocumentSaveDestinationMode.ASK_EACH_TIME ->
            stringResource(R.string.storage_document_destination_ask)
    }

@Composable
private fun storageDocumentDestinationSubtitle(destination: StorageDocumentDestinationState): String =
    when {
        destination.folderAccessLost ->
            stringResource(R.string.storage_document_destination_folder_unavailable_subtitle)
        destination.preference.mode == DocumentSaveDestinationMode.DEFAULT_DOWNLOADS ->
            stringResource(R.string.storage_document_destination_downloads_subtitle)
        destination.preference.mode == DocumentSaveDestinationMode.CHOSEN_FOLDER ->
            stringResource(R.string.storage_document_destination_folder_subtitle)
        else ->
            stringResource(R.string.storage_document_destination_ask_subtitle)
    }

/** Choice dialog for selecting Default Downloads, Choose folder, or Ask each time. */
@Composable
internal fun StorageDocumentDestinationDialog(
    visible: Boolean,
    destination: StorageDocumentDestinationState,
    onDismiss: () -> Unit,
    onSelect: (DocumentSaveDestinationMode) -> Unit,
) {
    if (!visible) return
    val labels =
        mapOf(
            DocumentSaveDestinationMode.DEFAULT_DOWNLOADS to
                stringResource(R.string.storage_document_destination_downloads),
            DocumentSaveDestinationMode.CHOSEN_FOLDER to
                stringResource(R.string.storage_document_destination_choose_folder),
            DocumentSaveDestinationMode.ASK_EACH_TIME to
                stringResource(R.string.storage_document_destination_ask),
        )
    val chosenSubtitle =
        when {
            destination.folderAccessLost ->
                stringResource(R.string.storage_document_destination_folder_unavailable_subtitle)
            destination.preference.mode == DocumentSaveDestinationMode.CHOSEN_FOLDER &&
                !destination.preference.folderDisplayName.isNullOrBlank() ->
                stringResource(
                    R.string.storage_document_destination_current_folder,
                    destination.preference.folderDisplayName,
                )
            else ->
                stringResource(R.string.storage_document_destination_choose_folder_subtitle)
        }
    val subtitles =
        mapOf(
            DocumentSaveDestinationMode.DEFAULT_DOWNLOADS to
                stringResource(R.string.storage_document_destination_downloads_subtitle),
            DocumentSaveDestinationMode.CHOSEN_FOLDER to chosenSubtitle,
            DocumentSaveDestinationMode.ASK_EACH_TIME to
                stringResource(R.string.storage_document_destination_ask_subtitle),
        )
    ChoiceDialog(
        title = stringResource(R.string.storage_document_destination_title),
        values = DocumentSaveDestinationMode.entries,
        selected = destination.preference.mode,
        label = labels::getValue,
        subtitle = subtitles::getValue,
        supportingText = stringResource(R.string.storage_document_destination_help),
        onDismiss = onDismiss,
        onSelect = { mode ->
            onDismiss()
            if (mode == DocumentSaveDestinationMode.CHOSEN_FOLDER || mode != destination.preference.mode) {
                onSelect(mode)
            }
        },
    )
}
