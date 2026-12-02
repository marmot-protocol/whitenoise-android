package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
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
    val legacyMediaIds: Map<Uri, String> = emptyMap(),
) {
    /** Stable native attachment ID for one imported media URI, or null without a bound account or legacy match. */
    fun mediaSlotId(uri: Uri): String? =
        legacyMediaIds[uri] ?: accountRef?.let { stagedPhotoAttachmentId(it, groupIdHex, "imported:$uri") }

    /** Deterministic slot for one imported private-share media URI, falling back to a fresh UUID without an account. */
    fun mediaSlot(uri: Uri): PendingMediaSlot =
        mediaSlotId(uri)?.let { PendingMediaSlot(it, uri) } ?: newPendingMediaSlot(uri)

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
    ): List<PendingMediaSlot> = appendUniqueImportedMediaSlots(current, uris, maxItems, this)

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
    val (exitingAttachmentIds, tombstones) =
        if (accountRef == null) {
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
            if (accountRef != null) {
                removeExitingNativeAttachments(accountRef, identity.groupIdHex, exitingAttachmentIds)
            }
        } finally {
            tombstones.forEach(draftAttachmentRemovalTombstones::complete)
        }
    }
}

private suspend fun WhiteNoiseAppState.removeExitingNativeAttachments(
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
