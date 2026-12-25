package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * Reads the items of chunk [chunkId] in turn, until its send is cancelled, paused or discarded, or [sessionHolds] ends.
 *
 * Accepting an early send ends the composer's own wait for its photos, so here they get the same long wait for a slow
 * cloud provider, which holds up nobody any more. Once a photo has used it in vain the provider counts as down and the
 * rest of the chunk keeps the ordinary limit, so a message of many photos does not take that long for each to fail.
 */
internal class ChunkItemReads(
    private val sender: ConversationMediaSender,
    private val registry: AttachmentCollectionRegistry,
    private val run: CollectionRun,
    private val chunkId: String,
    sentEarly: Boolean,
    private val sessionHolds: () -> Boolean,
) {
    private var patient = sentEarly

    /** Prepares [item], or stops reading it and returns null once it is no longer wanted. */
    suspend fun read(
        item: CollectionItem,
        staged: MutableCollection<StagedUploadSource>,
    ): ConversationMediaSender.PreparedStagedAttachments? =
        coroutineScope {
            val reading = async { readToEnd(item, staged) }
            val unwanted = async { awaitUnwanted() }
            select {
                reading.onAwait { it }
                unwanted.onAwait { null }
            }.also { coroutineContext.cancelChildren() }
        }

    private suspend fun awaitUnwanted() {
        combine(
            snapshotFlow(sessionHolds),
            registry.operations.map { registry.stillPreparing(run.operationId, chunkId) },
        ) { holds, preparing -> holds && preparing }.first { wanted -> !wanted }
    }

    /**
     * Prepares [item]. The reads that the composer and Send gave up on keep their workers until the provider returns,
     * which can be all it has, so a patient read that finds none free waits for one. All its tries share one allowance:
     * one that finds a worker late has only the rest for the first byte, and none starts too late to fit.
     */
    private suspend fun readToEnd(
        item: CollectionItem,
        staged: MutableCollection<StagedUploadSource>,
    ): ConversationMediaSender.PreparedStagedAttachments {
        val idleMs = sender.providerReadTimeoutMs
        val firstByteMs = if (patient) composerFirstByteTimeoutMs(idleMs) else idleMs
        val allowance = SharedReadDeadline(firstByteMs)
        var prepared = sender.prepareItem(run, item, staged, firstByteMs)
        while (patient && prepared.providerSaturated && allowance.leftMs >= idleMs * LIMITS_PER_TRY) {
            withContext(Dispatchers.IO) { delay(WORKER_RETRY_MS) }
            prepared = sender.prepareItem(run, item, staged, allowance.leftMs)
        }
        patient = patient && !prepared.providerTimedOut
        return prepared
    }

    private companion object {
        const val WORKER_RETRY_MS = 250L

        /** The least a try can take without a first byte: one idle limit for a worker and one for the provider. */
        const val LIMITS_PER_TRY = 2
    }
}
