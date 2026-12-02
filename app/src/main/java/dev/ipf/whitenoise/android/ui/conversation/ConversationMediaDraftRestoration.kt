package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot

/** Reconciles persisted attachments against the current composer shelf after the restore suspends. */
internal suspend fun ConversationMediaDraftState.restoreComposerAttachments(
    controller: ConversationController,
    pendingMediaSlotsState: MutableState<List<PendingMediaSlot>>,
    pendingDocumentUrisState: MutableState<List<Uri>>,
    documentDraftIdsState: MutableState<Map<String, String>>,
    importedShareFiles: PrivateShareFiles,
) {
    var pendingMediaSlots by pendingMediaSlotsState
    var pendingDocumentUris by pendingDocumentUrisState
    var documentDraftIds by documentDraftIdsState
    val capturedSlots = pendingMediaSlots
    val capturedDocuments = pendingDocumentUris
    val capturedIds = documentDraftIds
    val capturedAccount = controller.boundAccountRef
    updateInputs(capturedSlots, capturedDocuments, capturedAccount, capturedIds)
    val restored =
        restorePersistedAttachments {
            pendingMediaSlots == capturedSlots &&
                pendingDocumentUris == capturedDocuments &&
                documentDraftIds == capturedIds &&
                controller.boundAccountRef == capturedAccount
        } ?: return
    val merged =
        mergeReconciledComposerAttachments(
            pendingMediaSlots,
            pendingDocumentUris,
            restored,
            importedShareFiles::owns,
        )
    pendingMediaSlots = merged.mediaSlots
    pendingDocumentUris = merged.documentUris
    documentDraftIds = savedDocumentIds(merged.documentUris)
    updateInputs(merged.mediaSlots, merged.documentUris, capturedAccount, documentDraftIds)
    prepareMissingAttachments()
}
