package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.holdsDictationFor
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.ShareStreamStaging
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.hasActiveRetainedReplyDraft
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.newPendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Conversation identity linking imported private-share URIs to their native draft attachments. */
internal data class ImportedShareIdentity(
    val accountRef: String?,
    val groupIdHex: String,
    val documentDraftIds: Map<String, String> = emptyMap(),
) {
    /** Stable native attachment ID for one imported media URI, or null without a bound account. */
    fun mediaSlotId(uri: Uri): String? = accountRef?.let { stagedPhotoAttachmentId(it, groupIdHex, "imported:$uri") }

    /** Deterministic slot for one imported private-share media URI, falling back to a fresh UUID without an account. */
    fun mediaSlot(uri: Uri): PendingMediaSlot {
        val id = mediaSlotId(uri)
        return if (id != null) PendingMediaSlot(id, uri) else newPendingMediaSlot(uri)
    }

    /** Native attachment ID for one imported private-share document URI, or null without an account. */
    fun documentAttachmentId(uri: Uri): String? =
        accountRef?.let { account ->
            documentDraftIds[uri.toString()] ?: stagedDocumentAttachmentId(account, groupIdHex, uri.toString())
        }

    /** Native draft attachment IDs staged for [exiting] imported media and documents. */
    fun attachmentIds(exiting: RestoredConversationAttachments): List<String> {
        val owner = accountRef ?: return emptyList()
        val mediaIds =
            exiting.mediaSlots.flatMap { slot ->
                listOfNotNull(stagedPhotoAttachmentId(owner, groupIdHex, slot.id), documentAttachmentId(slot.uri))
            }
        val documentIds =
            exiting.documentUris.flatMap { uri ->
                listOfNotNull(documentAttachmentId(uri), mediaSlotId(uri))
            }
        return (mediaIds + documentIds).distinct()
    }
}

/** Mutable composer shelf states owned by [ConversationScreen] for imported-share restore, intake, and exit. */
internal class ImportedShareComposerShelf(
    val mediaSlots: MutableState<List<PendingMediaSlot>>,
    val documentUris: MutableState<List<Uri>>,
    val documentDraftIds: MutableState<Map<String, String>>,
    val accountRef: String?,
    val groupIdHex: String,
) {
    /**
     * Releases owned private-share items from the shelf, updates [mediaDraftState], and cleans leases and drafts.
     * [keepsPdfMetadata] names the PDFs the person set to keep their metadata, a choice only this composer holds.
     */
    fun exit(
        appState: WhiteNoiseAppState,
        importedShareFiles: PrivateShareFiles,
        importedShareAccount: String,
        mediaDraftState: ConversationMediaDraftState?,
        sendInFlight: Boolean = false,
        keepsPdfMetadata: (Uri) -> Boolean = { false },
    ) {
        val shareIdentity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value)
        val (exitingMedia, keptMedia) = mediaSlots.value.partition { importedShareFiles.owns(it.uri) }
        val (exitingDocs, keptDocs) = documentUris.value.partition(importedShareFiles::owns)
        val keptDocIds = documentDraftIds.value.filterKeys { key -> exitingDocs.none { it.toString() == key } }
        mediaSlots.value = keptMedia
        documentUris.value = keptDocs
        documentDraftIds.value = keptDocIds
        val exiting = RestoredConversationAttachments(exitingMedia, exitingDocs)
        val kept = accountRef != null && appState.shouldPreserveNativeDraftOnExit(accountRef, groupIdHex, sendInFlight)
        if (kept) mediaDraftState?.preserveOnExit(shareIdentity.attachmentIds(exiting))
        val keptIn = mediaDraftState?.takeIf { kept }
        appState.noteSharesLeavingShelf(accountRef, groupIdHex, exiting, keptIn, keepsPdfMetadata)
        mediaDraftState?.updateInputs(keptMedia, keptDocs, accountRef, keptDocIds)
        appState.releaseExitingImportedShares(
            importedShareFiles,
            importedShareAccount,
            shareIdentity,
            exiting,
            sendInFlight,
        )
    }

    /** Reconciles [staging] against live shelf state, preserving imported ownership in both restore orders. */
    fun restore(
        staging: ShareStreamStaging,
        importedShareFiles: PrivateShareFiles,
    ) {
        val identity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value)
        val recovered =
            restoreImportedComposerAttachments(
                mediaSlots.value,
                documentUris.value,
                staging,
                importedShareFiles::owns,
                identity,
            )
        val keptDocumentKeys = recovered.documentUris.mapTo(HashSet(), Uri::toString)
        mediaSlots.value = recovered.mediaSlots
        documentUris.value = recovered.documentUris
        documentDraftIds.value = documentDraftIds.value.filterKeys { it in keptDocumentKeys }
    }

    /** Appends newly consumed inbound share streams without duplicating already-restored slots. */
    fun appendInbound(
        staged: ShareStreamStaging,
        maxItems: Int,
    ) {
        if (staged.mediaUris.isNotEmpty()) {
            val identity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value)
            mediaSlots.value = appendUniqueImportedMediaSlots(mediaSlots.value, staged.mediaUris, maxItems, identity)
        }
        if (staged.documentUris.isNotEmpty()) {
            documentUris.value = (documentUris.value + staged.documentUris).distinct()
        }
    }
}

/** Releases private-share leases and any native draft copies staged for exiting imported attachments. */
internal fun WhiteNoiseAppState.releaseExitingImportedShares(
    importedShareFiles: PrivateShareFiles,
    importedShareAccount: String,
    identity: ImportedShareIdentity,
    exiting: RestoredConversationAttachments,
    sendInFlight: Boolean = false,
) {
    val exitingUris = exiting.mediaSlots.map(PendingMediaSlot::uri) + exiting.documentUris
    if (exitingUris.isEmpty()) return
    val accountRef = identity.accountRef
    val (exitingAttachmentIds, tombstones) =
        if (accountRef == null || shouldPreserveNativeDraftOnExit(accountRef, identity.groupIdHex, sendInFlight)) {
            emptyList<String>() to emptyList()
        } else {
            val ownedIds = collectionOwnedDraftIds(accountRef, identity.groupIdHex)
            val ids = identity.attachmentIds(exiting).filterNot { it in ownedIds }
            ids to ids.map { id -> draftAttachmentRemovalTombstones.begin(accountRef, identity.groupIdHex, id) }
        }
    launchMutation {
        try {
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    importedShareFiles.leases.changeShelf(
                        importedShareAccount,
                        identity.groupIdHex,
                        exitingUris,
                        emptyList(),
                    )
                }
            }.onFailure { present(R.string.share_import_storage) }
            if (accountRef != null && exitingAttachmentIds.isNotEmpty()) {
                removeNativeAttachments(accountRef, identity.groupIdHex, exitingAttachmentIds)
            }
        } finally {
            tombstones.forEach(draftAttachmentRemovalTombstones::complete)
        }
    }
}

private fun WhiteNoiseAppState.shouldPreserveNativeDraftOnExit(
    accountRef: String,
    groupIdHex: String,
    sendInFlight: Boolean,
): Boolean =
    sendInFlight ||
        attachmentCollections.admissions.hasPending(accountRef, groupIdHex) ||
        hasActiveRetainedReplyDraft(accountRef, groupIdHex) ||
        // A dictation of this chat, running or queued, may still send or return its words, which belong with these
        // attachments (#6524).
        initializedConversationDictation()?.holdsDictationFor(accountRef, groupIdHex) == true

/** Removes the draft rows [attachmentIds] and frees the encrypted originals the photo editor kept for them. */
internal suspend fun WhiteNoiseAppState.removeNativeAttachments(
    accountRef: String,
    groupIdHex: String,
    attachmentIds: List<String>,
) {
    for (attachmentId in attachmentIds) {
        val result = messageDraftRepository.removeAttachment(accountRef, groupIdHex, attachmentId)
        val lease = (result as? MessageDraftMutationResult.Success)?.previousEditorSession?.sourceLeaseId
        if (lease != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { editorSourceStore.release(lease) }
            }
        }
    }
}
