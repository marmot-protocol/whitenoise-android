package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.timelineMayContainHiddenRows
import kotlinx.coroutines.flow.StateFlow

internal data class ConversationPagingRowCounts(
    val renderedSize: Int,
    val pendingAttachmentCount: Int,
)

/** Remembers row counts for one main-thread paging collector. */
internal class ConversationPagingRows(
    private val operations: StateFlow<Map<String, AttachmentCollectionOperation>>,
) {
    constructor(controller: ConversationController) : this(controller.appState.attachmentCollections.operations)

    private var publication: CountedPublication? = null

    /** Reads current inputs again even when a window request has waited for the lock. */
    fun read(controller: ConversationController): ConversationPagingRowCounts =
        read(
            timeline = controller.timeline,
            mayContainHiddenRows = controller.timelineMayContainHiddenRows,
            account = controller.collectionAccount(),
            groupIdHex = controller.group.groupIdHex,
            pendingLocalHideIds = controller.batchDeletePresentation.pendingLocalHideIds.value,
        )

    /** Recounts when either immutable input is replaced, even if its size is unchanged. */
    fun read(
        timeline: List<TimelineMessage>,
        mayContainHiddenRows: Boolean,
        account: String?,
        groupIdHex: String,
        pendingLocalHideIds: Set<String> = emptySet(),
    ): ConversationPagingRowCounts {
        val registered = if (account == null) emptyMap() else operations.value
        val previous = publication?.takeIf { it.timeline === timeline && it.pendingLocalHideIds == pendingLocalHideIds }
        val sameInputs =
            previous?.takeIf { it.registered === registered && it.account == account && it.groupIdHex == groupIdHex }
        if (sameInputs != null) {
            return sameInputs.counts
        }
        // The visibility hint is published with the timeline. Registry updates can reuse its filtered rows.
        val rendered =
            previous?.rendered ?: visibleConversationTimeline(timeline, mayContainHiddenRows, pendingLocalHideIds)
        val pendingAttachmentCount =
            if (account == null || registered.isEmpty()) {
                0
            } else {
                val operations = registered.forConversation(account, groupIdHex)
                collectionTimeline(operations, rendered).pendingRows.size
            }
        val counts = ConversationPagingRowCounts(rendered.size, pendingAttachmentCount)
        publication =
            CountedPublication(timeline, rendered, registered, account, groupIdHex, pendingLocalHideIds, counts)
        return counts
    }

    private class CountedPublication(
        val timeline: List<TimelineMessage>,
        val rendered: List<TimelineMessage>,
        val registered: Map<String, AttachmentCollectionOperation>,
        val account: String?,
        val groupIdHex: String,
        val pendingLocalHideIds: Set<String>,
        val counts: ConversationPagingRowCounts,
    )
}
