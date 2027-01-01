@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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

/**
 * One local row of a collection against the composer: the placeholder of a chunk MDK has not shown yet, or, with
 * [isSummary], the closing summary of a send that has only failed chunks left. A summary names its first failed chunk.
 */
internal data class PendingCollectionRow(
    val operation: AttachmentCollectionOperation,
    val chunk: CollectionChunk,
    val isSummary: Boolean = false,
) {
    val key: String = if (isSummary) "collection:${operation.id}:summary" else operation.presentationId(chunk)

    /** This row stands for the chunk being sent, or for the first failed one once nothing else is left. */
    val isHead: Boolean get() = !isSummary && chunk.id == operation.controlChunk?.id

    /** This row carries the send's Details, until the summary row takes them over. */
    val showsDetails: Boolean get() = isHead && !operation.showsSummary
}

internal data class AttachmentCollectionTimeline(
    val pendingRows: List<PendingCollectionRow>,
    val controlsByRow: Map<String, AttachmentCollectionOperation>,
)

private const val COLLECTION_DETAILS_TAG = "conversation.attachment.collection.details"
private val COMPACT_ACTION_PADDING = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
private val EMPTY_COLLECTION_TIMELINE = AttachmentCollectionTimeline(emptyList(), emptyMap())

/**
 * Project local rows independently of the authoritative timeline and its read/selection state. A send with only
 * failed chunks left gets one more row, its summary, in place of the Details control under a message.
 */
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
            } else if (row.showsDetails) {
                controls[renderedKey] = operation
            }
        }
        // Last of its rows, so it sits against the composer, under every message of the send.
        if (operation.showsSummary) {
            operation.controlChunk?.let { pending.add(PendingCollectionRow(operation, it, isSummary = true)) }
        }
    }
    return AttachmentCollectionTimeline(pending, controls)
}

/** The live operations of one conversation for [account], oldest first, without admitting or finished ones. */
internal fun Map<String, AttachmentCollectionOperation>.forConversation(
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
        collectionTimeline(operations, visibleConversationTimeline())
    }
}

/** The bound account when it is the active one and the group is still usable, else null. */
internal fun ConversationController.collectionAccount(): String? =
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
    val retired = controller.group.isRetired
    val gone = retired || controller.group.unrecoverable
    val boundAccount = controller.boundAccountRef
    LaunchedEffect(registry, boundAccount, groupIdHex, gone, retired) {
        if (gone && boundAccount != null) registry.invalidateConversation(boundAccount, groupIdHex, retired = retired)
    }
    val registered by registry.operations.collectAsState()
    val operations = remember(registered, account, groupIdHex) { registered.forConversation(account, groupIdHex) }
    return remember(operations, renderedTimeline) {
        collectionTimeline(operations, renderedTimeline)
    }
}

/**
 * A local placeholder for a chunk MDK has not yet shown: its tiles over one status line. Every failed row has its own
 * Retry. Details sits on the row that carries the send's controls, until the summary under it takes over.
 */
@Composable
internal fun PendingCollectionTimelineRow(
    row: PendingCollectionRow,
    onDetails: () -> Unit,
    onRetry: () -> Unit,
) {
    val status =
        when {
            row.operation.paused -> PendingCollectionStatus.PAUSED
            row.chunk.state == CollectionChunkState.FAILED -> PendingCollectionStatus.FAILED
            row.chunk.state == CollectionChunkState.PREPARING -> PendingCollectionStatus.PREPARING
            row.chunk.state == CollectionChunkState.UPLOADING -> PendingCollectionStatus.UPLOADING
            else -> PendingCollectionStatus.QUEUED
        }
    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.testTag("conversation.attachment.collection.pending"),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.padding(start = 8.dp, top = 8.dp, end = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                PendingCollectionTiles(row)
                FlowRow(
                    modifier = Modifier.heightIn(min = 32.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    PendingCollectionStatusLine(status, Modifier.padding(end = 4.dp))
                    // Compact padding keeps the actions on the status line; Material keeps the 48dp target.
                    val compact = Modifier.heightIn(min = 32.dp)
                    if (status == PendingCollectionStatus.FAILED) {
                        TextButton(onClick = onRetry, modifier = compact, contentPadding = COMPACT_ACTION_PADDING) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                    if (row.showsDetails) {
                        TextButton(
                            onClick = onDetails,
                            modifier = compact.testTag(COLLECTION_DETAILS_TAG),
                            contentPadding = COMPACT_ACTION_PADDING,
                        ) {
                            Text(stringResource(R.string.details))
                        }
                    }
                }
            }
        }
    }
}

/** What one pending row shows; only preparing and uploading are actually moving. */
private enum class PendingCollectionStatus(
    val label: Int,
) {
    QUEUED(R.string.attachment_collection_state_queued),
    PREPARING(R.string.attachment_collection_state_preparing),
    UPLOADING(R.string.attachment_collection_state_uploading),
    FAILED(R.string.attachment_collection_state_failed),
    PAUSED(R.string.attachment_collection_state_paused),
}

/** A 14dp glyph and the status label: a spinner only while work runs, a clock while waiting, a warning on failure. */
@Composable
private fun PendingCollectionStatusLine(
    status: PendingCollectionStatus,
    modifier: Modifier = Modifier,
) {
    val color =
        if (status == PendingCollectionStatus.FAILED) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Row(
        modifier = modifier.padding(start = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val glyph = Modifier.size(14.dp)
        when (status) {
            PendingCollectionStatus.PREPARING, PendingCollectionStatus.UPLOADING ->
                CircularProgressIndicator(glyph.padding(1.dp), color = color, strokeWidth = 1.5.dp)
            PendingCollectionStatus.QUEUED -> Icon(painterResource(R.drawable.ic_pending), null, glyph, tint = color)
            PendingCollectionStatus.PAUSED -> Icon(painterResource(R.drawable.ic_pause), null, glyph, tint = color)
            PendingCollectionStatus.FAILED -> Icon(painterResource(R.drawable.ic_warning), null, glyph, tint = color)
        }
        Text(
            stringResource(status.label),
            style = MaterialTheme.typography.labelMedium,
            color = color,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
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
    TextButton(onClick = onClick, modifier = Modifier.testTag(COLLECTION_DETAILS_TAG)) {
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
        itemsExpanded.value = false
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

/**
 * Once only failed chunks are left, the send's summary and its Retry failed show as a row of their own without a
 * tap, so the chat itself says how the send ended.
 */
internal val AttachmentCollectionOperation.showsSummary: Boolean
    get() = phase == CollectionOperationPhase.BLOCKED

/**
 * The collection progress card for [operation], shown inline in the transcript beneath its row. As the [summary] row
 * of a send with only failures left it keeps its own Details, which start closed whatever was open before.
 */
@Composable
internal fun CollectionTimelineDetails(
    operation: AttachmentCollectionOperation,
    controller: ConversationController,
    details: CollectionDetailsState,
    summary: Boolean = false,
) {
    val appState = controller.appState
    val connectivity by appState.connectivitySignals.collectAsState()
    AttachmentCollectionProgress(
        operation = operation,
        modifier = Modifier.padding(vertical = 4.dp),
        itemsExpanded = details.itemsExpanded.takeUnless { summary },
        waitingForConnection = connectivity.routeLost,
        actions =
            AttachmentCollectionPanelActions(
                onRetryChunk = { chunk ->
                    details.dismiss()
                    appState.launchMutation { controller.retryCollectionChunk(operation.id, chunk) }
                },
                onRetryFailed = {
                    details.dismiss()
                    controller.retryFailedCollectionChunks(operation.id)
                },
                onSkipFailed = { appState.launchMutation { controller.skipFailedCollectionChunks(operation.id) } },
                onCancel = { appState.launchMutation { controller.cancelCollection(operation.id) } },
                onResume = { details.resume(operation.id) },
                onDiscard = {
                    appState.launchMutation {
                        if (operation.sentEarly) {
                            controller.cancelCollection(operation.id, discardPausedOnly = true)
                        } else {
                            controller.discardPausedCollection(operation.id)
                        }
                    }
                },
            ),
    )
}
