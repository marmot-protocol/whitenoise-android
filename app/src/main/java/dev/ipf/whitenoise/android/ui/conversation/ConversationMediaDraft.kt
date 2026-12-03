@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAcceptanceToken
import dev.ipf.whitenoise.android.ui.conversation.media.LocalPendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.MediaPreviewScreen
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.PreparedPhotoPreview
import dev.ipf.whitenoise.android.ui.conversation.media.PreparedPhotoQuality
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorDialog
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorStateHolder
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import dev.ipf.whitenoise.android.ui.conversation.media.selectablePhotoQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class PhotoEditorMessages(
    val animationNotEditable: String,
    val sourceNotEditable: String,
    val sourceUnavailable: String,
    val saveFailed: String,
    val budgetExceeded: String = saveFailed,
)

internal data class ActivePhotoEditor(
    val slot: PendingMediaSlot,
    val photo: DraftBackedPhoto,
    val previewBitmap: Bitmap,
    val stateHolder: PhotoEditorStateHolder,
    val origin: Rect? = null,
)

/** Owns the transient photo-draft workflow for one conversation without growing [ConversationScreen]. */
@Stable
// Draft commands and asynchronous fences share one conversation-scoped owner.
@Suppress("TooManyFunctions", "LargeClass")
internal class ConversationMediaDraftState(
    private val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    private val context: Context,
    private val scope: CoroutineScope,
    private val messages: PhotoEditorMessages,
    private val pendingCameraFiles: PendingCameraCaptureFiles? = null,
) {
    // Every inspection, preview and render names its pick's draft's outgoing domain per call.
    private val renderer = PhotoEditorRenderer()

    /** The outgoing domain of one pick's draft, by slot id or document URI, for previews that hold no controller. */
    fun pickedMediaDomain(pick: String?): MediaTrustDomain = controller.outgoingMediaTrustDomain(pick)

    private val stager =
        PhotoDraftStager(
            contentResolver = context.contentResolver,
            sources = appState.editorSourceStore,
            sessions = appState.editorSessionStore,
            renderer = renderer,
            drafts = appState.messageDraftRepository,
            outgoingDomain = controller::outgoingMediaTrustDomain,
            alternateAttachmentId = ::legacyImportedDocumentId,
        )
    private val committer = PhotoEditorCommitter(appState.editorSourceStore, renderer, appState.messageDraftRepository)
    private val attachmentReader =
        ConversationAttachmentReader(appState, context, domain = controller::outgoingMediaTrustDomain)
    private var currentSlots: List<PendingMediaSlot> = emptyList()
    private var currentDocumentUris: List<Uri> = emptyList()
    private var currentDocumentIds: Map<String, String> = emptyMap()
    private var currentAccountRef: String? = null

    @Volatile private var preservedOnExitIds: Set<String> = emptySet()

    fun preserveOnExit(attachmentIds: Collection<String>) {
        preservedOnExitIds = preservedOnExitIds + attachmentIds
    }

    private fun keepsNativeDraft(
        accountRef: String,
        attachmentId: String,
    ): Boolean =
        attachmentId in preservedOnExitIds ||
            attachmentId in appState.collectionOwnedDraftIds(accountRef, controller.group.groupIdHex)

    private var restoredDraftRevision: DraftRestorationVersion? = null
    private var inputsRevision = 0L
    private var editsRevision = 0L
    private val preparationMutex = Mutex()
    private val documentOwnerFence = DraftDocumentOwnerFence()
    private var documentRemovalFence = DraftDocumentRemovalFence()

    var backedPhotos by mutableStateOf<Map<String, DraftBackedPhoto>>(emptyMap())
        private set
    var preparedPhotos by mutableStateOf<Map<String, DraftPreparedPhoto>>(emptyMap())
        private set
    var preparedDocuments by mutableStateOf<Map<Uri, DraftPreparedPhoto>>(emptyMap())
        private set
    var preparingSlotIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var nonEditableDescriptions by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var activeEditor by mutableStateOf<ActivePhotoEditor?>(null)
        private set

    private class EditorRequest(
        val slotId: String,
        val origin: Rect?,
    )

    private var requestedEditor: EditorRequest? = null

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
        // A sent pick that left the composer releases its draft, and an empty composer ends the current one.
        controller.retainOutgoingPicks(slots.mapTo(HashSet()) { it.id } + documentUris.map(Uri::toString))
    }

    /** Stages picks on the process lifetime so navigation cannot cancel native-draft persistence. */
    fun prepareMissingAttachments() {
        appState.launchMutation {
            preparationMutex.withLock { prepareMissingAttachmentsNow() }
        }
    }

    /** Serializes draft insertion so native attachment order matches the composer shelf. */
    private suspend fun prepareMissingAttachmentsNow() {
        val owner = documentOwnerFence.current() ?: return
        val removalFence = documentRemovalFence
        val trackedSlotIds =
            backedPhotos.keys + preparedPhotos.keys + preparingSlotIds + nonEditableDescriptions.keys
        currentSlots.forEach { slot ->
            if (slot.id !in trackedSlotIds) preparePhoto(slot)
        }
        // Saved document grants may still work; restore their native ownership before staging.
        if (restoredDraftRevision == null) return
        currentDocumentUris.forEach { uri ->
            val documentId = documentAttachmentId(owner.accountRef, uri)
            if (
                uri !in preparedDocuments &&
                documentId !in preparingSlotIds &&
                removalFence.canPublish(uri.toString(), currentDocumentUris.map(Uri::toString))
            ) {
                prepareDocument(uri, documentId, owner, removalFence)
            }
        }
    }

    val isPreparing: Boolean
        get() = preparingSlotIds.isNotEmpty()

    fun openEditor(
        slot: PendingMediaSlot,
        origin: Rect? = null,
    ) {
        if (slot.id in nonEditableDescriptions) return
        requestedEditor = EditorRequest(slot.id, origin)
        if (slot.id !in preparingSlotIds) scope.launch { preparePhoto(slot) }
    }

    /** Starts a user quality edit and revokes any earlier send's ownership before replacing native bytes. */
    fun selectQuality(
        slot: PendingMediaSlot,
        requestedQuality: MediaQuality,
    ) {
        val photo = backedPhotos[slot.id]
        if (photo == null || slot.id in preparingSlotIds) return
        val quality = requestedQuality.selectablePhotoQuality()
        val currentlyStandard = photo.quality == MediaQuality.Low || photo.quality == MediaQuality.Standard
        val accountRef = currentAccountRef
        if (currentlyStandard == (quality == MediaQuality.Standard) || accountRef == null) return

        editsRevision += 1L
        preparingSlotIds += slot.id
        appState.launchMutation {
            try {
                val result =
                    committer.commitPhoto(
                        accountRef,
                        controller.group.groupIdHex,
                        photo,
                        DraftPhotoEdit(photo.recipe, quality),
                        controller.outgoingMediaTrustDomain(slot.id),
                    )
                if (result is PhotoEditorCommitResult.Success) {
                    val updated =
                        photo.copy(
                            attachment = result.attachment,
                            attachmentDigest = result.attachment.editorDigest(),
                            quality = quality,
                        )
                    if (currentSlots.any { it.id == slot.id }) {
                        backedPhotos += slot.id to updated
                    } else if (!keepsNativeDraft(accountRef, updated.attachment.id)) {
                        stager.remove(accountRef, controller.group.groupIdHex, updated)
                    }
                } else if (currentSlots.any { it.id == slot.id }) {
                    appState.presentText(AppText.Plain(messages.saveFailed), copyable = true)
                }
            } finally {
                preparingSlotIds -= slot.id
            }
        }
    }

    /** Revokes send ownership immediately, including removal before background preparation has completed. */
    fun releasePreparedPhoto(slotId: String) {
        clearRequestedEditor(slotId)
        activeEditor?.takeIf { it.slot.id == slotId }?.let(::dismissEditor)
        editsRevision += 1L
        val photo = backedPhotos[slotId]
        val prepared = preparedPhotos[slotId]
        if (photo == null && prepared == null) return

        backedPhotos -= slotId
        preparedPhotos -= slotId
        nonEditableDescriptions -= slotId
        val accountRef = currentAccountRef ?: return
        appState.launchMutation {
            if (photo != null) {
                stager.remove(accountRef, controller.group.groupIdHex, photo)
            } else if (prepared != null) {
                stager.removePrepared(accountRef, controller.group.groupIdHex, prepared)
            }
        }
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

    fun preparedQualities(): Map<String, PreparedPhotoQuality> = preparedPhotoQualities(backedPhotos, renderer)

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
    fun captureSendSettlement(): () -> Boolean {
        val revision = inputsRevision
        val account = currentAccountRef
        val edits = editsRevision
        return {
            val sameOwner =
                revision == inputsRevision && account == currentAccountRef && account == appState.activeAccountRef
            sameOwner && edits == editsRevision
        }
    }

    /** Removes a document only after an explicit shelf action, never because the screen was disposed. */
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
        val sharedRemoval =
            appState.draftAttachmentRemovalTombstones.begin(
                accountRef,
                groupId,
                attachmentId,
            )
        appState.launchMutation {
            preparationMutex.withLock {
                val removed =
                    document ?: appState.messageDraftRepository
                        .draft(accountRef, groupId)
                        .getOrNull()
                        ?.mediaAttachments
                        ?.firstOrNull { it.id == attachmentId }
                        ?.let { DraftPreparedPhoto(it, it.editorDigest()) }
                if (removed != null) stager.removePrepared(accountRef, groupId, removed)
                appState.draftAttachmentRemovalTombstones.complete(sharedRemoval)
                removalFence.completeRemoval(ownedRemoval.removal)
                val currentUris = currentDocumentUris.map(Uri::toString)
                if (
                    uri !in preparedDocuments &&
                    canPublishDocument(uriString, currentUris, owner, removalFence)
                ) {
                    prepareDocument(uri, documentAttachmentId(accountRef, uri), owner, removalFence)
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

    /** One guarded restoration pass over a fresh native read. */
    @Suppress("LongMethod", "ReturnCount") // One guarded pass reads, materializes and publishes one native snapshot.
    private suspend fun restorePass(canPublish: () -> Boolean): DraftRestorePass<RestoredConversationAttachments> =
        preparationMutex.withLock {
            val owner = documentOwnerFence.current() ?: return@withLock DraftRestorePass.Finished(null)
            appState.reconcileDraftSends(owner.accountRef, controller)
            val cleanupRevision = appState.nativeComposerCleanupRevision(owner.accountRef, controller.group.groupIdHex)
            val requested = DraftRestorationVersion(owner, cleanupRevision, inputsRevision)
            val restored = restoredDraftRevision
            if (restored?.owner == owner && restored.nativeRevision == requested.nativeRevision) {
                return@withLock DraftRestorePass.Finished(null)
            }
            val accountRef = owner.accountRef
            val read =
                readDraftForRestoration(appState.messageDraftRepository, accountRef, controller.group.groupIdHex)
                    .getOrElse { return@withLock DraftRestorePass.Finished(null) }
            val attachments = read.draft?.mediaAttachments.orEmpty()
            if (
                !documentOwnerFence.isCurrent(owner) ||
                appState.nativeComposerCleanupRevision(owner.accountRef, controller.group.groupIdHex) != cleanupRevision
            ) {
                return@withLock DraftRestorePass.Finished(null)
            }
            // Reconcile against picks/removals made while the native read was suspended.
            // A later change during materialization still invalidates the publication below.
            val version = requested.copy(inputsRevision = inputsRevision)
            val plan =
                planDraftRestoration(
                    restorationInputs(),
                    accountRef,
                    controller.group.groupIdHex,
                    attachments,
                    removedDraftAttachmentIds(accountRef),
                )
            val drafts = appState.messageDraftRepository
            val attempt = DraftRestoreAttempt(ContextDraftPresentation(context), drafts, accountRef, read)
            try {
                val matched = matchedStoredEntries(restorationInputs(), plan, read.fileBacked.keys)
                val materialized =
                    withContext(Dispatchers.IO) { attempt.materializeAll(plan.reconciliation.unmatched, matched) }
                if (
                    !restorationIsCurrent(
                        version,
                        documentOwnerFence,
                        appState.nativeComposerCleanupRevision(version.owner.accountRef, controller.group.groupIdHex),
                        inputsRevision,
                    )
                ) {
                    return@withLock DraftRestorePass.Finished(null)
                }
                // Check the screen snapshot before committing owner state or its restored version.
                // The caller applies the result on the main thread without another suspension.
                if (!canPublish()) return@withLock DraftRestorePass.Finished(null)
                // Not recorded as restored, so the pass runs again rather than dropping a file the draft still holds.
                if (attempt.interrupted) return@withLock DraftRestorePass.Interrupted
                restoredDraftRevision = version
                val projection =
                    projectDraftRestoration(
                        restorationInputs(),
                        plan,
                        materialized.added,
                        removedDraftAttachmentIds(accountRef),
                        messages.sourceUnavailable,
                        materialized.relinked,
                    )
                preparedPhotos = projection.inputs.preparedPhotos.withStoredSizes(read)
                preparedDocuments = projection.inputs.preparedDocuments.withStoredSizes(read)
                activeEditor?.takeIf { it.slot.id in plan.removedPhotos }?.let(::dismissEditor)
                backedPhotos = projection.inputs.backedPhotos
                nonEditableDescriptions = projection.inputs.descriptions
                attempt.adopt()
                DraftRestorePass.Finished(projection.shelf())
            } finally {
                // A restore cancelled or abandoned before the composer took its files leaves none behind.
                attempt.releaseUnadopted()
            }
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
    private fun documentAttachmentId(
        accountRef: String,
        uri: Uri,
    ): String =
        currentDocumentIds[uri.toString()]
            ?: stagedDocumentAttachmentId(accountRef, controller.group.groupIdHex, uri.toString())

    /** Releases presentation resources without deleting the native attachment draft. */
    fun dispose() {
        requestedEditor = null
        dismissEditor()
        releaseDraftPresentationFiles(context, currentSlots.isEmpty() && currentDocumentUris.isEmpty())
        controller.clearRetainedUploads()
    }

    /** Stages one shelf photo or video into the native draft unless it is already there. */
    @Suppress("LongMethod", "ReturnCount") // One slot-scoped coroutine owns stale-result and editor-open races.
    private suspend fun preparePhoto(slot: PendingMediaSlot) {
        val slotId = slot.id
        if (slotId in preparingSlotIds || slotId in nonEditableDescriptions) return
        if (preparedPhotos[slotId]?.attachment?.hasInlineBody() == false) return clearRequestedEditor(slotId)
        val accountRef = currentAccountRef ?: return
        preparingSlotIds += slotId
        try {
            val existing = backedPhotos[slotId]
            if (existing == null) {
                val mime = withContext(Dispatchers.IO) { safeGetType(context.contentResolver, slot.uri) }
                if (mime.startsWith("video/", ignoreCase = true)) {
                    stageVisualAttachment(slot, accountRef)
                    clearRequestedEditor(slotId)
                    return
                }
            }
            val staged =
                existing?.let { PhotoDraftStageResult.Success(it) }
                    ?: stager.stage(
                        uri = slot.uri,
                        attachmentSlotId = slotId,
                        accountRef = accountRef,
                        groupIdHex = controller.group.groupIdHex,
                        quality = appState.mediaQuality,
                        legacyOccurrenceIndex = legacyOccurrenceIndex(currentSlots, slot),
                    )
            handleStageResult(slot, accountRef, staged)
        } finally {
            preparingSlotIds -= slotId
        }
    }

    private suspend fun handleStageResult(
        slot: PendingMediaSlot,
        accountRef: String,
        result: PhotoDraftStageResult,
    ) {
        when (result) {
            is PhotoDraftStageResult.Success -> handleStagedPhoto(slot, accountRef, result.photo)
            is PhotoDraftStageResult.NotEditable -> {
                markNotEditable(slot.id, result)
                stageVisualAttachment(slot, accountRef)
            }
            is PhotoDraftStageResult.PreparedOnly -> {
                markPreparedOnly(slot.id, result.photo)
                pendingCameraFiles?.releasePersisted(slot.uri)
            }
            PhotoDraftStageResult.DraftUnavailable,
            PhotoDraftStageResult.SourceUnavailable,
            -> {
                stageVisualAttachment(slot, accountRef)
                showUnavailableIfRequested(slot.id)
            }
        }
    }

    /** Persists video and non-editable image bytes using the send-time media pipeline. */
    private suspend fun stageVisualAttachment(
        slot: PendingMediaSlot,
        accountRef: String,
    ) {
        val pending = attachmentReader.readVisualDraft(slot.uri, slot.id, toFile = true) ?: return
        val prepared =
            stageVisualDraft(
                appState.messageDraftRepository,
                controller.group.groupIdHex,
                accountRef,
                slot,
                pending,
            ) ?: return
        pendingCameraFiles?.releasePersisted(slot.uri)
        if (currentSlots.any { it.id == slot.id }) {
            preparedPhotos += slot.id to prepared
        } else if (!keepsNativeDraft(accountRef, prepared.attachment.id)) {
            stager.removePrepared(accountRef, controller.group.groupIdHex, prepared)
        }
    }

    /** Persists one document before its picker grant can be revoked. */
    @Suppress("ReturnCount") // Missing owner, unreadable picker data, and draft failure are distinct no-op exits.
    private suspend fun prepareDocument(
        uri: Uri,
        attachmentId: String,
        owner: DraftDocumentOwner,
        removalFence: DraftDocumentRemovalFence,
    ) {
        if (!documentOwnerFence.isCurrent(owner) || removalFence !== documentRemovalFence) return
        val accountRef = owner.accountRef
        preparingSlotIds += attachmentId
        try {
            val pending = attachmentReader.readDocumentDraft(uri, toFile = true) ?: return
            val prepared =
                stageGenericAttachment(
                    appState.messageDraftRepository,
                    controller.group.groupIdHex,
                    accountRef,
                    attachmentId,
                    pending,
                ) ?: return
            val currentUris = currentDocumentUris.map(Uri::toString)
            val stillSelected = documentAttachmentId(accountRef, uri) == attachmentId
            if (stillSelected && canPublishDocument(uri.toString(), currentUris, owner, removalFence)) {
                preparedDocuments += uri to prepared
            } else if (!keepsNativeDraft(accountRef, prepared.attachment.id)) {
                stager.removePrepared(accountRef, controller.group.groupIdHex, prepared)
            }
        } finally {
            preparingSlotIds -= attachmentId
        }
    }

    /** Rejects results from an old account lifetime or its detached removal fence. */
    private fun canPublishDocument(
        uri: String,
        currentUris: List<String>,
        owner: DraftDocumentOwner,
        removalFence: DraftDocumentRemovalFence,
    ): Boolean =
        documentOwnerFence.isCurrent(owner) &&
            removalFence === documentRemovalFence &&
            removalFence.canPublish(uri, currentUris)

    /** Adds generic video/document bytes idempotently and recovers the authoritative duplicate. */
    private suspend fun handleStagedPhoto(
        slot: PendingMediaSlot,
        accountRef: String,
        photo: DraftBackedPhoto,
    ) {
        pendingCameraFiles?.releasePersisted(slot.uri)
        if (!ownsSlot(slot.id, accountRef)) {
            if (!keepsNativeDraft(accountRef, photo.attachment.id)) {
                stager.remove(accountRef, controller.group.groupIdHex, photo)
            }
            clearRequestedEditor(slot.id)
            return
        }
        preparedPhotos -= slot.id
        nonEditableDescriptions -= slot.id
        backedPhotos += slot.id to photo
        val request = requestedEditor?.takeIf { it.slotId == slot.id } ?: return
        val sourceBytes = withContext(Dispatchers.IO) { appState.editorSourceStore.bytes(photo.sourceLeaseId) }
        val preview = sourceBytes?.let { renderer.decodePreview(it, controller.outgoingMediaTrustDomain(slot.id)) }
        if (!currentCoroutineContext().isActive ||
            requestedEditor !== request ||
            !ownsSlot(slot.id, accountRef)
        ) {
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

    private fun markNotEditable(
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

    private fun markPreparedOnly(
        slotId: String,
        photo: DraftPreparedPhoto,
    ) {
        preparedPhotos += slotId to photo
        nonEditableDescriptions += slotId to messages.sourceUnavailable
        showUnavailableIfRequested(slotId)
    }

    private fun showUnavailableIfRequested(slotId: String) {
        if (requestedEditor?.slotId != slotId) return
        requestedEditor = null
        appState.presentText(AppText.Plain(messages.sourceUnavailable), copyable = true)
    }

    private fun clearRequestedEditor(slotId: String) {
        if (requestedEditor?.slotId == slotId) requestedEditor = null
    }

    fun dismissEditor(editor: ActivePhotoEditor) {
        if (activeEditor !== editor) return
        editor.previewBitmap.recycle()
        activeEditor = null
    }
}

/** Retains the staged shelf and its native identities for this conversation. */
@Composable
internal fun rememberConversationMediaDraftState(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chatId: String,
    mediaSlots: List<PendingMediaSlot>,
    documentShelf: DraftDocumentShelf,
): ConversationMediaDraftState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingCameraFiles = LocalPendingCameraCaptureFiles.current
    val messages =
        PhotoEditorMessages(
            animationNotEditable = stringResource(R.string.photo_editor_not_editable_animation),
            sourceNotEditable = stringResource(R.string.photo_editor_not_editable_source),
            sourceUnavailable = stringResource(R.string.photo_editor_source_unavailable),
            saveFailed = stringResource(R.string.photo_editor_save_failed),
            budgetExceeded = stringResource(R.string.photo_editor_budget_exceeded),
        )
    val state =
        remember(
            appState,
            controller,
            chatId,
            controller.boundAccountRef,
            context,
            scope,
            messages,
            pendingCameraFiles,
        ) {
            ConversationMediaDraftState(appState, controller, context, scope, messages, pendingCameraFiles)
        }
    SideEffect { state.updateInputs(mediaSlots, documentShelf.uris, controller.boundAccountRef, documentShelf.ids) }
    LaunchedEffect(state, mediaSlots, documentShelf, controller.boundAccountRef) { state.prepareMissingAttachments() }
    DisposableEffect(state, chatId) { onDispose(state::dispose) }
    return state
}

/** Retains one caption acceptance generation across preview recompositions and staged-media edits. */
@Composable
@Suppress("LongMethod") // Preview callbacks intentionally share one snapshot of the staged attachment list.
internal fun ConversationMediaDraftContent(
    state: ConversationMediaDraftState,
    chatId: String,
    mediaSlots: List<PendingMediaSlot>,
    documentUris: List<Uri>,
    onMediaSlotsChange: (List<PendingMediaSlot>) -> Unit,
    onDocumentUrisChange: (List<Uri>) -> Unit,
    mediaSender: ConversationMediaSender,
    chatTitle: String,
    composerText: () -> ComposerAcceptanceToken,
    onCaptionAccepted: (seededCaption: ComposerAcceptanceToken) -> Unit,
    onAddPhotos: () -> Unit,
    onAddDocuments: () -> Unit,
    onAfterSend: () -> Unit,
    previewIndex: Int? = 0,
    onClosePreview: (() -> Unit)? = null,
) {
    val previewStateHolder = rememberSaveableStateHolder()
    val previewKey =
        rememberSaveable(previewIndex) {
            java.util.UUID
                .randomUUID()
                .toString()
        }
    DisposableEffect(previewKey, onClosePreview != null) {
        onDispose {
            if (onClosePreview != null) previewStateHolder.removeState(previewKey)
        }
    }
    val hasStagedAttachments = mediaSlots.isNotEmpty() || documentUris.isNotEmpty()
    if (previewIndex != null && hasStagedAttachments) {
        // Preserve the caption's acceptance generation for the lifetime of this
        // preview; recomposition must not rebind its eventual callback to newer text.
        val seededCaption = remember(state, chatId) { composerText() }
        val preparedPreviews =
            remember(state.backedPhotos, state.preparedPhotos) {
                state.preparedPreviews()
            }
        val preparedQualities =
            remember(state.backedPhotos) {
                state.preparedQualities()
            }
        previewStateHolder.SaveableStateProvider(if (onClosePreview == null) chatId else previewKey) {
            androidx.compose.runtime.CompositionLocalProvider(
                dev.ipf.whitenoise.android.ui.conversation.media.LocalPickMediaDomains provides
                    state::pickedMediaDomain,
            ) {
                MediaPreviewScreen(
                    interactive = state.activeEditor == null,
                    mediaSlots = mediaSlots,
                    documentUris = documentUris,
                    chatTitle = chatTitle,
                    initialCaption = seededCaption.text,
                    previewOnly = onClosePreview != null,
                    initialIndex = previewIndex,
                    onDismiss = {
                        if (onClosePreview != null) {
                            onClosePreview()
                        } else {
                            (state.backedPhotos.keys + state.preparedPhotos.keys).forEach(state::releasePreparedPhoto)
                            documentUris.forEach(state::releasePreparedDocument)
                            onMediaSlotsChange(emptyList())
                            onDocumentUrisChange(emptyList())
                        }
                    },
                    onSend = { caption, onResult ->
                        val canSettle = state.captureSendSettlement()
                        mediaSender.sendStagedAttachments(
                            mediaSlots,
                            documentUris,
                            caption,
                            preparedImageAttachments = state.preparedAttachments(),
                            preparedDocumentAttachments = state.preparedDocumentAttachments(),
                            onSettled = {
                                if (canSettle()) {
                                    state.forgetAcceptedAttachments(
                                        mediaSlots.mapTo(linkedSetOf()) { it.id },
                                        documentUris.toSet(),
                                    )
                                    onMediaSlotsChange(emptyList())
                                    onDocumentUrisChange(emptyList())
                                    onCaptionAccepted(seededCaption)
                                }
                            },
                            onAccepted = { onResult(true) },
                            onRejected = { onResult(false) },
                            onAfterSend = onAfterSend,
                        )
                    },
                    onRemoveAt = { index ->
                        mediaSlots.getOrNull(index)?.id?.let(state::releasePreparedPhoto)
                        onMediaSlotsChange(mediaSlots.filterIndexed { itemIndex, _ -> itemIndex != index })
                    },
                    onRemoveDocumentAt = { index ->
                        onDocumentUrisChange(
                            removeStagedDocumentAt(documentUris, index, state::releasePreparedDocument),
                        )
                    },
                    onAddPhotos = onAddPhotos,
                    onAddDocuments = onAddDocuments,
                    onEditMediaAt = {
                        index,
                        origin,
                        ->
                        mediaSlots.getOrNull(index)?.let { state.openEditor(it, origin) }
                    },
                    onSelectMediaQuality = { slotId, quality ->
                        mediaSlots.firstOrNull { it.id == slotId }?.let { state.selectQuality(it, quality) }
                    },
                    preparedPhotoPreviews = preparedPreviews,
                    preparedPhotoQualities = preparedQualities,
                    preparingPhotoSlotIds = state.preparingSlotIds,
                    nonEditableMediaSlotIds = state.nonEditableDescriptions.keys,
                    nonEditableMediaDescriptions = state.nonEditableDescriptions,
                    onCollectionChange = { order ->
                        val keptIds = order.media.mapTo(mutableSetOf()) { it.id }
                        mediaSlots.filterNot { it.id in keptIds }.forEach { state.releasePreparedPhoto(it.id) }
                        documentUris.filterNot { it in order.documents }.forEach(state::releasePreparedDocument)
                        onMediaSlotsChange(order.media)
                        onDocumentUrisChange(order.documents)
                    },
                )
            }
        }
    }

    state.activeEditor?.let { editor ->
        PhotoEditorDialog(
            previewBitmap = editor.previewBitmap,
            sourceInfo = editor.photo.sourceInfo,
            stateHolder = editor.stateHolder,
            onCancel = { state.dismissEditor(editor) },
            origin = editor.origin,
            ownerKey = editor,
            onSave = { recipe, quality, onSaved -> state.saveEditor(editor, recipe, quality, onSaved) },
        )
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

private data class DraftPhotoEdit(
    val recipe: PhotoEditRecipe,
    val quality: MediaQuality,
)

/** Commits [edit] to the native draft, guarded by the backed photo's expected digest, rendering in [domain]. */
private suspend fun PhotoEditorCommitter.commitPhoto(
    accountRef: String,
    groupIdHex: String,
    photo: DraftBackedPhoto,
    edit: DraftPhotoEdit,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
): PhotoEditorCommitResult =
    commit(
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        currentAttachment = photo.attachment,
        expectedDigest = photo.attachmentDigest,
        sourceLeaseId = photo.sourceLeaseId,
        recipe = edit.recipe,
        quality = edit.quality,
        domain = domain,
    )
