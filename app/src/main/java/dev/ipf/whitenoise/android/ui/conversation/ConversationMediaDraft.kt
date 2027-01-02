@file:Suppress("MatchingDeclarationName") // This file owns the draft state and its document-removal helper.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.editor.DraftBackedPhoto
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitter
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.media.editor.editorDigest
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.PreparedPhotoPreview
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns the transient photo-draft workflow for one conversation without growing [ConversationScreen]. */
@Stable
// Draft commands and asynchronous fences share one conversation-scoped owner.
@Suppress("TooManyFunctions", "LargeClass")
internal class ConversationMediaDraftState(
    internal val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    internal val context: Context,
    private val scope: CoroutineScope,
    private val messages: PhotoEditorMessages,
    internal val pendingCameraFiles: PendingCameraCaptureFiles? = null,
    internal val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    internal val providerFirstByteTimeoutMs: Long = composerFirstByteTimeoutMs(providerReadTimeoutMs),
    maxPendingCommitBytes: Long = MAX_PENDING_COMMIT_BYTES,
) {
    // Every inspection, preview and render names its pick's draft's outgoing domain per call.
    private val renderer = PhotoEditorRenderer()
    internal val groupIdHex get() = controller.group.groupIdHex
    internal val preparationMutex = Mutex()
    private val restoreMutex = Mutex()

    /** The outgoing domain of one pick's draft, by slot id or document URI, for previews that hold no controller. */
    fun pickedMediaDomain(pick: String?): MediaTrustDomain = controller.outgoingMediaTrustDomain(pick)

    internal val stager =
        PhotoDraftStager(
            contentResolver = context.contentResolver,
            sources = appState.editorSourceStore,
            sessions = appState.editorSessionStore,
            renderer = renderer,
            drafts = appState.messageDraftRepository,
            outgoingDomain = controller::outgoingMediaTrustDomain,
            alternateAttachmentId = ::legacyImportedDocumentId,
            providerReadTimeoutMs = providerReadTimeoutMs,
            providerFirstByteTimeoutMs = providerFirstByteTimeoutMs,
            commitMutex = preparationMutex,
        )
    private val committer = PhotoEditorCommitter(appState.editorSourceStore, renderer, appState.messageDraftRepository)
    internal val attachmentReader = composerAttachmentReader(controller::outgoingMediaTrustDomain)
    internal var currentSlots: List<PendingMediaSlot> = emptyList()
        private set
    internal var currentDocumentUris: List<Uri> = emptyList()
        private set
    private var currentDocumentIds: Map<String, String> = emptyMap()
    internal var currentAccountRef: String? by mutableStateOf(null)
        private set
    internal var isDisposed: Boolean = false
        private set

    @Volatile private var preservedOnExitIds: Set<String> = emptySet()

    fun preserveOnExit(attachmentIds: Collection<String>) {
        preservedOnExitIds = preservedOnExitIds + attachmentIds
    }

    internal fun keepsNativeDraft(
        accountRef: String,
        attachmentId: String,
    ): Boolean =
        attachmentId in preservedOnExitIds ||
            attachmentId in appState.collectionOwnedDraftIds(accountRef, controller.group.groupIdHex)

    private var restoredDraftRevision: DraftRestorationVersion? = null
    internal val hasRestoredDraft: Boolean get() = restoredDraftRevision != null
    private var inputsRevision by mutableStateOf(0L) // Snapshot state, so a waiting Send sees new picks
    private var editsRevision by mutableStateOf(0L) // and a saved crop, quality change or removal at once.
    private val visualRemovals = ConversationVisualDraftRemovals(appState, groupIdHex, stager, preparationMutex)
    internal val documentOwnerFence = DraftDocumentOwnerFence()
    internal var documentRemovalFence = DraftDocumentRemovalFence()
        private set

    var backedPhotos by mutableStateOf<Map<String, DraftBackedPhoto>>(emptyMap())
        private set
    var preparedPhotos by mutableStateOf<Map<String, DraftPreparedPhoto>>(emptyMap())
        private set
    var preparedDocuments by mutableStateOf<Map<Uri, DraftPreparedPhoto>>(emptyMap())
        private set
    var preparingSlotIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var timedOutUris by mutableStateOf<Set<Uri>>(emptySet())
        private set
    internal val preparations =
        DraftPreparationTracker(appState, { preparingSlotIds = it }, { timedOutUris = it }, maxPendingCommitBytes)
    var nonEditableDescriptions by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var activeEditor by mutableStateOf<ActivePhotoEditor?>(null)
        private set

    private class EditorRequest(
        val slotId: String,
        val origin: Rect?,
    )

    private var requestedEditor: EditorRequest? = null

    /** Tells which picks Send may take before they are prepared. */
    val early = EarlyPhotoReadiness()

    /**
     * Refreshes the latest shelf projection without making it the byte owner, and tells the controller which picks the
     * composer holds, so a draft that was sent or emptied gains no later pick.
     */
    fun updateInputs(
        slots: List<PendingMediaSlot>,
        documentUris: List<Uri>,
        accountRef: String?,
        documentIds: Map<String, String> = emptyMap(),
    ) {
        if (slots != currentSlots || documentUris != currentDocumentUris || documentIds != currentDocumentIds) {
            inputsRevision += 1L
        }
        val ownerChanged = documentOwnerFence.update(accountRef)
        if (ownerChanged) {
            preparations.cancelAll()
            documentRemovalFence = DraftDocumentRemovalFence()
            preservedOnExitIds = emptySet()
        }
        documentRemovalFence.updateInputs(
            previousUris = if (ownerChanged) emptyList() else currentDocumentUris.map(Uri::toString),
            currentUris = documentUris.map(Uri::toString),
        )
        currentSlots.filter { previous -> slots.none { it.uri == previous.uri } }.forEach { removed ->
            pendingCameraFiles?.discard(removed.uri)
        }
        if (ownerChanged || requestedEditor?.slotId?.let { id -> slots.none { it.id == id } } == true) {
            requestedEditor = null
        }
        activeEditor?.takeIf { editor -> ownerChanged || slots.none { it.id == editor.slot.id } }?.let(::dismissEditor)
        currentSlots = slots
        currentDocumentUris = documentUris
        if (documentIds != currentDocumentIds) {
            preparedDocuments =
                preparedDocuments.filter { (uri, prepared) ->
                    documentIds[uri.toString()]?.let { id -> id == prepared.attachment.id } != false
                }
        }
        currentDocumentIds = documentIds
        currentAccountRef = accountRef
        cancelUnretainedPreparations(accountRef)
        // A sent pick that left the composer releases its draft, and an empty composer ends the current one.
        controller.retainOutgoingPicks(slots.mapTo(HashSet()) { it.id } + documentUris.map(Uri::toString))
    }

    /**
     * Stages each missing pick on its own cancellable process-lifetime job, keeping provider I/O off the mutex, and
     * asks the providers which picks are photos so Send can take them before they are prepared (#5944).
     */
    fun prepareMissingAttachments() {
        appState.launchMutation { early.classify(context.contentResolver, currentSlots, providerReadTimeoutMs) }
        launchMissingPreparations()
    }

    val isPreparing: Boolean
        get() = preparingSlotIds.isNotEmpty()

    /** Opens the photo editor immediately if backed, or starts a bounded per-slot preparation without locking. */
    fun openEditor(
        slot: PendingMediaSlot,
        origin: Rect? = null,
    ) {
        if (slot.id in nonEditableDescriptions) return
        requestedEditor = EditorRequest(slot.id, origin)
        val accountRef = currentAccountRef
        when {
            preparations.isActive(slot.id) -> preparations.prioritize(slot.id)
            accountRef == null || !canPreparePhoto(slot, accountRef) -> Unit
            else -> {
                val backed = backedPhotos[slot.id]
                if (backed != null) {
                    scope.launch { if (requestedEditor?.slotId == slot.id) openPhotoEditor(slot, accountRef, backed) }
                } else {
                    preparations.clearFailed(slot.id)
                    preparations.launch(slot.id, isDocument = false) { prep ->
                        if (requestedEditor?.slotId == slot.id) preparePhoto(slot, prep)
                    }
                }
            }
        }
    }

    /** Revokes send ownership immediately, cancelling any in-flight preparation before releasing native bytes. */
    fun releasePreparedPhoto(slot: PendingMediaSlot) {
        val slotId = slot.id
        val wasPreparing = preparations.isActive(slotId)
        preparations.cancel(slotId)
        clearRequestedEditor(slotId)
        activeEditor?.takeIf { it.slot.id == slotId }?.let(::dismissEditor)
        editsRevision += 1L
        val photo = backedPhotos[slotId]
        val prepared = preparedPhotos[slotId]
        backedPhotos -= slotId
        preparedPhotos -= slotId
        nonEditableDescriptions -= slotId
        currentSlots = currentSlots.filterNot { it.id == slotId }
        if (currentSlots.none { it.uri == slot.uri }) pendingCameraFiles?.discard(slot.uri)
        val accountRef = currentAccountRef ?: return
        visualRemovals.remove(accountRef, slot, photo, prepared, wasPreparing)
    }

    fun dismissEditor() {
        activeEditor?.let(::dismissEditor)
    }

    /** A staged result may mutate only the draft slot and account that accepted it. */
    private fun ownsSlot(
        id: String,
        ref: String,
    ): Boolean = currentSlots.any { it.id == id } && currentAccountRef == ref && appState.activeAccountRef == ref

    /** Re-read after suspension: replacing an editor retires its pending completion. */
    private fun ownsEditor(
        editor: ActivePhotoEditor,
        accountRef: String,
    ): Boolean = activeEditor === editor && ownsSlot(editor.slot.id, accountRef)

    /** Fences an accepted crop or quality edit before its asynchronous native write begins. */
    fun saveEditor(
        editor: ActivePhotoEditor,
        recipe: PhotoEditRecipe,
        quality: MediaQuality,
        onSaved: () -> Unit = { dismissEditor(editor) },
    ) {
        if (activeEditor !== editor) return
        val acceptedAccount = currentAccountRef
        if (acceptedAccount == null || !ownsEditor(editor, acceptedAccount)) return
        if (recipe != editor.photo.recipe || quality != editor.photo.quality) editsRevision += 1L
        scope.launch {
            if (!ownsEditor(editor, acceptedAccount)) {
                return@launch
            }
            if (recipe == editor.photo.recipe && quality == editor.photo.quality) {
                if (ownsEditor(editor, acceptedAccount)) {
                    onSaved()
                }
                return@launch
            }
            val accountRef = currentAccountRef
            if (accountRef == null) {
                editor.stateHolder.finishSaving(messages.saveFailed)
                return@launch
            }
            when (
                val result =
                    committer.commitPhoto(
                        accountRef,
                        controller.group.groupIdHex,
                        editor.photo,
                        DraftPhotoEdit(recipe, quality),
                        controller.outgoingMediaTrustDomain(editor.slot.id),
                    )
            ) {
                is PhotoEditorCommitResult.Success -> {
                    if (!ownsEditor(editor, acceptedAccount)) {
                        return@launch
                    }
                    backedPhotos +=
                        editor.slot.id to
                        editor.photo.copy(
                            attachment = result.attachment,
                            attachmentDigest = result.attachment.editorDigest(),
                            recipe = recipe,
                            quality = quality,
                        )
                    onSaved()
                }
                else -> editor.stateHolder.finishSaving(photoEditorSaveFailureMessage(result, messages))
            }
        }
    }

    fun preparedPreviews(): Map<String, PreparedPhotoPreview> = preparedPhotoPreviews(backedPhotos, preparedPhotos)

    /** Native-owned bytes by slot; a file-backed pick has none, so its send reads the slot's file instead. */
    fun preparedAttachments() =
        backedPhotos.mapValues { (_, photo) -> photo.pendingAttachment() } +
            preparedPhotos.sendableBodies()

    /** Returns native-owned document bytes in the URI order used by the shelf, file-backed documents excepted. */
    fun preparedDocumentAttachments() = preparedDocuments.sendableBodies()

    /**
     * Captures picker occurrences and explicit edits for a later durable send completion. Background
     * preparation may populate bytes without replacing that owner; user edits and replacements invalidate it.
     */
    fun captureSendSettlement(): StagedSendSettlement {
        val revision = inputsRevision
        val account = currentAccountRef
        val edits = editsRevision
        val sameDraftAndReply = captureDraftAndReplySettlement(appState, controller)
        return StagedSendSettlement(sameDraftAndReply) {
            val sameOwner = revision == inputsRevision && account == currentAccountRef
            sameOwner && account == appState.activeAccountRef && edits == editsRevision
        }
    }

    /** Removes a document only after an explicit shelf action, cancelling any in-flight read immediately. */
    fun releasePreparedDocument(uri: Uri) {
        editsRevision += 1L
        val uriString = uri.toString()
        val removalFence = documentRemovalFence
        val ownedRemoval = documentOwnerFence.recordRemoval(uriString, removalFence) ?: return
        val document = preparedDocuments[uri]
        preparedDocuments -= uri
        val owner = ownedRemoval.owner
        val accountRef = owner.accountRef
        val groupId = controller.group.groupIdHex
        val attachmentId = document?.attachment?.id ?: documentAttachmentId(accountRef, uri)
        preparations.cancel(attachmentId)
        val sharedRemoval = appState.draftAttachmentRemovalTombstones.begin(accountRef, groupId, attachmentId)
        appState.launchMutation {
            val shouldReselect =
                preparationMutex.withLock {
                    val removed =
                        document ?: appState.messageDraftRepository
                            .draftWithBodiesOf(accountRef, groupId, setOf(attachmentId))
                            .getOrNull()
                            ?.mediaAttachments
                            ?.firstOrNull { it.id == attachmentId }
                            ?.let { DraftPreparedPhoto(it, it.editorDigest()) }
                    removed?.let { stager.removeAttachment(accountRef, groupId, attachmentId, it.attachmentDigest) }
                    appState.draftAttachmentRemovalTombstones.complete(sharedRemoval)
                    removalFence.completeRemoval(ownedRemoval.removal)
                    val currentUris = currentDocumentUris.map(Uri::toString)
                    uri !in preparedDocuments && canPublishDocument(uriString, currentUris, owner, removalFence)
                }
            if (shouldReselect) {
                val freshId = documentAttachmentId(accountRef, uri)
                preparations.launch(freshId, isDocument = true) { prep ->
                    prepareDocumentUri(uri, freshId, owner, removalFence, prep)
                }
            }
        }
    }

    /** Drops screen projections after optimistic acceptance while MDK owns bytes until durable send cleanup. */
    fun forgetAcceptedAttachments(
        mediaSlotIds: Set<String>,
        documentUris: Set<Uri>,
    ) {
        backedPhotos = backedPhotos.filterKeys { it !in mediaSlotIds }
        preparedPhotos = preparedPhotos.filterKeys { it !in mediaSlotIds }
        nonEditableDescriptions = nonEditableDescriptions.filterKeys { it !in mediaSlotIds }
        preparedDocuments = preparedDocuments.filterKeys { it !in documentUris }
    }

    /**
     * Reconciles native-restored shelf entries when the authoritative draft presentation changes. A pass that could not
     * read a stored body the draft may still hold is neither published nor recorded, and runs again.
     */
    suspend fun restorePersistedAttachments(canPublish: () -> Boolean = { true }): RestoredConversationAttachments? =
        restoreRetryingInterruptions { restorePass(canPublish) }

    /** One guarded restore pass: reconciles sends and probes providers off [preparationMutex], commits under lock. */
    private suspend fun restorePass(canPublish: () -> Boolean): DraftRestorePass<RestoredConversationAttachments> =
        restoreMutex.withLock {
            val owner = documentOwnerFence.current() ?: return@withLock DraftRestorePass.Finished(null)
            appState.reconcileDraftSends(owner.accountRef, controller, providerReadTimeoutMs)
            val snapshot = planRestoreSnapshot() ?: return@withLock DraftRestorePass.Finished(null)
            try {
                val materialized =
                    withContext(Dispatchers.IO) {
                        snapshot.attempt.materializeAll(snapshot.plan.reconciliation.unmatched, snapshot.matched)
                    }
                commitRestoreSnapshot(snapshot, materialized, canPublish)
            } finally {
                // A restore cancelled or abandoned before the composer took its files leaves none behind.
                snapshot.attempt.releaseUnadopted()
            }
        }

    /** Captures a fresh native draft snapshot and restore plan under [preparationMutex] without provider I/O. */
    @Suppress("ReturnCount") // Unchanged, missing, or invalidated native snapshots exit before planning.
    private suspend fun planRestoreSnapshot(): DraftRestoreSnapshot? =
        preparationMutex.withLock {
            val owner = documentOwnerFence.current() ?: return@withLock null
            val cleanupRevision = appState.nativeComposerCleanupRevision(owner.accountRef, controller.group.groupIdHex)
            val requested = DraftRestorationVersion(owner, cleanupRevision, inputsRevision)
            val restored = restoredDraftRevision
            if (restored?.owner == owner && restored.nativeRevision == requested.nativeRevision) {
                return@withLock null
            }
            val accountRef = owner.accountRef
            val read =
                readDraftForRestoration(appState.messageDraftRepository, accountRef, controller.group.groupIdHex)
                    .getOrElse { return@withLock null }
            val attachments = read.draft?.mediaAttachments.orEmpty()
            if (
                !documentOwnerFence.isCurrent(owner) ||
                appState.nativeComposerCleanupRevision(owner.accountRef, controller.group.groupIdHex) != cleanupRevision
            ) {
                return@withLock null
            }
            val version = requested.copy(inputsRevision = inputsRevision)
            val inputs = restorationInputs()
            val plan =
                planDraftRestoration(
                    inputs,
                    accountRef,
                    controller.group.groupIdHex,
                    attachments,
                    removedDraftAttachmentIds(accountRef),
                )
            val presentation = ContextDraftPresentation(context, providerReadTimeoutMs)
            val attempt = DraftRestoreAttempt(presentation, appState.messageDraftRepository, accountRef, read)
            val matched = matchedStoredEntries(inputs, plan, read.fileBacked.keys)
            DraftRestoreSnapshot(version, read, plan, matched, attempt)
        }

    /** Revalidates and publishes a materialized restoration under [preparationMutex]. */
    @Suppress("ReturnCount") // Stale, unpublishable, or interrupted snapshots reject without adopting files.
    private suspend fun commitRestoreSnapshot(
        snapshot: DraftRestoreSnapshot,
        materialized: MaterializedRestoration,
        canPublish: () -> Boolean,
    ): DraftRestorePass<RestoredConversationAttachments> =
        preparationMutex.withLock {
            val version = snapshot.version
            val restored = restoredDraftRevision
            val alreadyApplied = restored?.owner == version.owner && restored.nativeRevision == version.nativeRevision
            val currentCleanup = appState.nativeComposerCleanupRevision(version.owner.accountRef, groupIdHex)
            if (
                alreadyApplied ||
                !restorationIsCurrent(version, documentOwnerFence, currentCleanup, inputsRevision) ||
                !canPublish()
            ) {
                return@withLock DraftRestorePass.Finished(null)
            }
            if (snapshot.attempt.interrupted) return@withLock DraftRestorePass.Interrupted
            restoredDraftRevision = version
            val projection =
                projectDraftRestoration(
                    restorationInputs(),
                    snapshot.plan,
                    materialized.added,
                    removedDraftAttachmentIds(version.owner.accountRef),
                    messages.sourceUnavailable,
                    materialized.relinked,
                )
            preparedPhotos = projection.inputs.preparedPhotos.withStoredSizes(snapshot.read)
            preparedDocuments = projection.inputs.preparedDocuments.withStoredSizes(snapshot.read)
            activeEditor?.takeIf { it.slot.id in snapshot.plan.removedPhotos }?.let(::dismissEditor)
            backedPhotos = projection.inputs.backedPhotos
            nonEditableDescriptions = projection.inputs.descriptions
            snapshot.attempt.adopt()
            DraftRestorePass.Finished(projection.shelf())
        }

    /** Snapshots the composer's current shelf and prepared attachments for restoration planning. */
    private fun restorationInputs() =
        DraftRestorationInputs(
            currentSlots,
            DraftDocumentShelf(currentDocumentUris, currentDocumentIds),
            preparedPhotos,
            preparedDocuments,
            backedPhotos,
            nonEditableDescriptions,
        )

    /** Combines this composer's fences with process-owned cleanup still running for the account. */
    private fun removedDraftAttachmentIds(accountRef: String): Set<String> =
        documentRemovalFence.removedAttachmentIds(accountRef, controller.group.groupIdHex, currentDocumentIds) +
            appState.draftAttachmentRemovalTombstones.attachmentIds(accountRef, controller.group.groupIdHex) +
            appState.collectionOwnedDraftIds(accountRef, controller.group.groupIdHex)

    /** Preserves native identity for shelf entries relinked to a presentation file during restoration. */
    fun savedDocumentIds(uris: List<Uri>): Map<String, String> =
        uris
            .mapNotNull { uri ->
                val id = currentDocumentIds[uri.toString()] ?: preparedDocuments[uri]?.attachment?.id
                id?.let { uri.toString() to it }
            }.toMap()

    /** Resolves the selected document's identity for both staging and explicit removal. */
    internal fun documentAttachmentId(
        accountRef: String,
        uri: Uri,
    ): String =
        currentDocumentIds[uri.toString()]
            ?: stagedDocumentAttachmentId(accountRef, controller.group.groupIdHex, uri.toString())

    /** Records a prepared document after in-lock revalidation succeeds. */
    internal fun recordPreparedDocument(
        uri: Uri,
        prepared: DraftPreparedPhoto,
    ) {
        preparedDocuments += uri to prepared
    }

    /** Releases presentation resources without deleting the native attachment draft. */
    fun dispose() {
        isDisposed = true
        requestedEditor = null
        dismissEditor()
        releaseDraftPresentationFiles(context, currentSlots.isEmpty() && currentDocumentUris.isEmpty())
        controller.clearRetainedUploads()
    }

    /** Delegates one photo or video slot to its bounded off-mutex preparation routine. */
    private suspend fun preparePhoto(
        slot: PendingMediaSlot,
        prep: DraftPreparationContext = DraftPreparationContext.Direct,
    ) = preparePhotoSlot(slot, prep)

    internal fun canPreparePhoto(
        slot: PendingMediaSlot,
        accountRef: String,
    ): Boolean =
        ownsSlot(slot.id, accountRef) &&
            !visualRemovals.isRemoving(accountRef, slot) &&
            !appState.earlySendOwnsPhoto(accountRef, groupIdHex, slot.id)

    internal suspend fun publishPreparedVisual(
        slot: PendingMediaSlot,
        accountRef: String,
        prepared: DraftPreparedPhoto,
        sourceUnavailable: Boolean = false,
    ) {
        pendingCameraFiles?.releasePersisted(slot.uri)
        val restored = prepared.restoredFromNative
        val accepted = visualRemovals.acceptPrepared(accountRef, slot.id, prepared.attachment.id, restored)
        if (accepted || visualRemovals.isRemoving(accountRef, slot)) return
        if (ownsSlot(slot.id, accountRef)) {
            preparedPhotos += slot.id to prepared
            if (sourceUnavailable) {
                nonEditableDescriptions += slot.id to messages.sourceUnavailable
                showUnavailableIfRequested(slot.id)
            }
        } else if (!restored && !keepsNativeDraft(accountRef, prepared.attachment.id)) {
            stager.removeAttachment(accountRef, groupIdHex, prepared.attachment.id, prepared.attachmentDigest)
        }
    }

    /** Rejects results from an old account lifetime or its detached removal fence. */
    internal fun canPublishDocument(
        uri: String,
        currentUris: List<String>,
        owner: DraftDocumentOwner,
        removalFence: DraftDocumentRemovalFence,
    ): Boolean =
        documentOwnerFence.isCurrent(owner) &&
            removalFence === documentRemovalFence &&
            removalFence.canPublish(uri, currentUris)

    /** Publishes a staging result while the slot still owns it, returning it for editor open outside the lock. */
    internal suspend fun handleStagedPhoto(
        slot: PendingMediaSlot,
        accountRef: String,
        photo: DraftBackedPhoto,
    ): DraftBackedPhoto? {
        pendingCameraFiles?.releasePersisted(slot.uri)
        val attachmentId = photo.attachment.id
        val restored = photo.restoredFromNative
        val accepted = visualRemovals.acceptPrepared(accountRef, slot.id, attachmentId, restored, photo.sourceLeaseId)
        val removing = accepted || visualRemovals.isRemoving(accountRef, slot)
        if (removing || !ownsSlot(slot.id, accountRef)) {
            if (!removing && !restored && !keepsNativeDraft(accountRef, attachmentId)) {
                stager.remove(accountRef, groupIdHex, photo)
            }
            clearRequestedEditor(slot.id)
            return null
        }
        preparedPhotos -= slot.id
        nonEditableDescriptions -= slot.id
        backedPhotos += slot.id to photo
        return photo
    }

    internal suspend fun openPhotoEditor(
        slot: PendingMediaSlot,
        accountRef: String,
        photo: DraftBackedPhoto,
    ) {
        val request = requestedEditor?.takeIf { it.slotId == slot.id } ?: return
        val sourceBytes = withContext(Dispatchers.IO) { appState.editorSourceStore.bytes(photo.sourceLeaseId) }
        val preview = sourceBytes?.let { renderer.decodePreview(it, controller.outgoingMediaTrustDomain(slot.id)) }
        val stillBacked = backedPhotos[slot.id] === photo && canPreparePhoto(slot, accountRef)
        if (!currentCoroutineContext().isActive || requestedEditor !== request || !stillBacked) {
            if (requestedEditor === request) requestedEditor = null
            preview?.recycle()
        } else if (preview == null) {
            requestedEditor = null
            appState.present(R.string.toast_couldnt_decode_image, copyable = true)
        } else {
            requestedEditor = null
            dismissEditor()
            activeEditor =
                ActivePhotoEditor(
                    origin = request.origin,
                    slot = currentSlots.firstOrNull { it.id == slot.id } ?: slot,
                    photo = photo,
                    previewBitmap = preview,
                    stateHolder =
                        PhotoEditorStateHolder(
                            initialRecipe = photo.recipe,
                            initialQuality = photo.quality,
                            orientedSize = photo.sourceInfo.orientedSize,
                        ),
                )
        }
    }

    internal fun markNotEditable(
        slotId: String,
        result: PhotoDraftStageResult.NotEditable,
    ) {
        val description = nonEditablePhotoDescription(result, messages)
        nonEditableDescriptions += slotId to description
        if (requestedEditor?.slotId == slotId) {
            requestedEditor = null
            appState.presentText(AppText.Plain(description), copyable = true)
        }
    }

    internal fun showUnavailableIfRequested(slotId: String) {
        if (requestedEditor?.slotId != slotId) return
        requestedEditor = null
        appState.presentText(AppText.Plain(messages.sourceUnavailable), copyable = true)
    }

    internal fun clearRequestedEditor(slotId: String) {
        if (requestedEditor?.slotId == slotId) requestedEditor = null
    }

    fun dismissEditor(editor: ActivePhotoEditor) {
        if (activeEditor !== editor) return
        editor.previewBitmap.recycle()
        activeEditor = null
    }
}

/**
 * Removes the staged document at [index] and returns the documents left. Every copy of one file shares its prepared
 * bytes and native draft attachment, so [release] runs only once no other copy of that file stays staged.
 */
internal fun removeStagedDocumentAt(
    documents: List<Uri>,
    index: Int,
    release: (Uri) -> Unit,
): List<Uri> {
    val kept = documents.filterIndexed { itemIndex, _ -> itemIndex != index }
    documents.getOrNull(index)?.takeIf { it !in kept }?.let(release)
    return kept
}
