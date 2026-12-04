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
                val result = preparationMutex.withLock { delete(accountRef, removal) }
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

    /** Transfers the actual native ID to the pending removal before preparation releases its lock. */
    fun acceptPrepared(
        accountRef: String,
        slotId: String,
        attachmentId: String,
        leaseId: String? = null,
    ): Boolean {
        val removal = pending[accountRef to slotId] ?: return false
        removal.attachmentId = attachmentId
        removal.leaseId = leaseId
        if (fence(accountRef, removal, attachmentId)) refresh(accountRef)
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
        removal: Removal,
    ): MessageDraftMutationResult {
        val id =
            removal.attachmentId ?: appState.messageDraftRepository
                .draft(accountRef, groupIdHex)
                .getOrElse { return MessageDraftMutationResult.Failure(it) }
                ?.mediaAttachments
                ?.firstOrNull { it.id in removal.tickets }
                ?.id
        // The occurrence owns this ID even if an accepted editor write updated its bytes before removal.
        return if (id == null) {
            MessageDraftMutationResult.MissingAttachment
        } else {
            stager.removeAttachment(accountRef, groupIdHex, id, fallbackLeaseId = removal.leaseId)
        }
    }

    private fun refresh(accountRef: String) {
        appState.retainedConversationStates.recordNativeComposerCleanup(accountRef, groupIdHex)
    }

    private class Removal(
        var attachmentId: String?,
        var leaseId: String?,
        val tickets: MutableMap<String, DraftAttachmentRemovalKey> = mutableMapOf(),
    )
}
