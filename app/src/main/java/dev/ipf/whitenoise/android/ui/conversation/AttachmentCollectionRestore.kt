package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import android.os.SystemClock
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.withStoredDraftAdmission
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

private const val MAX_CONCURRENT_RESTORE_PROBES = 4

/**
 * Recovers this conversation's journaled operations after the process ended. Provider readability probes run
 * concurrently behind the stall watchdog BEFORE acquiring stored-draft admission, so a wedged provider can neither
 * hold draft locks nor mark unrelated healthy items unrecoverable under pool saturation.
 */
internal suspend fun WhiteNoiseAppState.restoreCollectionOperations(
    accountRef: String,
    groupIdHex: String,
    readable: (String) -> Boolean,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    tokenStatus: suspend (String) -> CollectionTokenStatus? = mdkCollectionTokenStatus(accountRef, groupIdHex),
) {
    val registry = attachmentCollections
    val journaled = withContext(Dispatchers.IO) { registry.journaledFor(accountRef, groupIdHex) }
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(providerReadTimeoutMs)
    val unrecoverableByOp =
        journaled.associate { operation ->
            operation.id to probeUnrecoverableCollectionItems(operation, readable, deadlineNanos)
        }
    withStoredDraftAdmission(accountRef, groupIdHex) {
        registry.operations.value.values
            .filter { it.accountRef == accountRef && it.groupIdHex == groupIdHex && it.needsStoredDraftCleanup }
            .forEach { finishCollectionDraftCleanup(it.id) }
        journaled.forEach { operation ->
            restoreCollectionOperation(
                operation,
                unrecoverableByOp[operation.id].orEmpty(),
                tokenStatus,
            )
        }
    }
}

/**
 * Probes unsettled URIs concurrently under a shared wall-clock [deadlineNanos] without holding draft admission locks.
 * Only confirmed unreadable or timed-out URIs become unrecoverable; [ProviderReadResult.Saturated] stays retryable, and
 * so does a timed-out photo of an early send, which Resume reads with the wait a slow cloud provider needs.
 */
private suspend fun probeUnrecoverableCollectionItems(
    operation: AttachmentCollectionOperation,
    readable: (String) -> Boolean,
    deadlineNanos: Long,
): Set<String> {
    val unsettled = operation.items.filterNot { it.state.isSettled }
    if (unsettled.isEmpty()) return emptySet()
    val permits = Semaphore(MAX_CONCURRENT_RESTORE_PROBES)
    return coroutineScope {
        unsettled
            .map { item ->
                async {
                    if (item.uri.isBlank()) {
                        item.id
                    } else {
                        permits.withPermit {
                            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                            if (remainingMs <= 0L) {
                                // Aggregate deadline exhausted by earlier stalls; keep remaining items retryable.
                                null
                            } else {
                                val authority = runCatching { Uri.parse(item.uri).authority }.getOrNull()
                                val read =
                                    runBoundedProviderRead(
                                        timeoutMs = remainingMs,
                                        maxTotalMs = remainingMs,
                                        authority = authority,
                                    ) {
                                        readable(item.uri)
                                    }
                                when (read) {
                                    is ProviderReadResult.Completed -> if (read.value) null else item.id
                                    ProviderReadResult.TimedOut -> operation.lostToTimeout(item)
                                    ProviderReadResult.Saturated -> null
                                }
                            }
                        }
                    }
                }
            }.awaitAll()
            .filterNotNull()
            .toSet()
    }
}

/** The id of [item] after its probe timed out, or null when Resume still gives it the long wait for a slow provider. */
private fun AttachmentCollectionOperation.lostToTimeout(item: CollectionItem): String? {
    val readsPatiently = sentEarly && item.kind == CollectionItemKind.MEDIA
    return item.id.takeUnless { readsPatiently }
}

/** Reconciles the native send tokens and retains accepted records until any selected-draft cleanup succeeds. */
private suspend fun WhiteNoiseAppState.restoreCollectionOperation(
    journaled: AttachmentCollectionOperation,
    probedUnrecoverable: Set<String>,
    tokenStatus: suspend (String) -> CollectionTokenStatus?,
) {
    val registry = attachmentCollections
    val admission = registry.admissions.begin(journaled.accountRef, journaled.groupIdHex)
    try {
        val statuses = collectionTokenStatuses(journaled, { false }, tokenStatus)
        val reconciled = journaled.withTokenStatuses(statuses, registry.now())
        // A token MDK could not be asked about may already be sent, so its record is kept for another try.
        val unresolved = CollectionTokenStatus.UNRESOLVED in statuses.values
        val unrecoverable =
            reconciled.items
                .filter { !it.state.isSettled && it.id in probedUnrecoverable }
                .mapTo(linkedSetOf()) { it.id }
        val restored =
            reconciled.copy(
                chunks = reconciled.chunks.map { it.retainRestoredAdmission(statuses) },
                paused = true,
                unrecoverableItemIds = unrecoverable,
            )
        if (!registry.adopt(restored, admission)) return
        when {
            reconciled.needsStoredDraftCleanup -> finishCollectionDraftCleanup(reconciled.id)
            !unresolved && (reconciled.ownedByComposerDraft || reconciled.isFinished) -> {
                val refreshed = registry.discard(reconciled.id)
                if (!refreshed && journaled.items.any { it.storedDraft != null }) {
                    retainedConversationStates.recordNativeComposerCleanup(journaled.accountRef, journaled.groupIdHex)
                }
            }
        }
    } finally {
        registry.admissions.release(admission)
    }
}

/** An old record can omit the admission flag. Cancel already preserves uploads, but must also keep these tokens. */
private fun CollectionChunk.retainRestoredAdmission(statuses: Map<String, CollectionTokenStatus>): CollectionChunk =
    if (
        !state.isSettled &&
        state != CollectionChunkState.UPLOADING &&
        statuses[clientToken] == CollectionTokenStatus.UNRESOLVED
    ) {
        copy(admissionUnresolved = true)
    } else {
        this
    }

private val boundCollectionSenders =
    java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<ConversationMediaSender>>()

/**
 * Makes [sender] the one later chunks of its conversation use, so an operation started before rotation or
 * activity recreation keeps queuing into the screen the user now sees.
 */
internal fun bindCollectionSender(sender: ConversationMediaSender) {
    val account = sender.controller.boundAccountRef ?: return
    boundCollectionSenders["$account|${sender.controller.group.groupIdHex}"] = java.lang.ref.WeakReference(sender)
}

/** The most recently bound sender for a conversation, while its screen is still reachable. */
internal fun latestCollectionSender(
    accountRef: String,
    groupIdHex: String,
): ConversationMediaSender? = boundCollectionSenders["$accountRef|$groupIdHex"]?.get()

/** Seeds one prepared collection chunk onto [sender]'s controller and releases any unadopted staged snapshots. */
@Suppress("LongParameterList") // Sender, run context, chunk snapshot, prepared bytes, and fallback failure toast.
internal suspend fun seedPreparedChunk(
    sender: ConversationMediaSender,
    run: CollectionRun,
    operation: AttachmentCollectionOperation,
    chunk: CollectionChunk,
    prepared: PreparedChunk,
    visualFailureToast: Int,
): ConversationController.QueuedAttachmentSend? {
    var seeded: ConversationController.QueuedAttachmentSend? = null
    try {
        val stagedAttachments =
            ConversationMediaSender.PreparedStagedAttachments(
                prepared.images,
                DocumentReadOutcome(prepared.documents, emptySet(), false, 0L),
                imageOverflowed = false,
                visualFailureToast = visualFailureToast,
            )
        val caption =
            if (chunk.carriesCaption) {
                run.caption ?: operation.followUpCaption
            } else {
                operation.followUpCaption
            }
        seeded =
            sender
                .seedPreparedAttachments(
                    stagedAttachments,
                    caption,
                    SystemClock.elapsedRealtime(),
                    replyTarget = null,
                    replyVersion = 0L,
                    presentationId = operation.presentationId(chunk),
                ).singleOrNull()
        seeded?.let { queued ->
            val uploads = sender.controller.retainedMediaUploads
            uploads.get(queued.key)?.detachedAlbum = operation.liveCaption?.destination
        }
    } finally {
        withContext(NonCancellable) {
            val adopted = adoptedStagedSources(sender.controller, listOfNotNull(seeded))
            releaseUnadoptedStagedSources(prepared.staged, adopted)
        }
    }
    if (seeded == null) {
        val collections = sender.appState.detachedStagedSends.collections
        collections.releaseUnqueued(sender.appState, operation)
    }
    return seeded
}
