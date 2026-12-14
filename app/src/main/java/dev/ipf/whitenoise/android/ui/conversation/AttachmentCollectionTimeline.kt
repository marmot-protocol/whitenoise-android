@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfMetadataDialog
import kotlinx.coroutines.isActive

internal data class PendingCollectionRow(
    val operation: AttachmentCollectionOperation,
    val chunk: CollectionChunk,
) {
    val key: String = operation.presentationId(chunk)
    val isHead: Boolean get() = chunk.id == operation.nextChunk?.id
}

internal data class AttachmentCollectionTimeline(
    val pendingRows: List<PendingCollectionRow>,
    val controlsByRow: Map<String, AttachmentCollectionOperation>,
)

private val EMPTY_COLLECTION_TIMELINE = AttachmentCollectionTimeline(emptyList(), emptyMap())

/** Project local rows independently of the authoritative timeline and its read/selection state. */
internal fun collectionTimeline(
    operations: List<AttachmentCollectionOperation>,
    renderedTimeline: List<TimelineMessage>,
): AttachmentCollectionTimeline {
    if (operations.isEmpty()) return EMPTY_COLLECTION_TIMELINE
    val renderedKeys = renderedTimeline.mapTo(HashSet()) { it.presentationId }
    val renderedByToken = renderedTimeline.associateBy { it.projected?.clientToken ?: it.record.messageIdHex }
    val pending = mutableListOf<PendingCollectionRow>()
    val controls = mutableMapOf<String, AttachmentCollectionOperation>()
    for (operation in operations) {
        for (chunk in operation.chunks) {
            if (chunk.state.isSettled) continue
            val row = PendingCollectionRow(operation, chunk)
            val renderedKey =
                row.key.takeIf(renderedKeys::contains) ?: chunk.clientToken?.let(renderedByToken::get)?.presentationId
            if (renderedKey == null) {
                pending.add(row)
            } else if (row.isHead) {
                controls[renderedKey] = operation
            }
        }
    }
    return AttachmentCollectionTimeline(pending, controls)
}

/** The live operations of one conversation for [account], oldest first, without admitting or finished ones. */
private fun Map<String, AttachmentCollectionOperation>.forConversation(
    account: String?,
    groupIdHex: String,
): List<AttachmentCollectionOperation> =
    values
        .filter {
            it.accountRef == account &&
                it.groupIdHex == groupIdHex &&
                !it.admitting &&
                !it.cleanupOnly &&
                it.phase != CollectionOperationPhase.FINISHED
        }.sortedBy { it.createdAtMs }

/** Projects the pending rows from the registry and the controller timeline outside composition, for scroll math. */
internal fun ConversationController.liveCollectionTimeline(): AttachmentCollectionTimeline {
    val account = collectionAccount()
    val operations =
        account
            ?.let {
                appState.attachmentCollections.operations.value
                    .forConversation(it, group.groupIdHex)
            }.orEmpty()
    return if (operations.isEmpty()) {
        EMPTY_COLLECTION_TIMELINE
    } else {
        collectionTimeline(operations, timeline.filter(::conversationTimelineRowVisible))
    }
}

/** The bound account when it is the active one and the group is still usable, else null. */
private fun ConversationController.collectionAccount(): String? =
    boundAccountRef?.takeIf { it == appState.activeAccountRef && !group.isRetired && !group.unrecoverable }

/** Collects the registry and projects this conversation's pending rows against the rendered timeline. */
@Composable
internal fun rememberAttachmentCollectionTimeline(
    controller: ConversationController,
    renderedTimeline: List<TimelineMessage>,
): AttachmentCollectionTimeline {
    val registry = controller.appState.attachmentCollections
    val account = controller.collectionAccount()
    val groupIdHex = controller.group.groupIdHex
    val gone = controller.group.isRetired || controller.group.unrecoverable
    val boundAccount = controller.boundAccountRef
    LaunchedEffect(registry, boundAccount, groupIdHex, gone) {
        if (gone && boundAccount != null) registry.invalidateConversation(boundAccount, groupIdHex)
    }
    val registered by registry.operations.collectAsState()
    val operations = remember(registered, account, groupIdHex) { registered.forConversation(account, groupIdHex) }
    return remember(operations, renderedTimeline) {
        collectionTimeline(operations, renderedTimeline)
    }
}

/** A local placeholder for a chunk MDK has not yet shown, with its status, Retry and Details. */
@Composable
internal fun PendingCollectionTimelineRow(
    row: PendingCollectionRow,
    onDetails: () -> Unit,
    onRetry: () -> Unit,
) {
    val paused = row.operation.paused
    val failed = row.chunk.state == CollectionChunkState.FAILED
    val status =
        when {
            paused -> R.string.attachment_collection_state_paused
            failed -> R.string.attachment_collection_state_failed
            row.chunk.state == CollectionChunkState.PREPARING -> R.string.attachment_collection_state_preparing
            row.chunk.state == CollectionChunkState.UPLOADING -> R.string.attachment_collection_state_uploading
            else -> R.string.attachment_collection_state_queued
        }
    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.testTag("conversation.attachment.collection.pending"),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PendingCollectionTiles(row)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!paused && !failed) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(status),
                        style = MaterialTheme.typography.labelMedium,
                        color =
                            if (failed && !paused) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (row.isHead) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (failed && !paused) {
                            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                        }
                        CollectionTimelineDetailsButton(onDetails)
                    }
                }
            }
        }
    }
}

/** The icon tiles for the chunk's unsettled items. */
@Composable
private fun PendingCollectionTiles(row: PendingCollectionRow) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        row.operation.items.forEachIndexed { index, item ->
            if (item.id in row.chunk.itemIds && !item.state.isSettled) {
                val icon = if (item.kind == CollectionItemKind.MEDIA) R.drawable.ic_image else R.drawable.ic_upload_file
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(icon),
                            contentDescription = collectionItemName(item, index + 1),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The Details control that opens the collection panel. */
@Composable
internal fun CollectionTimelineDetailsButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.testTag("conversation.attachment.collection.details")) {
        Text(stringResource(R.string.details))
    }
}

/** Holds one collection's open card and item expansion while the card moves between transcript rows. */
internal class CollectionDetailsState(
    private val resumeCollection: (String) -> Unit,
) {
    var openId by mutableStateOf<String?>(null)
        private set
    val itemsExpanded = mutableStateOf(false)

    /** Opens the card under this collection, or closes it if it is already open. */
    fun toggle(operation: AttachmentCollectionOperation) {
        openId = operation.id.takeUnless { openId == it }
        itemsExpanded.value = operation.phase == CollectionOperationPhase.BLOCKED
    }

    /** Closes the card even if its row has moved. */
    fun dismiss() {
        openId = null
    }

    /** Closes the card while the transcript's PDF consent host handles the resume. */
    fun resume(operationId: String) {
        dismiss()
        resumeCollection(operationId)
    }
}

/** Hosts PDF consent and the card state at the transcript, outside its disposable lazy rows. */
@Composable
internal fun rememberCollectionDetails(sender: ConversationMediaSender): CollectionDetailsState =
    key(sender) {
        val scope = rememberCoroutineScope()
        ComposerPdfMetadataDialog(sender.collectionResumePdfChoices)
        DisposableEffect(sender) { onDispose { sender.collectionResumePdfChoices.cancel() } }
        remember(scope) {
            CollectionDetailsState { operationId ->
                sender.resumeCollection(operationId, canAskForPdfConsent = { scope.isActive })
            }
        }
    }

/** The collection progress card for [operation], shown inline in the transcript beneath its row. */
@Composable
internal fun CollectionTimelineDetails(
    operation: AttachmentCollectionOperation,
    controller: ConversationController,
    details: CollectionDetailsState,
) {
    val appState = controller.appState
    AttachmentCollectionProgress(
        operation = operation,
        modifier = Modifier.padding(vertical = 4.dp),
        itemsExpanded = details.itemsExpanded,
        actions =
            AttachmentCollectionPanelActions(
                onRetryChunk = { chunk ->
                    details.dismiss()
                    appState.launchMutation { controller.retryCollectionChunk(operation.id, chunk) }
                },
                onSkipChunk = { appState.launchMutation { controller.skipCollectionChunk(operation.id, it) } },
                onCancel = { appState.launchMutation { controller.cancelCollection(operation.id) } },
                onResume = { details.resume(operation.id) },
                onDiscard = { appState.discardCollection(operation.id) },
            ),
    )
}
