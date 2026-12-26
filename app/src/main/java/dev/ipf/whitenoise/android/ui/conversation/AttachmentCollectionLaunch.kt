package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.share.PrivateShareSendLease
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.UnverifiedStoredDraftPdf
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelUnaccepted
import dev.ipf.whitenoise.android.state.claimCollectionResume
import dev.ipf.whitenoise.android.state.collectionDocumentIds
import dev.ipf.whitenoise.android.state.journalHash
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.registerVisibleCollectionHandoff
import dev.ipf.whitenoise.android.state.releaseCollectionResume
import dev.ipf.whitenoise.android.state.replanned
import dev.ipf.whitenoise.android.state.resolveFollowUpAgentMentions
import dev.ipf.whitenoise.android.state.resumedWithout
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.shouldAcceptMediaUploadForAccount
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withoutFailedItems
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.queryContentSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** What one Send hands to a collection operation; [caption] is already trimmed and null when blank. */
internal data class CollectionSendRequest(
    val imageSlots: List<PendingMediaSlot>,
    val documentUris: List<Uri>,
    val caption: String?,
    val preparedImages: Map<String, PendingAttachment> = emptyMap(),
    val preparedDocuments: Map<Uri, PendingAttachment> = emptyMap(),
    val draftClear: DraftSendClearToken? = null,
    val keepPdfMetadata: Set<Uri> = emptySet(),
    /** The declared types of the photos Send took before the composer prepared them, by slot id. */
    val unpreparedPhotos: Map<String, String> = emptyMap(),
    val sendAdmission: StagedSendAdmission = StagedSendAdmission(),
    val followUpAgentMentions: List<String> = emptyList(),
) {
    /** The slot ids of [unpreparedPhotos]. */
    val unpreparedPhotoIds: Set<String> get() = unpreparedPhotos.keys
}

/** The PDF sources this request still needs, so a resume asks only about those. */
private fun CollectionSendRequest.keptPdfUris(operation: AttachmentCollectionOperation): Set<Uri> =
    documentUris
        .zip(operation.items.drop(imageSlots.size))
        .filter { (originalUri, _) -> originalUri in keepPdfMetadata }
        .mapTo(mutableSetOf()) { (_, item) -> Uri.parse(item.uri) }

/** Keeps prepared inputs on the first run, while a recovered run rebuilds from the journal. */
private fun CollectionSendRequest.startRun(
    operation: AttachmentCollectionOperation,
    epoch: Long,
): CollectionRun =
    CollectionRun(
        operation.id,
        operation.accountRef,
        operation.groupIdHex,
        epoch,
        caption,
        preparedImages.withoutStoredFiles(),
        preparedDocuments.withoutStoredFiles(),
        draftClear,
        keepPdfMetadata = keptPdfUris(operation),
    )

/** What MDK knows about a chunk token after the process that recorded it ended. */
internal enum class CollectionTokenStatus {
    /** MDK owns the message: published, queued, or engine-owned. */
    ACCEPTED,

    /** MDK never admitted the token, or refused it; the chunk must be sent again. */
    NOT_ACCEPTED,

    /** The probe failed, so nothing is known; the chunk and its token stay as they are until asked again. */
    UNRESOLVED,
}

/** Asks MDK for a token's local send status; MDK having no record means not accepted, a failed probe unresolved. */
internal fun WhiteNoiseAppState.mdkCollectionTokenStatus(
    accountRef: String,
    groupIdHex: String,
): suspend (String) -> CollectionTokenStatus? =
    { token ->
        runCatchingCancellable {
            when (marmotIo { localSendStatus(accountRef, groupIdHex, token) }) {
                is LocalSendStatusFfi.Completed,
                is LocalSendStatusFfi.Queued,
                is LocalSendStatusFfi.EngineOwned,
                -> CollectionTokenStatus.ACCEPTED
                LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers, null ->
                    CollectionTokenStatus.NOT_ACCEPTED
            }
        }.getOrDefault(CollectionTokenStatus.UNRESOLVED)
    }

/**
 * Starts a collection operation for a non-reply Send of more than one item. Private share sources are leased
 * for the whole operation, the plan is journaled, and only then does the shelf settle and chunk 1 begin.
 * [onAfterSend] reveals the pending rows once the shelf settles. [send] keeps the items' outgoing draft open
 * until the operation stops running here, so its later chunks and their thumbnails decode in that draft's worker.
 */
@Suppress("LongMethod") // The journal and plaintext copies have one cancellation-safe admission.
internal fun ConversationMediaSender.startCollectionSend(
    request: CollectionSendRequest,
    completion: StagedMediaSendCompletion,
    onAfterSend: () -> Unit,
    send: dev.ipf.whitenoise.android.media.OutgoingSend,
) {
    val account =
        controller.boundAccountRef ?: return completion.reject().also { controller.endOutgoingSend(send) }
    val groupIdHex = controller.group.groupIdHex
    val sessionEpoch = appState.mediaUploadSessionEpoch()
    val sourceAccount = appState.accounts.firstOrNull { it.label == account }?.accountIdHex
    val permit = captureSharedPlaintextWrite(account)
    val registry = appState.attachmentCollections
    val admission = registry.admissions.begin(account, groupIdHex)
    val original = this
    val startedAtElapsedMs = SystemClock.elapsedRealtime()
    appState.launchMutation {
        var lease: PrivateShareSendLease? = null
        var stagedOperation: AttachmentCollectionOperation? = null
        var started = false
        try {
            val uris = request.imageSlots.map { it.uri } + request.documentUris
            lease =
                acquireStagedSources(context, uris, sourceAccount).getOrElse {
                    // Without the lease, stale cleanup could delete private sources before their chunk is read.
                    return@launchMutation appState.present(R.string.share_import_storage)
                }
            val followUpMentions =
                request.followUpAgentMentions.ifEmpty {
                    appState.resolveFollowUpAgentMentions(controller, request.caption)
                }
            val resolvedRequest =
                if (followUpMentions == request.followUpAgentMentions) {
                    request
                } else {
                    request.copy(followUpAgentMentions = followUpMentions)
                }
            val shared = SharedReadDeadline(providerReadTimeoutMs)
            val sizes = resolveCollectionItemSizes(context, resolvedRequest, shared.forSizes(resolvedRequest).leftMs)
            val operation =
                withContext(Dispatchers.IO) {
                    val sizing = CollectionSizing(appState.mediaQuality, sizes)
                    val plan =
                        planCollectionOperation(
                            context,
                            account,
                            groupIdHex,
                            resolvedRequest,
                            registry.now(),
                            sizing,
                        )
                    stagedOperation = plan
                    val copied = appState.copyStoredCollectionSources(context, plan, resolvedRequest, permit)
                    holdEarlyPhotos(context, copied, resolvedRequest, permit, shared)
                }
            // Keep Main-confined route/caption checks on Main before and after the IO journal handoff.
            val outcome = appState.admitCollectionOperation(resolvedRequest, operation, sessionEpoch, admission)
            if (outcome == CollectionAdmissionResult.STORAGE_FAILED) appState.present(R.string.share_import_storage)
            started = outcome == CollectionAdmissionResult.ADMITTED
            if (!started) return@launchMutation
            completion.accept()
            controller.registerVisibleCollectionHandoff(operation.id, startedAtElapsedMs)
            onAfterSend()
            val run = resolvedRequest.startRun(operation, sessionEpoch)
            val held = lease.also { lease = null }
            AttachmentCollectionSender { latestCollectionSender(account, groupIdHex) ?: original }.drive(run, held)
        } catch (_: UnverifiedStoredDraftPdf) {
            appState.present(R.string.media_file_pdf_metadata_kept)
        } catch (_: IOException) {
            appState.present(R.string.share_import_storage)
        } finally {
            registry.admissions.release(admission)
            controller.endOutgoingSend(send)
            lease?.let { withContext(NonCancellable + Dispatchers.IO) { it.release() } }
            if (!started) {
                stagedOperation?.let { plan ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        CollectionDraftSourceFiles(context.cacheDir).deleteKey(journalHash(plan.id))
                    }
                }
                completion.reject()
            }
        }
    }
}

/**
 * Builds the journaled operation: stable item ids in shelf order, and a byte-bounded deterministic chunk plan. A photo
 * nobody prepared yet counts with the size it is expected to have at the [sizing] quality.
 */
@Suppress("LongParameterList") // The operation's owner, its picks, the clock and how its picks are sized.
internal fun planCollectionOperation(
    context: Context,
    accountRef: String,
    groupIdHex: String,
    request: CollectionSendRequest,
    nowMs: Long,
    sizing: CollectionSizing = CollectionSizing(),
): AttachmentCollectionOperation {
    val resolver = context.contentResolver
    val sized = { prepared: PendingAttachment?, uri: Uri ->
        prepared?.byteCount
            ?: if (sizing.sizes != null) {
                sizing.sizes[uri]
            } else {
                queryContentSize(resolver, uri).takeIf { it >= 0L }
            }
    }
    val documentIds = collectionDocumentIds(request.documentUris.map(Uri::toString))
    val media =
        request.imageSlots.map { slot ->
            val size = sized(request.preparedImages[slot.id], slot.uri)
            val type = request.unpreparedPhotos[slot.id]
            val planned = if (type == null) size else estimatedPreparedPhotoBytes(size, type, sizing.quality)
            CollectionItem(slot.id, slot.uri.toString(), CollectionItemKind.MEDIA) to planned
        }
    val documents =
        request.documentUris.mapIndexed { index, uri ->
            CollectionItem(documentIds[index], uri.toString(), CollectionItemKind.DOCUMENT) to
                sized(request.preparedDocuments[uri], uri)
        }
    val all = media + documents
    val id = UUID.randomUUID().toString()
    return AttachmentCollectionOperation(
        id = id,
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        items = all.map { it.first },
        chunks = planAttachmentChunks(id, all.map { (item, size) -> PlannedCollectionItem(item.id, item.kind, size) }),
        createdAtMs = nowMs,
        updatedAtMs = nowMs,
        followUpAgentMentions = request.followUpAgentMentions,
    )
}

/**
 * Whether MDK accepted no chunk yet, so the composer's native draft still owns the selection and caption. A send that
 * took photos early owns them itself: the draft never held them, so dropping the operation would lose them.
 */
internal val AttachmentCollectionOperation.ownedByComposerDraft: Boolean
    get() = !sentEarly && chunks.none { it.state == CollectionChunkState.ACCEPTED }

/** MDK's answer for each recorded token of an unsettled chunk not queued here; a failed probe is unresolved. */
internal suspend fun collectionTokenStatuses(
    operation: AttachmentCollectionOperation,
    stillQueued: (String) -> Boolean,
    tokenStatus: suspend (String) -> CollectionTokenStatus?,
): Map<String, CollectionTokenStatus> =
    operation.chunks
        .filter { !it.state.isSettled }
        .mapNotNull { it.clientToken?.takeUnless(stillQueued) }
        .associateWith { token -> tokenStatus(token) ?: CollectionTokenStatus.UNRESOLVED }

/** Applies MDK's answers to the chunks that still hold the probed tokens; any other chunk is left alone. */
internal fun AttachmentCollectionOperation.withTokenStatuses(
    statuses: Map<String, CollectionTokenStatus>,
    nowMs: Long,
): AttachmentCollectionOperation =
    chunks.filter { !it.state.isSettled }.fold(this) { result, chunk ->
        when (chunk.clientToken?.let(statuses::get)) {
            CollectionTokenStatus.ACCEPTED ->
                result.withChunkState(chunk.id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, nowMs)
            CollectionTokenStatus.NOT_ACCEPTED -> result.replanned(chunk.id, nowMs)
            CollectionTokenStatus.UNRESOLVED, null -> result
        }
    }

/**
 * Continues a paused operation with the same stable ids: MDK is asked about recorded tokens again, unreadable
 * items are skipped and named, and the remaining chunks are sent in order from their URIs.
 */
@Suppress("LongMethod") // The claim spans token reconciliation, consent and journal admission.
internal fun ConversationMediaSender.resumeCollection(
    operationId: String,
    canAskForPdfConsent: () -> Boolean = { false },
    tokenStatus: (suspend (String) -> CollectionTokenStatus?)? = null,
) {
    val registry = appState.attachmentCollections
    val paused = registry.operations.value[operationId]?.takeIf { it.paused } ?: return
    // Claimed before the first suspension, so a second tap cannot start a second runner for the same chunks.
    if (!claimCollectionResume(operationId)) return
    val sessionEpoch = appState.mediaUploadSessionEpoch()
    val original = this
    appState.launchMutation {
        var skipped = 0
        var keepPdfMetadata = emptySet<Uri>()
        val updated =
            try {
                val optimistic = appState.optimisticMessages(paused.accountRef, paused.groupIdHex)
                val statuses =
                    collectionTokenStatuses(
                        paused,
                        { token -> optimistic[collectionChunkKey(token)] != null },
                        tokenStatus ?: appState.mdkCollectionTokenStatus(paused.accountRef, paused.groupIdHex),
                    )
                if (CollectionTokenStatus.UNRESOLVED in statuses.values) {
                    // Sending on could duplicate a chunk MDK may already hold, so the operation stays paused.
                    appState.present(R.string.error_try_again)
                    return@launchMutation
                }
                val reconciled = paused.withTokenStatuses(statuses, registry.now())
                if (reconciled.ownedByComposerDraft) {
                    // As on restore: with nothing accepted, the composer's draft still owns the selection, the
                    // caption and its clearing, so sending from here would lose the caption or duplicate the draft.
                    registry.update(operationId) { it.withTokenStatuses(statuses, registry.now()) }
                    registry.discard(operationId)
                    appState.retainedConversationStates.recordNativeComposerCleanup(
                        paused.accountRef,
                        paused.groupIdHex,
                    )
                    return@launchMutation
                }
                keepPdfMetadata = confirmResumedPdfMetadata(reconciled, canAskForPdfConsent) ?: return@launchMutation
                if (!shouldAcceptMediaUploadForAccount(
                        paused.accountRef,
                        sessionEpoch,
                        appState.activeAccountRef,
                        appState.mediaUploadSessionEpoch(),
                    ) ||
                    registry.operations.value[operationId] != paused
                ) {
                    return@launchMutation
                }
                withContext(Dispatchers.IO) {
                    registry.update(operationId) { current ->
                        skipped = current.unrecoverableItemIds.size
                        current
                            .withTokenStatuses(statuses, registry.now())
                            .resumedWithout(current.unrecoverableItemIds, 1, registry.now())
                    }
                }
            } finally {
                releaseCollectionResume(operationId)
            }
        val resumed = updated ?: return@launchMutation
        if (resumed.needsStoredDraftCleanup) appState.finishCollectionDraftCleanup(operationId)
        if (resumed.nextChunk == null) return@launchMutation
        val sourceAccount = appState.accounts.firstOrNull { it.label == resumed.accountRef }?.accountIdHex
        val lease =
            acquireStagedSources(context, resumed.items.map { Uri.parse(it.uri) }, sourceAccount).getOrElse {
                // Unleased private sources could be cleaned up mid-read, so the operation waits paused instead.
                registry.update(operationId) { op -> op.copy(paused = true, updatedAtMs = registry.now()) }
                return@launchMutation appState.present(R.string.share_import_storage)
            }
        if (skipped > 0) appState.presentSkippedAttachments(skipped, R.string.attachment_collection_reselect)
        driveResumedCollection(resumed, sessionEpoch, lease, original, keepPdfMetadata)
    }
}

/**
 * Retries the chunk holding later ones through the same path as its failed message. A failure before a message
 * was queued can start a fresh preparation directly.
 */
internal suspend fun ConversationController.retryCollectionChunk(
    operationId: String,
    chunkId: String,
) {
    val registry = appState.attachmentCollections
    val chunk =
        registry.operations.value[operationId]
            ?.chunks
            ?.firstOrNull { it.id == chunkId }
    if (chunk?.state != CollectionChunkState.FAILED) return
    val queued = chunk.clientToken?.let { optimisticMessages[collectionChunkKey(it)] }
    if (queued != null) {
        if (queued.status == MessageStatus.Failed) retryFailedSend(queued)
    } else if (chunk.clientToken == null) {
        registry.update(operationId) { it.replanned(chunkId, registry.now()) }
    }
}

/**
 * Removes a failed chunk's unsent items from the operation so later chunks can go; its bubble is discarded. When only
 * some photos of the chunk could not be prepared, just those are removed and the rest of the message is sent.
 */
internal suspend fun ConversationController.skipCollectionChunk(
    operationId: String,
    chunkId: String,
) {
    val registry = appState.attachmentCollections
    val chunk =
        registry.operations.value[operationId]
            ?.chunks
            ?.firstOrNull { it.id == chunkId } ?: return
    if (chunk.state.isSettled) return
    chunk.clientToken?.let { token -> timeline.firstOrNull { it.id == collectionChunkKey(token) } }?.let {
        discardFailedSend(it)
    }
    registry.update(operationId) { it.withoutFailedItems(chunk, registry.now()) }
}

/**
 * Cancels everything MDK has not accepted. A queued chunk is withdrawn through its bubble; if MDK already
 * owns it, the cancellation is refused there and the chunk later settles as sent. A paused operation has no
 * runner, so its record is dropped at once.
 */
internal suspend fun ConversationController.cancelCollection(operationId: String) {
    val registry = appState.attachmentCollections
    val before = registry.operations.value[operationId] ?: return
    val cancelled = registry.update(operationId) { it.cancelUnaccepted(registry.now()) }
    // Whatever was cancelled stays in the native draft, so the shelf that was hiding it reads the draft again.
    appState.showReleasedCollectionOriginals(before)
    if (before.paused || cancelled == null) return registry.discard(operationId)
    // Tokens come from the cancelled snapshot, so one recorded after `before` is withdrawn as well, and a chunk
    // MDK accepted meanwhile is never touched.
    val wasOpen = before.chunks.filter { !it.state.isSettled }.mapTo(hashSetOf()) { it.id }
    val withdrawn =
        cancelled.chunks.filter { chunk ->
            chunk.state != CollectionChunkState.ACCEPTED && (!chunk.state.isSettled || chunk.id in wasOpen)
        }
    withdrawn.mapNotNull { it.clientToken }.forEach { token ->
        val item = timeline.firstOrNull { it.id == collectionChunkKey(token) } ?: return@forEach
        if (item.status == MessageStatus.Failed) {
            discardFailedSend(item)
        } else {
            deleteMessage(item.record, presentFailure = false, optimisticKeyOverride = item.id)
        }
    }
}
