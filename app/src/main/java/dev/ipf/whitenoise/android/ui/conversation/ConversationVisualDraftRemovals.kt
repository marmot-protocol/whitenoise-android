package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftBackedPhoto
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.state.DraftAttachmentRemovalKey
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.isLegacyRestore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Tracks explicit visual removals on Main, including the app-scoped cleanup after the screen closes. */
internal class ConversationVisualDraftRemovals(
    private val appState: WhiteNoiseAppState,
    private val groupIdHex: String,
    private val stager: PhotoDraftStager,
    private val preparationMutex: Mutex,
) {
    private val tombstones = appState.draftAttachmentRemovalTombstones
    private val pending = mutableMapOf<Pair<String, String>, Removal>()

    fun isRemoving(
        accountRef: String,
        slot: PendingMediaSlot,
    ): Boolean {
        if ((accountRef to slot.id) in pending) return true
        val removedIds = tombstones.attachmentIds(accountRef, groupIdHex)
        return removedIds.isNotEmpty() &&
            visualDraftAttachmentIds(accountRef, groupIdHex, slot).any(removedIds::contains)
    }

    fun remove(
        accountRef: String,
        slot: PendingMediaSlot,
        backed: DraftBackedPhoto?,
        prepared: DraftPreparedPhoto?,
        isPreparing: Boolean,
    ) {
        val key = accountRef to slot.id
        if (key in pending) return
        val attachmentId = backed?.attachment?.id ?: prepared?.attachment?.id
        val removal = Removal(attachmentId, backed?.sourceLeaseId)
        pending[key] = removal
        // A legacy picker occurrence can resolve to a native ID outside its own stable identities.
        val candidates = visualDraftAttachmentIds(accountRef, groupIdHex, slot) + setOfNotNull(attachmentId)
        candidates.forEach { fence(accountRef, removal, it) }
        refresh(accountRef)
        val runtime = appState.runtimeGeneration
        appState.launchMutation {
            try {
                // Only an unresolved ID or an in-flight write for this slot needs the preparation handoff.
                val result =
                    if (attachmentId != null && !isPreparing) {
                        deleteById(accountRef, attachmentId, removal)
                    } else {
                        preparationMutex.withLock { delete(accountRef, slot, removal) }
                    }
                val failed =
                    result !is MessageDraftMutationResult.Success &&
                        result != MessageDraftMutationResult.MissingAttachment
                if (failed && runtime == appState.runtimeGeneration && accountRef == appState.activeAccountRef) {
                    appState.presentConversationTransient(
                        accountRef,
                        groupIdHex,
                        R.string.toast_draft_save_failed,
                        kind = TransientNoticeKind.Information,
                    )
                }
            } finally {
                pending.remove(key)
                removal.tickets.values.forEach(tombstones::complete)
                refresh(accountRef)
            }
        }
    }

    /** Consumes the preparation result and transfers a proven native ID to its pending removal. */
    fun acceptPrepared(
        accountRef: String,
        slotId: String,
        attachmentId: String,
        restoredFromNative: Boolean,
        leaseId: String? = null,
    ): Boolean {
        val removal = pending[accountRef to slotId] ?: return false
        // A legacy stager can infer ownership from deduplicated content. Its inferred ID is insufficient to delete.
        if (!restoredFromNative || attachmentId in removal.tickets) {
            removal.attachmentId = attachmentId
            removal.leaseId = leaseId
            if (fence(accountRef, removal, attachmentId)) refresh(accountRef)
        }
        return true
    }

    private fun fence(
        accountRef: String,
        removal: Removal,
        attachmentId: String,
    ): Boolean {
        if (attachmentId in removal.tickets) return false
        removal.tickets[attachmentId] = tombstones.begin(accountRef, groupIdHex, attachmentId)
        return true
    }

    private suspend fun delete(
        accountRef: String,
        slot: PendingMediaSlot,
        removal: Removal,
    ): MessageDraftMutationResult =
        removal.attachmentId?.let { deleteById(accountRef, it, removal) }
            ?: deleteUnprepared(accountRef, slot, removal)

    private suspend fun deleteUnprepared(
        accountRef: String,
        slot: PendingMediaSlot,
        removal: Removal,
    ): MessageDraftMutationResult {
        val attachments =
            appState.messageDraftRepository
                .draftWithBodiesOf(accountRef, groupIdHex, attachmentIds = emptySet())
                .getOrElse { return MessageDraftMutationResult.Failure(it) }
                ?.mediaAttachments
                .orEmpty()
        val attachment = attachments.firstOrNull { it.id in removal.tickets }
        val unresolvedLegacy =
            slot.isLegacyRestore() && attachments.any { it.isComposerVisual() && !it.isComposerDocument() }
        return when {
            attachment != null -> deleteById(accountRef, attachment.id, removal)
            unresolvedLegacy ->
                MessageDraftMutationResult.Failure(IllegalStateException("Legacy attachment ID unavailable"))
            else -> MessageDraftMutationResult.MissingAttachment
        }
    }

    private suspend fun deleteById(
        accountRef: String,
        id: String,
        removal: Removal,
    ): MessageDraftMutationResult =
        // The occurrence owns this ID even if an accepted editor write updated its bytes before removal.
        stager.removeAttachment(accountRef, groupIdHex, id, fallbackLeaseId = removal.leaseId)

    private fun refresh(accountRef: String) {
        appState.retainedConversationStates.recordNativeComposerCleanup(accountRef, groupIdHex)
    }

    private class Removal(
        var attachmentId: String?,
        var leaseId: String?,
        val tickets: MutableMap<String, DraftAttachmentRemovalKey> = mutableMapOf(),
    )
}
