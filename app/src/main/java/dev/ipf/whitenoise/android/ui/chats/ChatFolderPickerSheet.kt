package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.settings.chatFolderDisplayName
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorder
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first

/**
 * Add to folder as a bottom sheet: leading tri-state checkboxes over manual membership, New folder, and Done, which
 * saves any change (or just closes without one). A failed save keeps the sheet open with the error.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun ChatFolderPickerSheet(
    appState: WhiteNoiseAppState,
    targetChatIds: List<String>,
    onCreateFolder: () -> Unit,
    onDismiss: () -> Unit,
    ruleMatchedFolderIds: Set<String> = emptySet(),
) {
    val account = remember(appState, targetChatIds) { appState.activeAccountRef }
    val runtime = remember(appState, targetChatIds) { appState.runtimeGeneration }
    val store = appState.chatFolderPreferences
    val draft =
        rememberSaveable(appState, targetChatIds, saver = ChatFolderAssignmentDraft.saver) {
            ChatFolderAssignmentDraft(account.orEmpty(), runtime, targetChatIds)
        }
    val session =
        remember(appState, targetChatIds, draft) {
            ChatFolderAssignmentSession(account.orEmpty(), targetChatIds, store, draft, runtime) {
                val sameOwner =
                    account != null && appState.activeAccountRef == account && appState.runtimeGeneration == runtime
                val available =
                    !appState.signOutInProgress &&
                        !appState.wipeInProgress &&
                        appState.retainedAccountReactivationRef == null
                sameOwner && available
            }
        }
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(session) { onDispose { session.dispose() } }
    LaunchedEffect(
        appState.activeAccountRef,
        appState.runtimeGeneration,
        appState.signOutInProgress,
        appState.wipeInProgress,
        appState.retainedAccountReactivationRef,
    ) {
        if (!session.isAvailable()) dismiss()
    }
    if (!session.isAvailable()) return
    val storeState by store.state.collectAsState()
    val folders = remember(storeState, account) { account?.let(store::foldersFor).orEmpty() }
    var failed by remember(session) { mutableStateOf(false) }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheet, session)
    // A swipe or Back ends the session as the sheet starts to hide, before Material reports the dismissal.
    LaunchedEffect(sheet, session) {
        snapshotFlow { sheet.targetValue }.dropWhile { it == SheetValue.Hidden }.first { it == SheetValue.Hidden }
        session.dispose()
    }
    // Closing ends the session first, so a save captured in the same frame cannot write.
    val close = {
        session.dispose()
        terminal.close { dismiss() }
    }
    // Done with nothing changed just closes; otherwise it saves once and stays open with the error if that fails.
    val done = {
        when {
            !terminal.acceptsInput -> Unit
            !session.isCurrent() || session.intents.isEmpty() -> close()
            session.trySave() -> close()
            else -> failed = true
        }
    }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        interactionEnabled = terminal.acceptsInput,
    ) {
        WhiteNoiseSheetHeader(stringResource(R.string.chat_list_action_add_to_folder), onClose = close)
        Column(
            Modifier
                .heightIn(max = FolderPickerMaxHeight)
                .fadingVerticalScroll(rememberScrollState()),
        ) {
            folders.forEachIndexed { index, folder ->
                val membership = account?.let { store.membershipFor(it, folder.id) }.orEmpty()
                val state =
                    session.intents[folder.id]?.let { if (it) ToggleableState.On else ToggleableState.Off }
                        ?: chatFolderTriState(draft.targets, membership)
                ChatFolderChoiceRow(
                    name = chatFolderDisplayName(folder),
                    ruleMatched = folder.id in ruleMatchedFolderIds,
                    state = state,
                    index = index,
                    count = folders.size,
                    tag = "chat.folderChoice.${folder.id}",
                    onToggle = {
                        failed = false
                        session.choose(folder.id, state != ToggleableState.On)
                    },
                )
            }
            TextButton(
                onClick = { session.leave(onCreateFolder) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                        .testTag("chat.folderCreate"),
            ) {
                Icon(painterResource(R.drawable.ic_add), null, Modifier.size(FolderPickerIconSize))
                Spacer(Modifier.width(WhiteNoiseSpacing.FormField))
                Text(stringResource(R.string.chat_folder_new), Modifier.weight(1f))
            }
        }
        if (failed) ChatFolderSaveError()
        WhiteNoiseButton(
            onClick = done,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(WhiteNoiseSpacing.CompactScreenMargin)
                    .testTag("chat.folderSave"),
        ) { Text(stringResource(R.string.done)) }
    }
}

/** Saves the session's changes; a thrown write counts as a failed save. */
@Suppress("TooGenericExceptionCaught")
private fun ChatFolderAssignmentSession.trySave(): Boolean =
    try {
        save()
    } catch (_: Exception) {
        false
    }

/** The error line a failed save leaves above the folder list. */
@Suppress("FunctionNaming")
@Composable
private fun ChatFolderSaveError() {
    Text(
        stringResource(R.string.folder_save_failed),
        color = MaterialTheme.colorScheme.error,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.Section, vertical = WhiteNoiseSpacing.Related)
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** One folder: the shared leading checkbox, the folder icon, its name and whether a rule already includes the chat. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun ChatFolderChoiceRow(
    name: String,
    ruleMatched: Boolean,
    state: ToggleableState,
    index: Int,
    count: Int,
    tag: String,
    onToggle: () -> Unit,
) {
    val shapes = WhiteNoiseListItemDefaults.segmentedShapes(index, count)
    Column(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
        Surface(
            shape = shapes.shape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            modifier = Modifier.amoledSurfaceBorder(shapes.shape),
        ) {
            ListItem(
                headlineContent = { EmojiLabel(name) },
                supportingContent =
                    if (ruleMatched) {
                        { Text(stringResource(R.string.chat_folder_included_by_rule)) }
                    } else {
                        null
                    },
                leadingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        WhiteNoiseSelectionCheckbox(state)
                        Spacer(Modifier.width(Dimens.spaceSm))
                        Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(FolderPickerIconSize))
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier =
                    Modifier
                        .triStateToggleable(state, role = Role.Checkbox, onClick = onToggle)
                        .testTag(tag),
            )
        }
        if (index < count - 1) Spacer(Modifier.height(WhiteNoiseListItemDefaults.segmentedGap))
    }
}

/** On when every target is a manual member, mixed when only some are; rules never alter the checkbox. */
internal fun chatFolderTriState(
    targetChatIds: Collection<String>,
    membership: Set<String>,
): ToggleableState =
    when {
        targetChatIds.isNotEmpty() && targetChatIds.all { it in membership } -> ToggleableState.On
        targetChatIds.any { it in membership } -> ToggleableState.Indeterminate
        else -> ToggleableState.Off
    }

private val FolderPickerMaxHeight = 420.dp
private val FolderPickerIconSize = 24.dp
