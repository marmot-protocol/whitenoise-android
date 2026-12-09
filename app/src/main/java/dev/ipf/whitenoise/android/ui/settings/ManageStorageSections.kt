@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatStorageEntry
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.StorageAction
import dev.ipf.whitenoise.android.state.StorageMigration
import dev.ipf.whitenoise.android.state.StorageUsage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.chats.ChatRowWithTrailing
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The usage panel, a running migration's notice, and a retry row when figures could not be read. */
internal fun LazyListScope.storageUsageItems(
    state: ManageStorageUiState,
    onRefresh: () -> Unit,
) {
    item(key = "search.ManageStorage.1") { StorageUsagePanel(state.usage) }
    state.usage?.migration?.let { migration ->
        item(key = "storage.migration") { StorageMigrationCallout(migration, state.usage) }
    }
    if (state.usageFailed || !state.available) {
        item(key = "storage.usage.failed") {
            SettingsCallout(stringResource(R.string.storage_load_failed), isError = true)
            SettingsGroup {
                row("retry") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(R.string.storage_retry),
                        onClick = onRefresh,
                        enabled = state.available && !state.busy,
                        modifier = Modifier.testTag("storage.retry"),
                        explanation = stringResource(R.string.explanation_privacy_storage_retry),
                        leading = { SettingsLeadingIcon(R.drawable.ic_replay) },
                    )
                }
            }
        }
    }
}

/** Explains a background storage change, nothing is deleted while it runs. */
@Composable
private fun StorageMigrationCallout(
    migration: StorageMigration,
    usage: StorageUsage,
) {
    val bytes = storageBytes(usage.migrationBytes)
    val (title, text) =
        when (migration) {
            StorageMigration.Moving ->
                stringResource(R.string.storage_migration_moving_title) to
                    stringResource(R.string.storage_migration_moving, bytes)
            StorageMigration.Paused ->
                stringResource(R.string.storage_migration_paused_title) to
                    stringResource(R.string.storage_migration_paused, bytes)
            StorageMigration.Compacting ->
                stringResource(R.string.storage_migration_compacting_title) to
                    stringResource(R.string.storage_migration_compacting)
        }
    SettingsCallout(text = text, title = title, modifier = Modifier.testTag("storage.migration"))
}

/** Largest attachments, Remove older attachments and Clear pictures and temporary files. */
internal fun LazyListScope.storageFreeUpItems(
    state: ManageStorageUiState,
    dialogs: StorageDialogs,
    onOpenList: (String) -> Unit,
) {
    val usage = state.usage
    val ready = state.available && !state.busy && usage != null
    val hasAttachments = (usage?.attachmentCount ?: 0) > 0
    item(key = "search.ManageStorage.2") { SettingsSection(stringResource(R.string.storage_free_up_space)) }
    item(key = "search.ManageStorage.3") {
        SettingsGroup(modifier = Modifier.testTag("storage.free_up")) {
            row("largest") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.storage_largest_attachments),
                    onClick = { onOpenList(LARGEST_ATTACHMENTS_LIST) },
                    enabled = ready && hasAttachments,
                    modifier = Modifier.testTag("storage.largest"),
                    explanation =
                        stringResource(R.string.explanation_privacy_storage_largest) + "\n\n" +
                            stringResource(R.string.storage_removal_help),
                    leading = { SettingsLeadingIcon(R.drawable.ic_sort) },
                )
            }
            row("older") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.storage_remove_older),
                    onClick = { dialogs.olderPicker.value = true },
                    enabled = ready && hasAttachments,
                    busy = state.action is StorageAction.RemoveOlder,
                    modifier = Modifier.testTag("storage.remove_older"),
                    explanation =
                        stringResource(R.string.explanation_privacy_storage_remove_older) + "\n\n" +
                            stringResource(R.string.storage_removal_help),
                    leading = { SettingsLeadingIcon(R.drawable.ic_auto_delete) },
                )
            }
            row("cache") { context ->
                // The size leads the subtitle rather than sitting at the end, so the title keeps the row's width at
                // large text sizes, and it is left out until the figures arrive instead of reading as zero.
                val cacheBytes = usage?.clearableCacheBytes?.let { storageBytes(it) }
                val help = stringResource(R.string.storage_clear_cache_subtitle)
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.storage_clear_cache),
                    subtitle = cacheBytes?.let { storageSizeDetail(it, help) } ?: help,
                    onClick = { dialogs.clearCache.value = true },
                    enabled = ready && (usage?.clearableCacheBytes ?: 0) > 0,
                    busy = state.action == StorageAction.ClearCaches,
                    modifier = Modifier.testTag("storage.clear_cache"),
                    explanation = stringResource(R.string.explanation_privacy_storage_clear_cache),
                    leading = { SettingsLeadingIcon(R.drawable.ic_cleaning_services) },
                )
            }
        }
    }
}

/** The account's Keep media window and what changing it does. */
internal fun LazyListScope.storageKeepMediaItems(
    state: ManageStorageUiState,
    dialogs: StorageDialogs,
) {
    item(key = "search.ManageStorage.5") { SettingsSection(stringResource(R.string.storage_automatic_cleanup)) }
    item(key = "search.ManageStorage.6") {
        SettingsGroup(modifier = Modifier.testTag("storage.keep_media")) {
            row("keep") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.storage_keep_media),
                    onClick = { dialogs.keepPicker.value = true },
                    value =
                        state.keepMedia?.let { stringResource(it.labelRes) }
                            ?: stringResource(keepMediaPlaceholder(state.keepMediaFailed)),
                    enabled = state.available && !state.busy && state.keepMedia != null,
                    busy = state.action is StorageAction.SetKeepMedia,
                    modifier = Modifier.testTag("storage.keep_media.action"),
                    explanation = stringResource(R.string.explanation_privacy_storage_keep_media),
                    leading = { SettingsLeadingIcon(R.drawable.ic_history) },
                )
            }
        }
    }
}

/** What the Keep media row shows before its window is known. */
private fun keepMediaPlaceholder(failed: Boolean): Int =
    when (failed) {
        true -> R.string.storage_keep_media_failed
        false -> R.string.storage_calculating
    }

/** Chats by attachment size, paging in as the list nears its end. */
internal fun LazyListScope.storageChatItems(
    appState: WhiteNoiseAppState,
    state: ManageStorageUiState,
    actions: ManageStorageActions,
) {
    item(key = "search.ManageStorage.8") {
        SettingsSection(
            title = stringResource(R.string.storage_chats),
            explanation = stringResource(R.string.storage_chats_help),
        )
    }
    if (state.chats.isNotEmpty()) {
        item(key = "storage.chats") {
            SettingsGroup(modifier = Modifier.testTag("storage.chats")) {
                state.chats.forEach { entry ->
                    row(entry.groupIdHex) { context ->
                        StorageChatRow(appState, entry, context, state.available && !state.busy) {
                            actions.onOpenList(entry.groupIdHex)
                        }
                    }
                }
            }
        }
    }
    item(key = "storage.chats.footer") {
        when {
            state.chatsFailed ->
                StorageListRetry(R.string.storage_chats_failed, enabled = state.available && !state.busy) {
                    if (state.chats.isEmpty()) actions.onRefresh() else actions.onLoadMoreChats()
                }
            state.chatsComplete && state.chats.isEmpty() ->
                SettingsExplainer(stringResource(R.string.storage_no_attachments))
            !state.chatsComplete -> {
                // The footer composes only once scrolled into view, so the next page loads on approach.
                LaunchedEffect(state.chats.size) { actions.onLoadMoreChats() }
                StorageLoadingRow()
            }
            else -> Unit
        }
    }
}

/**
 * From this body text height, 1.5 times its default 16 sp after the system and in-app text sizes, a listed chat's size
 * moves under the row so the title keeps its width.
 */
private val StackedSizeTextHeight = 24.dp

/**
 * One chat with its size. A listed chat is the chat list's own row, so its picture, last message, time and unread
 * count tell similar chats apart; a chat no longer listed keeps a neutral title and its attachment count.
 */
@Composable
private fun StorageChatRow(
    appState: WhiteNoiseAppState,
    entry: ChatStorageEntry,
    context: SettingsRowContext,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val item = LocalStorageChatItems.current(entry.groupIdHex) ?: storageChatItem(appState, entry.groupIdHex)
    val title = storageChatTitle(appState, entry.groupIdHex)
    val explanation = stringResource(R.string.explanation_privacy_storage_chat)
    if (item == null) {
        val count = entry.attachmentCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        SettingsLink(
            context = context,
            title = title,
            subtitle = pluralStringResource(R.plurals.storage_attachment_count, count, entry.attachmentCount),
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.testTag("storage.chat"),
            explanation = explanation,
            leading = null,
            trailing = { StorageChatSize(entry.bytes) },
        )
        return
    }
    ChatRowWithTrailing(
        modifier = Modifier.settingsRowBorder(context).explainOnLongPress(Explanation(title, explanation), enabled),
        shape = context.shapes.shape,
        containerColor = context.containerColor,
        stacked = storageTextHeight() >= StackedSizeTextHeight,
        trailing = {
            StorageChatSize(
                entry.bytes,
                Modifier
                    .clickable(enabled = enabled, onClick = onClick)
                    .minimumInteractiveComponentSize()
                    .padding(start = WhiteNoiseSpacing.Related, end = WhiteNoiseSpacing.CompactScreenMargin),
            )
        },
    ) { rowModifier ->
        ChatRow(
            item = item,
            appState = appState,
            titleOverride = LocalStorageChatTitles.current(entry.groupIdHex),
            isMuted = item.engineMuted(),
            interactionsEnabled = enabled,
            onClick = onClick,
            onOpenProfile = { onClick() },
            modifier = rowModifier,
            rowTestTag = "storage.chat",
        )
    }
}

/** The body text height after the system and in-app text sizes. */
@Composable
private fun storageTextHeight(): Dp {
    val size = MaterialTheme.typography.bodyLarge.fontSize
    return with(LocalDensity.current) { size.toDp() }
}

/** The chat's attachment size and the chevron that opens its attachments. */
@Composable
private fun StorageChatSize(
    bytes: Long,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Text(
            storageBytes(bytes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
    }
}

/** The chat-list row for [groupIdHex] in the active account, including archived chats. */
internal fun storageChatItem(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
): ChatListItem? {
    val matches: (ChatListItem) -> Boolean = { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }
    return appState.chatListItems.firstOrNull(matches) ?: appState.archivedChatListItems.firstOrNull(matches)
}

/** Fixed chat rows for previews and screenshot tests, which have no chat list, null defers to the chat list. */
internal val LocalStorageChatItems = staticCompositionLocalOf<(String) -> ChatListItem?> { { null } }

/** Fixed chat titles for previews and screenshot tests, which have no chat list, null defers to the chat list. */
internal val LocalStorageChatTitles = staticCompositionLocalOf<(String) -> String?> { { null } }

/** The chat's listed title, or a neutral one when the chat is no longer listed. */
@Composable
internal fun storageChatTitle(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
): String =
    LocalStorageChatTitles.current(groupIdHex)
        ?: appState.activeAccountRef?.let { appState.chatTitle(it, groupIdHex) }
        ?: stringResource(R.string.storage_chat_unavailable)
