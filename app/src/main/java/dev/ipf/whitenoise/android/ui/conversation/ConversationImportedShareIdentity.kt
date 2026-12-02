package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.appendPendingMediaSlots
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
    /** Deterministic slot and native attachment ID for one imported private-share media URI. */
    fun mediaSlot(uri: Uri): PendingMediaSlot =
        if (accountRef == null) {
            newPendingMediaSlot(uri)
        } else {
            PendingMediaSlot(stagedPhotoAttachmentId(accountRef, groupIdHex, "imported:$uri"), uri)
        }

    /** Native attachment ID for one imported private-share document URI, or null without an account. */
    fun documentAttachmentId(uri: Uri): String? =
        accountRef?.let { account ->
            documentDraftIds[uri.toString()] ?: stagedDocumentAttachmentId(account, groupIdHex, uri.toString())
        }

    /** Appends inbound shared media URIs without duplicating slots already present by URI or deterministic ID. */
    fun appendMediaSlots(
        current: List<PendingMediaSlot>,
        uris: List<Uri>,
        maxItems: Int,
    ): List<PendingMediaSlot> {
        val existingIds = current.mapTo(HashSet(), PendingMediaSlot::id)
        val existingUris = current.mapTo(HashSet(), PendingMediaSlot::uri)
        val newUris = uris.filterNot { uri -> uri in existingUris || mediaSlot(uri).id in existingIds }
        return appendPendingMediaSlots(current, newUris, maxItems, ::mediaSlot)
    }

    /** Native draft attachment IDs staged for [exiting] imported media and documents. */
    fun attachmentIds(exiting: RestoredConversationAttachments): List<String> {
        val owner = accountRef ?: return emptyList()
        val mediaIds = exiting.mediaSlots.map { stagedPhotoAttachmentId(owner, groupIdHex, it.id) }
        val documentIds = exiting.documentUris.mapNotNull(::documentAttachmentId)
        return (mediaIds + documentIds).distinct()
    }
}

/** Releases private-share leases and any native draft copies staged for exiting imported attachments. */
internal fun WhiteNoiseAppState.releaseExitingImportedShares(
    importedShareFiles: PrivateShareFiles,
    importedShareAccount: String,
    identity: ImportedShareIdentity,
    exiting: RestoredConversationAttachments,
) {
    val exitingUris = exiting.mediaSlots.map(PendingMediaSlot::uri) + exiting.documentUris
    if (exitingUris.isEmpty()) return
    val accountRef = identity.accountRef
    val exitingAttachmentIds = identity.attachmentIds(exiting)
    val tombstones =
        if (accountRef == null) {
            emptyList()
        } else {
            exitingAttachmentIds.map { id ->
                draftAttachmentRemovalTombstones.begin(accountRef, identity.groupIdHex, id)
            }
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
            for (attachmentId in exitingAttachmentIds) {
                val owner = accountRef ?: break
                val result = messageDraftRepository.removeAttachment(owner, identity.groupIdHex, attachmentId)
                val lease = (result as? MessageDraftMutationResult.Success)?.previousEditorSession?.sourceLeaseId
                if (lease != null) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { editorSourceStore.release(lease) }
                    }
                }
            }
        } finally {
            tombstones.forEach(draftAttachmentRemovalTombstones::complete)
        }
    }
}
