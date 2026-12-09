package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentsFor
import dev.ipf.whitenoise.android.state.isOptimisticMessageId
import dev.ipf.whitenoise.android.state.mediaReferencesFor
import java.util.IdentityHashMap

/**
 * Projects every batch-selectable message in the rendered timeline to its selection entry, keyed by message
 * id. Each entry snapshots the copy and forward text, delete capability and forward eligibility at
 * [eligibilityNowSeconds]. The screen remembers the result by the inputs these projections read.
 */
internal fun projectSelectableMessages(
    renderedTimeline: List<TimelineMessage>,
    controller: ConversationController,
    eligibilityNowSeconds: ULong,
): Map<String, BatchMessageSelection> {
    val projector = SelectableMessageProjector(eligibilityNowSeconds)
    return projector.project(renderedTimeline, controller)
}

/**
 * Projects the rendered timeline like [projectSelectableMessages], reusing the previous pass's entry for a row
 * whose [TimelineMessage] instance is unchanged, so an arriving message projects one row instead of all of them.
 * The screen makes a new projector whenever an input shared by every row changes. Pending, failed and attachment
 * rows are always re-projected because their entries also read send phases, local sends and the media cache. A
 * row without saveable media keeps that status: its references come from the row's own record, not the cache.
 */
internal class SelectableMessageProjector(
    private val eligibilityNowSeconds: ULong,
) {
    private var previous = IdentityHashMap<TimelineMessage, BatchMessageSelection?>()

    fun project(
        renderedTimeline: List<TimelineMessage>,
        controller: ConversationController,
    ): Map<String, BatchMessageSelection> {
        val next = IdentityHashMap<TimelineMessage, BatchMessageSelection?>(renderedTimeline.size)
        val projected = LinkedHashMap<String, BatchMessageSelection>(renderedTimeline.size)
        renderedTimeline.forEach { item ->
            val reusable = previous.containsKey(item) && item.reusesSelectionProjection(previous[item])
            val selection =
                if (reusable) previous[item] else selectableMessageProjection(item, controller, eligibilityNowSeconds)
            next[item] = selection
            if (selection != null) projected[selection.action.messageId] = selection
        }
        previous = next
        return projected
    }
}

/** True when the row's entry depends only on the row and the projector's shared inputs. */
private fun TimelineMessage.reusesSelectionProjection(selection: BatchMessageSelection?): Boolean =
    (status == MessageStatus.Received || status == MessageStatus.Sent) &&
        selection?.action?.hasSaveableMedia != true &&
        !isOptimisticMessageId(record.messageIdHex)

/**
 * Reconciles only the selected snapshots when the cache or selection changes. Reading the revision inside
 * [snapshotFlow] leaves composition alone. Rows outside the loaded window retain their last known snapshot.
 */
@Suppress("LongParameterList")
internal suspend fun observeBatchSelectionCache(
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    selectableVisible: Map<String, BatchMessageSelection>,
    renderedTimeline: List<TimelineMessage>,
    invalidVisibleMessageIds: Set<String>,
    pendingTimelineRemovedMessageIds: Set<String>,
    eligibilityNowSeconds: ULong,
    mediaCacheRevisionState: State<Long>,
) {
    val visibleRowsByMessageId by lazy(LazyThreadSafetyMode.NONE) {
        renderedTimeline.associateBy { it.record.messageIdHex }
    }
    snapshotFlow {
        val selection = selectedMessages.toMap()
        val tracksCache = selection.keys.any { id -> selectableVisible[id]?.action?.forwardingUsesMediaCache == true }
        selection to if (tracksCache) mediaCacheRevisionState.value else null
    }.collect { (selection) ->
        val refreshedVisible =
            buildMap {
                selection.keys.forEach { id ->
                    val visible = selectableVisible[id] ?: return@forEach
                    val refreshed =
                        if (visible.action.forwardingUsesMediaCache) {
                            visibleRowsByMessageId[id]?.let {
                                selectableMessageProjection(it, controller, eligibilityNowSeconds)
                            }
                        } else {
                            visible
                        }
                    if (refreshed != null) put(id, refreshed)
                }
            }
        val reconciled =
            reconcileBatchSelections(
                selected = selection,
                selectableVisible = refreshedVisible,
                deletedMessageIds = controller.deletedMessageIds,
                pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds,
                invalidVisibleMessageIds = invalidVisibleMessageIds,
            )
        selection.keys.filterNot(reconciled::containsKey).forEach(selectedMessages::remove)
        reconciled.forEach { (messageId, updated) ->
            if (selectedMessages[messageId] != updated) selectedMessages[messageId] = updated
        }
    }
}

/** Only delivered messages with accepted media can gain or lose Forward as cached bytes change. */
private val BatchMessageActionItem.forwardingUsesMediaCache: Boolean
    get() = hasSaveableMedia && !pendingSend

/** Projects one timeline message to its batch selection entry, or null when it cannot join a batch. */
private fun selectableMessageProjection(
    item: TimelineMessage,
    controller: ConversationController,
    eligibilityNowSeconds: ULong,
): BatchMessageSelection? {
    val record = item.record
    val messageId = record.messageIdHex
    val deleted = item.projected?.deleted == true || messageId in controller.deletedMessageIds
    val deleteCapability = controller.deleteCapabilityFor(record, alreadyDeleted = deleted)
    // A pending send joins a batch so its accepted text can be forwarded (#2794), while a
    // sent message with an edit in flight stays out of selection as before.
    val committedMessage =
        item.status == MessageStatus.Received ||
            item.status == MessageStatus.Sent ||
            item.isPendingSend
    if (
        !isBatchSelectableMessage(
            messageId = messageId,
            userVisibleMessage = MessageProjector.isChatKind(record.kind),
            committedMessage = committedMessage,
            projectedDeleted = item.projected?.deleted == true,
            deletedMessageIds = controller.deletedMessageIds,
            canRemovePlaceholder = deleteCapability.canDeleteForMe && !controller.group.pendingConfirmation,
        )
    ) {
        return null
    }
    return if (item.projected?.deleted == true) {
        BatchMessageSelection(
            action =
                BatchMessageActionItem(
                    messageId,
                    record.sender,
                    record.sender,
                    null,
                    null,
                    canDeleteForEveryone = false,
                ),
            record = record,
            status = item.status,
            timelineOrder = item.timelineOrder,
        ).asPlaceholder()
    } else {
        val live = liveSelectableMessage(item, controller, eligibilityNowSeconds)
        if (deleted) live.asPlaceholder() else live
    }
}

private fun liveSelectableMessage(
    item: TimelineMessage,
    controller: ConversationController,
    eligibilityNowSeconds: ULong,
): BatchMessageSelection {
    val record = item.record
    val messageId = record.messageIdHex
    val invalidated = item.projected?.invalidationStatus != null
    val persistedFailure = item.projected?.let(::usesPersistedFailurePresentation) == true
    val editedText =
        controller.editsByTarget[messageId]
            ?.latestText
            ?.takeIf { record.kind == 9uL }
    val mediaReferences = controller.mediaReferencesFor(item)
    val forwardEligibility =
        if (invalidated || persistedFailure) {
            ForwardEligibility.Blocked(ForwardBlockedReason.Unsupported)
        } else {
            batchForwardEligibility(item, controller, mediaReferences, editedText, eligibilityNowSeconds)
        }
    return BatchMessageSelection(
        action =
            BatchMessageActionItem(
                messageId = messageId,
                senderId = record.sender,
                senderDisplayName = record.sender,
                copyableText =
                    if (persistedFailure) {
                        null
                    } else {
                        MessageProjector.copyableText(record, editedText)
                    },
                forwardableText =
                    if (invalidated) {
                        null
                    } else {
                        MessageProjector.forwardableText(record, editedText)
                    },
                // Same authoritative accessor the single-message
                // surface and the mutation guard use, so bulk
                // routing never diverges from per-message policy.
                canDeleteForEveryone =
                    controller.deleteCapabilityFor(record, alreadyDeleted = false).canDeleteForEveryone,
                hasSaveableMedia = mediaReferences.isNotEmpty(),
                forwardPayload = (forwardEligibility as? ForwardEligibility.Eligible)?.payload,
                forwardBlockedReason = (forwardEligibility as? ForwardEligibility.Blocked)?.reason,
                pendingSend = item.isPendingSend,
            ),
        record = record,
        status = item.status,
        timelineOrder = item.timelineOrder,
    )
}

/**
 * Forward eligibility of a message whose text is still valid. A pending send forwards its accepted text,
 * and a delivered message forwards its attachments only once they are cached on this device.
 */
private fun batchForwardEligibility(
    item: TimelineMessage,
    controller: ConversationController,
    mediaReferences: List<MediaAttachmentReferenceFfi>,
    editedText: String?,
    eligibilityNowSeconds: ULong,
): ForwardEligibility {
    val record = item.record
    return if (item.isPendingSend) {
        MessageProjector.pendingForwardEligibility(
            message = record,
            mediaReferences = mediaReferences,
            editedText = editedText,
            nowSeconds = eligibilityNowSeconds,
        )
    } else {
        MessageProjector.forwardEligibility(
            message = record,
            mediaReferences = mediaReferences,
            editedText = editedText,
            cachedAttachmentIndices =
                controller
                    .attachmentsFor(item)
                    .map { it.index }
                    .filterTo(mutableSetOf()) { attachmentIndex ->
                        controller.hasCachedAttachment(record.messageIdHex, attachmentIndex)
                    },
            nowSeconds = eligibilityNowSeconds,
        )
    }
}
