package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.ChatPickerRow
import dev.ipf.whitenoise.android.ui.chats.liveChatListItem
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Searchable list of people or chats in a sheet. With [onSelect] and [multiple] each row toggles a checkbox; with
 * [onSelect] alone a row is chosen and the caller closes; without it the rows only read. [onDone] pins a Done button.
 * Items that carry a [WhiteNoisePickerItem.chat] draw the chat list's own row through [appState].
 */
@Composable
fun WhiteNoiseEntityPickerSheet(
    title: String,
    items: List<WhiteNoisePickerItem>,
    onDismiss: () -> Unit,
    onSelect: ((String) -> Unit)? = null,
    selectedIds: Set<String> = emptySet(),
    multiple: Boolean = false,
    onDone: (() -> Unit)? = null,
    description: String? = null,
    searchTag: String = "entity.search",
    rowTagPrefix: String = "entity.choice",
    appState: WhiteNoiseAppState? = null,
) {
    val search = rememberSaveable(title) { mutableStateOf("") }
    val selectedCount = if (multiple && onSelect != null) items.count { it.id in selectedIds } else 0
    var showingSelected by rememberSelectedFilterState(title, selectedCount = selectedCount, query = search.value)
    // An emptied selection falls back to the whole list.
    val narrowed = showingSelected && selectedCount > 0
    val visible = rememberEntityPickerRows(items, search.value, selectedIds.takeIf { narrowed }, appState)
    WhiteNoiseEntityPickerSheet(search, title, description, searchTag, onDismiss) { terminal ->
        WhiteNoiseSelectedFilter(selectedCount, narrowed, { show ->
            if (show) search.value = ""
            showingSelected = show
        })
        WhiteNoiseEntityPickerList(visible, selectedIds, multiple, onSelect, terminal, rowTagPrefix, appState)
        if (onDone != null) {
            WhiteNoiseButton(
                onClick = { terminal.close(onDone) },
                modifier = Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
            ) { Text(selectionConfirmLabel(stringResource(R.string.done), selectedCount)) }
        }
    }
}

/** Shared search and dismissal for both title-filtered entities and pre-ranked member rows. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhiteNoiseEntityPickerSheet(
    search: MutableState<String>,
    title: String,
    description: String?,
    searchTag: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.(SheetTerminalMotion) -> Unit,
) {
    val windowHeightPx = LocalWindowInfo.current.containerSize.height
    val maxHeight = with(LocalDensity.current) { (windowHeightPx * SHEET_HEIGHT_SHARE).toDp() }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheet)
    val close = { terminal.close(onDismiss) }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        interactionEnabled = terminal.acceptsInput,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .then(if (terminal.acceptsInput) Modifier else Modifier.clearAndSetSemantics {})
                .onPreviewKeyEvent { !terminal.acceptsInput }
                .pointerInput(terminal) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (!terminal.acceptsInput) event.changes.forEach { it.consume() }
                        }
                    }
                },
        ) {
            WhiteNoiseSheetHeader(title, onClose = close)
            if (description != null) {
                EmojiLabel(
                    description,
                    Modifier.padding(horizontal = WhiteNoiseSpacing.Section, vertical = WhiteNoiseSpacing.Related),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            WhiteNoiseCompactSearchField(
                value = search.value,
                onValueChange = { if (terminal.acceptsInput) search.value = it },
                placeholder = stringResource(R.string.folder_search),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                            vertical = WhiteNoiseSpacing.Related,
                        ).testTag(searchTag),
            )
            content(terminal)
        }
    }
}

/** The scrolling rows of the sheet; a single choice reports the chosen id immediately while closing the sheet. */
@Composable
private fun ColumnScope.WhiteNoiseEntityPickerList(
    visible: List<WhiteNoisePickerItem>,
    selectedIds: Set<String>,
    multiple: Boolean,
    onSelect: ((String) -> Unit)?,
    terminal: SheetTerminalMotion,
    rowTagPrefix: String,
    appState: WhiteNoiseAppState?,
) {
    WhiteNoiseLazyColumn(
        modifier =
            Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .testTag("entity.list")
                .semantics { collectionInfo = CollectionInfo(visible.size, 1) },
        contentPadding = PaddingValues(vertical = WhiteNoiseSpacing.Related),
    ) {
        if (visible.isEmpty()) item { WhiteNoiseEmptyState(stringResource(R.string.no_matches)) }
        itemsIndexed(visible, key = { _, item -> item.id }) { index, item ->
            WhiteNoiseEntityPickerItemRow(
                item = item,
                index = index,
                count = visible.size,
                checked = item.id in selectedIds,
                multiple = multiple,
                onSelect =
                    onSelect?.let { select ->
                        { id ->
                            if (terminal.acceptsInput) {
                                if (multiple) select(id) else terminal.close(id, select)
                            }
                        }
                    },
                tag = "$rowTagPrefix.${item.id}",
                appState = appState,
            )
        }
    }
}

/** A chat item with [appState] draws the chat list's current row; any other item draws a [WhiteNoisePickerRow]. */
@Composable
private fun WhiteNoiseEntityPickerItemRow(
    item: WhiteNoisePickerItem,
    index: Int,
    count: Int,
    checked: Boolean,
    multiple: Boolean,
    onSelect: ((String) -> Unit)?,
    tag: String,
    appState: WhiteNoiseAppState?,
) {
    val chat = item.chat
    if (chat != null && appState != null) {
        ChatPickerRow(
            appState = appState,
            item = appState.liveChatListItem(chat),
            selected = checked,
            onToggle = { onSelect?.invoke(item.id) },
            title = item.title,
            enabled = item.enabled,
            selectable = onSelect != null,
            testTag = tag,
        )
    } else {
        WhiteNoisePickerRow(item, index, count, checked, multiple, onSelect, Modifier.testTag(tag))
    }
}

/**
 * One full-width row with, for multi-select, a leading checkbox, then an avatar and title. Shared by this sheet and by
 * pages that list people inline, such as the smart-folder people filter, so both rows read and toggle alike.
 */
@Composable
internal fun WhiteNoisePickerRow(
    item: WhiteNoisePickerItem,
    index: Int,
    count: Int,
    checked: Boolean,
    multiple: Boolean,
    onSelect: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val interaction =
        when {
            onSelect == null -> Modifier
            multiple ->
                Modifier.toggleable(
                    value = checked,
                    enabled = item.enabled,
                    role = Role.Checkbox,
                    onValueChange = { onSelect(item.id) },
                )
            else -> Modifier.toggleable(value = false, enabled = item.enabled, role = Role.Button) { onSelect(item.id) }
        }
    WithPicturePermission(item.pictures) {
        PersonRow(
            index = index,
            count = count,
            title = item.title,
            subtitle = null,
            avatarSeed = item.avatarSeed,
            officialAccount = item.officialAccount,
            avatarUrl = item.avatarUrl,
            allowRemoteAvatarFetch =
                item.allowRemoteAvatarFetch && item.pictures?.mayRequest(item.officialAccount) != false,
            // A person's published picture loads for the account that looks at it, or MDK would not be asked at all.
            avatarDomain =
                if (item.officialAccount != null) AvatarImageLoader.publicProfiles() else MediaTrustDomain.Unique,
            modifier = modifier.then(interaction).semantics { collectionItemInfo = CollectionItemInfo(index, 1, 0, 1) },
            enabled = item.enabled,
            selectionIndicator = if (multiple && onSelect != null) ToggleableState(checked) else null,
        )
    }
}

/**
 * One selectable entity: a stable id, its display title and an avatar identity. [pictures] is the permission for a
 * person who is listed because of a chat. Its row asks it what to draw, so the item needs no copy of the answer.
 */
data class WhiteNoisePickerItem(
    val id: String,
    val title: String,
    val avatarSeed: String = id,
    val avatarUrl: String? = null,
    val enabled: Boolean = true,
    val chat: ChatListItem? = null,
    // A folder or chat can use the same avatar seed as a person. Only an explicit account can be verified.
    val officialAccount: String? = null,
    val allowRemoteAvatarFetch: Boolean = true,
    val searchNpub: String? = null,
    val pictures: PicturePermission? = null,
) {
    companion object {
        /** A person has an explicit account even when the selection ID uses a different case. */
        internal fun person(
            accountIdHex: String,
            title: String,
            avatarUrl: String? = null,
            id: String = accountIdHex,
            allowRemoteAvatarFetch: Boolean = true,
            searchNpub: String? = null,
            pictures: PicturePermission? = null,
        ): WhiteNoisePickerItem =
            WhiteNoisePickerItem(
                id = id,
                title = title,
                avatarSeed = accountIdHex,
                avatarUrl = avatarUrl,
                officialAccount = accountIdHex,
                allowRemoteAvatarFetch = allowRemoteAvatarFetch,
                searchNpub = searchNpub,
                pictures = pictures,
            )
    }
}

private const val SHEET_HEIGHT_SHARE = 0.88f
