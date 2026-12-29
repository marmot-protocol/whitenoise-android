@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedAssetFileDescriptor
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead

private val ITEM_LIST_MAX_HEIGHT = 240.dp
private val SHOW_ITEMS = R.string.attachment_collection_show_items
private const val COLLECTION_SUMMARY_ACTIONS_TAG = "conversation.attachment.collection.blocked.actions"

/** What the user can do to one collection operation from its panel. */
internal class AttachmentCollectionPanelActions(
    val onRetryChunk: (String) -> Unit,
    val onRetryFailed: () -> Unit,
    val onSkipFailed: () -> Unit,
    val onCancel: () -> Unit,
    val onResume: () -> Unit,
    val onDiscard: () -> Unit,
)

/** Whether a journaled URI can still be opened for reading using an active watchdog [handle]; call off Main. */
internal fun canReadCollectionUri(
    context: android.content.Context,
    uri: String,
    handle: ProviderReadHandle? = ProviderReadHandle.current(),
): Boolean =
    runCatching {
        val parsed = android.net.Uri.parse(uri)
        val opened =
            if (handle != null) {
                context.contentResolver.openBoundedAssetFileDescriptor(parsed, handle)?.use { true }
            } else {
                context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { true }
            }
        opened == true
    }.getOrDefault(false)

/** Checks whether a collection URI is confirmed unreadable behind the stall watchdog, never hanging on wedged IPC. */
internal suspend fun isCollectionUriUnreadableBounded(
    context: android.content.Context,
    uri: String,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): Boolean {
    val authority =
        runCatching {
            android.net.Uri
                .parse(uri)
                .authority
        }.getOrNull()
    val read =
        runBoundedProviderRead(providerReadTimeoutMs, authority = authority) { handle ->
            canReadCollectionUri(context, uri, handle)
        }
    return read == ProviderReadResult.Completed(false)
}

/**
 * Details and recovery actions for a collection. The progress bar and item list keep
 * their original semantics while pending messages render independently in the transcript.
 * [waitingForConnection] says the device is offline, so the files still to send are held until it is back.
 */
@Composable
internal fun AttachmentCollectionProgress(
    operation: AttachmentCollectionOperation,
    actions: AttachmentCollectionPanelActions,
    modifier: Modifier = Modifier,
    itemsExpanded: MutableState<Boolean>? = null,
    waitingForConnection: Boolean = false,
) {
    // Everything that could be sent was, and only failed items are left for the person to decide on.
    val blocked = operation.phase == CollectionOperationPhase.BLOCKED
    // Items opened while the send ran stay separate from the later summary's Details, which start collapsed (#4161).
    val expansionState = itemsExpanded ?: rememberSaveable(operation.id, blocked) { mutableStateOf(false) }
    var expanded by expansionState
    Surface(
        modifier = modifier.fillMaxWidth().testTag("conversation.attachment.collection.panel"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = if (blocked) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (blocked) {
                AttachmentCollectionFailedSummary(operation, expanded, actions.onRetryFailed) { expanded = !expanded }
            } else {
                AttachmentCollectionHeader(operation, expanded) { expanded = !expanded }
            }
            if (!blocked || expanded) {
                AttachmentCollectionStatus(operation, waitingForConnection)
                AttachmentCollectionActionRow(operation, actions)
            }
            if (expanded) AttachmentCollectionItemList(operation, actions)
        }
    }
}

/** The `sent / total` title with the item toggle and the monotonic progress bar of a running or paused send. */
@Composable
private fun AttachmentCollectionHeader(
    operation: AttachmentCollectionOperation,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val title =
        if (operation.phase == CollectionOperationPhase.PAUSED) {
            stringResource(R.string.attachment_collection_paused, operation.published, operation.total)
        } else {
            stringResource(R.string.attachment_collection_progress, operation.published, operation.total)
        }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onToggle) {
            Text(stringResource(if (expanded) R.string.attachment_collection_hide_items else SHOW_ITEMS))
        }
    }
    LinearProgressIndicator(
        progress = { operation.settled.toFloat() / operation.total.coerceAtLeast(1) },
        modifier = Modifier.fillMaxWidth().testTag("conversation.attachment.collection.progress"),
    )
}

/**
 * The summary of a send with nothing left to try: how many items were sent and how many failed, the one action that
 * retries every failed item, and Details for the other choices and each item. The actions wrap under the text, and
 * then under each other, when a translation or a large font leaves them no room on one line.
 */
@Composable
private fun AttachmentCollectionFailedSummary(
    operation: AttachmentCollectionOperation,
    expanded: Boolean,
    onRetryFailed: () -> Unit,
    onToggle: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("conversation.attachment.collection.blocked"),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(
                R.string.attachment_collection_sent_failed,
                operation.published,
                operation.total,
                operation.failed,
            ),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        FlowRow(modifier = Modifier.testTag(COLLECTION_SUMMARY_ACTIONS_TAG)) {
            TextButton(onClick = onRetryFailed) { Text(stringResource(R.string.attachment_collection_retry_failed)) }
            TextButton(onClick = onToggle) {
                Text(stringResource(if (expanded) R.string.attachment_collection_hide_details else R.string.details))
            }
        }
    }
}

/** The line that explains why nothing is moving, and how many items need picking again. */
@Composable
private fun AttachmentCollectionStatus(
    operation: AttachmentCollectionOperation,
    waitingForConnection: Boolean,
) {
    val style = MaterialTheme.typography.bodySmall
    if (waitingForConnection && operation.phase == CollectionOperationPhase.RUNNING) {
        Text(
            stringResource(R.string.attachment_collection_waiting_connection),
            style = style,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    val unrecoverable = operation.unrecoverableItemIds.size
    if (operation.phase == CollectionOperationPhase.PAUSED && unrecoverable > 0) {
        Text(
            pluralStringResource(R.plurals.attachment_collection_unrecoverable, unrecoverable, unrecoverable),
            style = style,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/**
 * Resume and Discard for a paused operation, Skip failed and Cancel once only failed items are left (the summary
 * has Retry failed), else Cancel.
 */
@Composable
private fun AttachmentCollectionActionRow(
    operation: AttachmentCollectionOperation,
    actions: AttachmentCollectionPanelActions,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            operation.phase == CollectionOperationPhase.PAUSED -> {
                TextButton(onClick = actions.onResume) { Text(stringResource(R.string.attachment_collection_resume)) }
                if (operation.canDiscard) {
                    TextButton(onClick = actions.onDiscard) { Text(stringResource(R.string.discard)) }
                }
            }
            operation.phase == CollectionOperationPhase.BLOCKED -> {
                TextButton(onClick = actions.onSkipFailed) {
                    Text(stringResource(R.string.attachment_collection_skip_failed))
                }
                TextButton(onClick = actions.onCancel) { Text(stringResource(R.string.attachment_collection_cancel)) }
            }
            !operation.cancelRequested ->
                TextButton(onClick = actions.onCancel) { Text(stringResource(R.string.attachment_collection_cancel)) }
        }
    }
}

/** Every item in send order with its state; a failed item retries its own chunk. Only visible rows compose. */
@Composable
private fun AttachmentCollectionItemList(
    operation: AttachmentCollectionOperation,
    actions: AttachmentCollectionPanelActions,
) {
    val chunkOf = operation.chunks.flatMap { chunk -> chunk.itemIds.map { it to chunk.id } }.toMap()
    WhiteNoiseLazyColumn(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = ITEM_LIST_MAX_HEIGHT)
                .testTag("conversation.attachment.collection.items"),
    ) {
        itemsIndexed(operation.items, key = { _, item -> item.id }) { index, item ->
            val name = collectionItemName(item, index + 1)
            val state = stringResource(item.state.labelResource())
            Row(
                modifier =
                    Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "$name, $state" },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(state, style = MaterialTheme.typography.labelMedium)
                val chunkId = chunkOf[item.id]
                if (item.state == CollectionItemState.FAILED && chunkId != null) {
                    TextButton(onClick = { actions.onRetryChunk(chunkId) }) { Text(stringResource(R.string.retry)) }
                }
            }
        }
    }
}

/** A position-numbered name that says whether the item is visual media or a file. */
@Composable
internal fun collectionItemName(
    item: CollectionItem,
    position: Int,
): String =
    if (item.kind == CollectionItemKind.MEDIA) {
        stringResource(R.string.attachment_collection_item_media, position)
    } else {
        stringResource(R.string.attachment_collection_item_document, position)
    }

/** The localized label for an item state. */
internal fun CollectionItemState.labelResource(): Int =
    when (this) {
        CollectionItemState.QUEUED -> R.string.attachment_collection_state_queued
        CollectionItemState.PREPARING -> R.string.attachment_collection_state_preparing
        CollectionItemState.UPLOADING -> R.string.attachment_collection_state_uploading
        CollectionItemState.PUBLISHED -> R.string.attachment_collection_state_published
        CollectionItemState.FAILED -> R.string.attachment_collection_state_failed
        CollectionItemState.CANCELLED -> R.string.attachment_collection_state_cancelled
        CollectionItemState.SKIPPED -> R.string.attachment_collection_state_skipped
    }
