@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ManageStorageController
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.StorageAction
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.manageStorageAccess
import dev.ipf.whitenoise.android.state.manageStorageEligible
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationMode

/** The list key that opens the account-wide largest-first list instead of one chat's. */
internal const val LARGEST_ATTACHMENTS_LIST = "*"

/** A new controller for every account, runtime or eligibility change, so no figure crosses accounts. */
@Composable
internal fun rememberManageStorageController(
    appState: WhiteNoiseAppState,
    readUsage: Boolean = true,
    readKeepMedia: Boolean = true,
    readChats: Boolean = true,
): ManageStorageController {
    val scope = rememberCoroutineScope()
    val eligible = appState.manageStorageEligible()
    val controller =
        remember(appState.activeAccountRef, appState.runtimeGeneration, eligible) {
            ManageStorageController(appState.manageStorageAccess(), scope)
        }
    DisposableEffect(controller) { onDispose { controller.close() } }
    StorageVisibilityEffect(controller)
    LaunchedEffect(controller, readUsage, readKeepMedia, readChats) {
        controller.refresh(readUsage = readUsage, readKeepMedia = readKeepMedia, readChats = readChats)
    }
    return controller
}

/** Tells [controller] when its page is shown and hidden, so a hidden page stops polling. */
@Composable
internal fun StorageVisibilityEffect(controller: ManageStorageController) {
    LifecycleStartEffect(controller) {
        controller.setVisible(true)
        onStopOrDispose { controller.setVisible(false) }
    }
}

/**
 * Manage Storage: what this profile keeps on the device and the ways to free space. Opening a chat or the largest
 * attachments shows that list as its own Settings page (#4095): the overview opens it through [onOpenList], and the
 * list page passes its id as [openList]. Back returns to the overview with fresh figures.
 */
@Composable
internal fun ManageStorageScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    openList: String? = null,
    onOpenList: (String) -> Unit = {},
) {
    val isOverview = openList == null
    val readChats = isOverview || openList != LARGEST_ATTACHMENTS_LIST
    val controller =
        rememberManageStorageController(
            appState = appState,
            readUsage = isOverview,
            readKeepMedia = isOverview,
            readChats = readChats,
        )
    val state by controller.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(state.outcome) {
        state.outcome?.let {
            appState.present(storageOutcomeText(context, it))
            controller.outcomeShown()
        }
    }
    if (isOverview) {
        val documentDestination = rememberStorageDocumentDestinationState()
        val onSelectDocumentDestination =
            rememberStorageDocumentDestinationHandler(appState, documentDestination.preference)
        ManageStorageContent(
            appState = appState,
            state = state,
            onBack = onBack,
            actions =
                ManageStorageActions(
                    ownerKey = controller,
                    onRefresh = controller::refresh,
                    onAction = { controller.perform(it) },
                    onOpenList = onOpenList,
                    onLoadMoreChats = controller::loadMoreChats,
                    documentDestination = documentDestination,
                    onSelectDocumentDestination = onSelectDocumentDestination,
                ),
        )
    } else {
        StoredAttachmentsRoute(
            appState = appState,
            storage = state,
            groupIdHex = openList.takeUnless { it == LARGEST_ATTACHMENTS_LIST },
            onBack = onBack,
            onAction = { controller.perform(it, readKeepMedia = false, readChats = readChats) },
        )
    }
}

/** What the overview can ask its owner to do. */
internal data class ManageStorageActions(
    val onRefresh: () -> Unit,
    val onAction: (StorageAction) -> Unit,
    val onOpenList: (String) -> Unit,
    val onLoadMoreChats: () -> Unit,
    val ownerKey: Any? = Unit,
    val documentDestination: StorageDocumentDestinationState = StorageDocumentDestinationState(),
    val onSelectDocumentDestination: (DocumentSaveDestinationMode) -> Unit = {},
)

/** The overview: usage, free-up actions, Keep media, saved documents and chats by size, with its confirmations. */
@Composable
internal fun ManageStorageContent(
    appState: WhiteNoiseAppState,
    state: ManageStorageUiState,
    onBack: () -> Unit,
    actions: ManageStorageActions,
) {
    val dialogs = rememberStorageDialogs(actions.ownerKey)
    var documentDestinationPicker by rememberSaveable { mutableStateOf(false) }
    SettingsScaffold(title = stringResource(R.string.manage_storage_title), onBack = onBack) {
        SettingsList(listTag = "storage.list") {
            storageUsageItems(state, actions.onRefresh)
            storageFreeUpItems(state, dialogs, actions.onOpenList)
            storageKeepMediaItems(state, dialogs)
            storageDocumentDestinationItems(actions.documentDestination) {
                documentDestinationPicker = true
            }
            storageChatItems(appState, state, actions)
        }
    }
    StorageOverviewDialogs(state, dialogs, actions.onAction)
    StorageDocumentDestinationDialog(
        visible = documentDestinationPicker,
        destination = actions.documentDestination,
        onDismiss = { documentDestinationPicker = false },
        onSelect = actions.onSelectDocumentDestination,
    )
}
