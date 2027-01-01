@file:Suppress("TooManyFunctions") // Cohesive batch-selection policy and projections share one model boundary.

package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.CollectionDiscardTarget
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate

/** UI-ready projection of one selected, user-visible message in timeline order. */
internal data class BatchMessageActionItem(
    val messageId: String,
    val senderId: String,
    val senderDisplayName: String,
    val copyableText: String?,
    val forwardableText: String?,
    /** True when the message has at least one attachment the single-message save path can persist. */
    val hasSaveableMedia: Boolean = false,
    /** True when the message has local-only or rejected slots whose forwarding depends on local retention. */
    val hasForwardableLocalMediaCandidates: Boolean = false,
    /**
     * Whether this message can be removed for the whole group — the authored
     * message, or another member's message the selecting user may moderate
     * (group admin, never a direct conversation). Derived from the same
     * `deleteCapabilityFor` the single-message surface and the mutation guard
     * use, so batch routing never diverges from the per-message policy.
     * Messages without it can only be hidden on this device.
     */
    val canDeleteForEveryone: Boolean,
    val forwardPayload: ForwardMessagePayload? = null,
    val forwardBlockedReason: ForwardBlockedReason? = null,
    /**
     * A locally authored send that is still pending. It can be copied and forwarded from its accepted content, but its
     * temporary identity has no reply, info, save or delete path in a batch.
     */
    val pendingSend: Boolean = false,
    val deleted: Boolean = false,
)

/**
 * Which removal the user picked in the batch confirm. [EVERYONE] removes each
 * message for the whole group where the user is allowed to and hides the rest
 * on this device; [LOCAL_ONLY] hides every selected message on this device and
 * publishes nothing.
 */
internal enum class BatchDeleteScope {
    EVERYONE,
    LOCAL_ONLY,
}

/** Selection snapshot retained independently of the controller's bounded timeline window. */
internal data class BatchMessageSelection(
    val action: BatchMessageActionItem,
    val record: AppMessageRecordFfi,
    val status: MessageStatus,
    val timelineOrder: ULong,
)

internal data class BatchDeleteBreakdown(
    val deleteForEveryone: Int,
    val hideLocally: Int,
) {
    /** At least one selected message can be removed for the whole group. */
    val canOfferDeleteForEveryone: Boolean get() = deleteForEveryone > 0
}

internal enum class BatchDeleteOperationKind {
    DeleteForEveryone,
    HideLocally,
}

internal data class BatchDeleteAttempt(
    val selection: BatchMessageSelection,
    val operation: BatchDeleteOperationKind,
    /** Captured at submission and carried by the failed attempt through any batch retry. */
    val collectionTarget: CollectionDiscardTarget? = null,
)

internal enum class BatchDeleteFailureCategory {
    PermissionDenied,
    Connectivity,
    ResourceBusy,
    NotFound,
    PlatformUnavailable,
    InvalidInput,
    CryptoFailure,
    Io,
    Timeout,
    Unexpected,
    ;

    companion object {
        fun from(throwable: Throwable): BatchDeleteFailureCategory =
            when (DiagnosticFormatter.errorCode(throwable)) {
                "PERMISSION_DENIED" -> PermissionDenied
                "CONNECTIVITY" -> Connectivity
                "RESOURCE_BUSY" -> ResourceBusy
                "NOT_FOUND" -> NotFound
                "PLATFORM_UNAVAILABLE" -> PlatformUnavailable
                "INVALID_INPUT" -> InvalidInput
                "CRYPTO_FAILURE" -> CryptoFailure
                "IO" -> Io
                "TIMEOUT" -> Timeout
                else -> Unexpected
            }
    }
}

internal data class BatchDeleteOperationOutcome(
    val attempt: BatchDeleteAttempt,
    val failure: BatchDeleteFailureCategory? = null,
) {
    val succeeded: Boolean get() = failure == null
}

internal data class BatchDeleteResult(
    val outcomes: List<BatchDeleteOperationOutcome>,
) {
    val attempted: Int get() = outcomes.size
    val succeeded: Int get() = outcomes.count(BatchDeleteOperationOutcome::succeeded)
    val failures: List<BatchDeleteOperationOutcome> get() = outcomes.filterNot(BatchDeleteOperationOutcome::succeeded)
    val failedAttempts: List<BatchDeleteAttempt> get() = failures.map(BatchDeleteOperationOutcome::attempt)
}

/** Conversation-scoped retry state; only failed operations remain actionable. */
internal data class BatchDeleteRetryState(
    val originalAttempts: List<BatchDeleteAttempt>,
    val failures: List<BatchDeleteOperationOutcome>,
) {
    val attempted: Int get() = originalAttempts.size
    val succeeded: Int get() = attempted - failures.size
    val failedAttempts: List<BatchDeleteAttempt> get() = failures.map(BatchDeleteOperationOutcome::attempt)
    val failedLocalHides: Int
        get() = failures.count { it.attempt.operation == BatchDeleteOperationKind.HideLocally }
    val failedGroupDeletes: Int
        get() = failures.count { it.attempt.operation == BatchDeleteOperationKind.DeleteForEveryone }

    fun afterRetry(result: BatchDeleteResult): BatchDeleteRetryState {
        val retriedKeys = result.outcomes.mapTo(mutableSetOf(), BatchDeleteOperationOutcome::retryKey)
        val retained = failures.filterNot { it.retryKey() in retriedKeys }
        return copy(failures = retained + result.failures)
    }

    companion object {
        fun from(result: BatchDeleteResult): BatchDeleteRetryState =
            BatchDeleteRetryState(
                originalAttempts = result.outcomes.map(BatchDeleteOperationOutcome::attempt),
                failures = result.failures,
            )
    }
}

/** Recomposition-stable single-flight gate for initial submissions and retries. */
internal class BatchDeleteSubmissionGuard {
    private var inFlight = false

    fun tryStart(): Boolean {
        if (inFlight) return false
        inFlight = true
        return true
    }

    fun finish() {
        inFlight = false
    }
}

private fun BatchDeleteOperationOutcome.retryKey() = attempt.selection.action.messageId to attempt.operation

/** A visible message or a locally removable placeholder can join a batch. */
internal fun isBatchSelectableMessage(
    messageId: String,
    userVisibleMessage: Boolean,
    committedMessage: Boolean,
    projectedDeleted: Boolean,
    deletedMessageIds: Set<String>,
    canRemovePlaceholder: Boolean = false,
): Boolean =
    messageId.isNotBlank() &&
        userVisibleMessage &&
        committedMessage &&
        (!projectedDeleted && messageId !in deletedMessageIds || canRemovePlaceholder)

internal fun batchForwardSheetOpenForBodies(
    currentlyOpen: Boolean,
    forwardBodies: List<String>,
): Boolean = currentlyOpen && forwardBodies.isNotEmpty()

/**
 * The payloads an open batch picker keeps forwarding. Text entries hold the snapshot captured when the picker opened,
 * so a pending send that fails mid-pick doesn't silently drop out of a mixed batch; media entries require an exact
 * match in [forwardPayloads], and the picker closes once nothing forwardable is left or any media entry changed.
 */
internal fun batchForwardSnapshotFor(
    snapshot: List<ForwardMessagePayload>?,
    forwardPayloads: List<ForwardMessagePayload>,
): List<ForwardMessagePayload>? {
    if (snapshot == null || forwardPayloads.isEmpty()) return null
    val liveMediaById =
        forwardPayloads
            .filterIsInstance<ForwardMessagePayload.Media>()
            .associateBy(ForwardMessagePayload::sourceMessageIdHex)
    val mediaValid =
        snapshot.filterIsInstance<ForwardMessagePayload.Media>().all { media ->
            val live = liveMediaById[media.sourceMessageIdHex]
            live != null && matchesForwardMediaPayload(live, media)
        }
    return snapshot.takeIf { mediaValid }
}

internal fun reconcileBatchSelections(
    selected: Map<String, BatchMessageSelection>,
    selectableVisible: Map<String, BatchMessageSelection>,
    deletedMessageIds: Set<String>,
    invalidVisibleMessageIds: Set<String>,
    pendingTimelineRemovedMessageIds: Set<String> = emptySet(),
): Map<String, BatchMessageSelection> =
    buildMap {
        selected.forEach { (messageId, snapshot) ->
            when {
                messageId in pendingTimelineRemovedMessageIds || messageId in invalidVisibleMessageIds -> Unit
                messageId in selectableVisible -> put(messageId, selectableVisible.getValue(messageId))
                messageId in deletedMessageIds -> put(messageId, snapshot.asPlaceholder())
                else -> put(messageId, snapshot)
            }
        }
    }

internal fun BatchMessageSelection.asPlaceholder(): BatchMessageSelection =
    copy(
        action =
            action.copy(
                copyableText = null,
                forwardableText = null,
                hasSaveableMedia = false,
                canDeleteForEveryone = false,
                forwardPayload = null,
                forwardBlockedReason = ForwardBlockedReason.Unsupported,
                deleted = true,
            ),
    )

internal fun orderedBatchSelections(selections: Collection<BatchMessageSelection>): List<BatchMessageSelection> =
    selections.sortedWith(
        compareBy<BatchMessageSelection> { it.record.recordedAt }
            .thenBy { it.timelineOrder }
            .thenBy { it.action.messageId },
    )

internal fun batchCopyText(items: List<BatchMessageActionItem>): String {
    val copyable =
        items.mapNotNull { item ->
            val text = item.copyableText?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            item to text
        }
    val multipleSenders = copyable.map { (item, _) -> item.senderId.lowercase() }.distinct().size > 1
    return copyable.joinToString("\n") { (item, text) ->
        if (multipleSenders) {
            "${item.senderDisplayName.ifBlank { item.senderId }}: $text"
        } else {
            text
        }
    }
}

internal fun batchForwardBodies(items: List<BatchMessageActionItem>): List<String> =
    MessageProjector.validatedForwardTextBodies(items.map(BatchMessageActionItem::forwardableText))

/** Atomic ordered forward batch: one unsupported selection disables the entire operation. */
internal fun batchForwardPayloads(items: List<BatchMessageActionItem>): List<ForwardMessagePayload> {
    val incomplete = items.any { it.forwardBlockedReason != null || it.forwardPayload == null }
    return if (incomplete) emptyList() else items.map { requireNotNull(it.forwardPayload) }
}

internal data class BatchSelectionActionAvailability(
    val canCopy: Boolean,
    val canForward: Boolean,
    val canSave: Boolean,
    val canReply: Boolean,
    val canInfo: Boolean,
    val canDelete: Boolean,
) {
    companion object {
        /** Every action off, as while a batch delete runs. */
        val None =
            BatchSelectionActionAvailability(
                canCopy = false,
                canForward = false,
                canSave = false,
                canReply = false,
                canInfo = false,
                canDelete = false,
            )
    }
}

/** Derives the selection bar actions for the current outbound and local message policies. */
internal fun batchSelectionActionAvailability(
    items: List<BatchMessageActionItem>,
    composerGate: ComposerGate,
    restrictLocalActions: Boolean = composerGate.restrictsLocalMessageActions,
): BatchSelectionActionAvailability {
    if (items.isEmpty() || items.any(BatchMessageActionItem::deleted)) {
        return BatchSelectionActionAvailability(
            canCopy = false,
            canForward = false,
            canSave = false,
            canReply = false,
            canInfo = false,
            canDelete = items.isNotEmpty() && items.none(BatchMessageActionItem::pendingSend),
        )
    }
    val forwardPayloads = batchForwardPayloads(items)
    val single = items.size == 1
    // A pending send's temporary identity can be copied or forwarded, never replied to, inspected, saved or deleted.
    val committedOnly = items.none(BatchMessageActionItem::pendingSend)
    return BatchSelectionActionAvailability(
        canCopy = items.all { !it.copyableText.isNullOrBlank() },
        canForward = !restrictLocalActions && forwardPayloads.isNotEmpty(),
        canSave = committedOnly && items.all(BatchMessageActionItem::hasSaveableMedia),
        canReply = committedOnly && single && composerGate == ComposerGate.COMPOSER,
        canInfo = committedOnly && single,
        canDelete = committedOnly,
    )
}

internal enum class MessageSelectionBarAction {
    Reply,
    Info,
    Copy,
    Forward,
    Save,
}

internal data class MessageSelectionBarRow(
    val actions: List<MessageSelectionBarAction>,
    val includesDelete: Boolean,
)

@Suppress("MaxLineLength")
internal fun offeredMessageSelectionBarActions(availability: BatchSelectionActionAvailability): List<MessageSelectionBarAction> =
    buildList {
        add(MessageSelectionBarAction.Copy)
        add(MessageSelectionBarAction.Forward)
        if (availability.canReply) add(MessageSelectionBarAction.Reply)
        if (availability.canInfo) add(MessageSelectionBarAction.Info)
        add(MessageSelectionBarAction.Save)
    }

internal fun messageSelectionBarActionRows(
    offered: List<MessageSelectionBarAction>,
    maxActionsPerRow: Int,
): List<MessageSelectionBarRow> {
    val slotsPerRow = maxActionsPerRow.coerceAtLeast(1)
    return buildList {
        if (offered.isEmpty()) {
            add(MessageSelectionBarRow(actions = emptyList(), includesDelete = true))
            return@buildList
        }
        var index = 0
        while (index < offered.size) {
            val take = minOf(slotsPerRow, offered.size - index)
            if (index + take >= offered.size) {
                if (take < slotsPerRow) {
                    add(
                        MessageSelectionBarRow(
                            actions = offered.subList(index, index + take),
                            includesDelete = true,
                        ),
                    )
                } else {
                    add(MessageSelectionBarRow(actions = offered.subList(index, index + take), includesDelete = false))
                    add(MessageSelectionBarRow(actions = emptyList(), includesDelete = true))
                }
                return@buildList
            }
            add(MessageSelectionBarRow(actions = offered.subList(index, index + take), includesDelete = false))
            index += take
        }
    }
}
