package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.rememberingNativeDraftBody
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import dev.ipf.whitenoise.android.ui.conversation.media.dropUnconfirmedPdfMetadata

/**
 * Copies a native-draft document that no longer fits the in-memory budget into a private snapshot,
 * so the send keeps it without growing the retained heap or reopening a picker grant. Call off Main.
 */
internal fun stageDraftDocumentToFile(
    attachment: PendingAttachment,
    budget: FileBackedPickBudget?,
): DocumentReadOutcome {
    val pick = budget?.stage(attachment.byteCount) { attachment.plaintextBytes.inputStream() }
    val source = pick?.source
    // The staged copy replaces the bytes the draft's original is recognized by, so they are remembered first.
    val staged =
        source?.let { attachment.rememberingNativeDraftBody().copy(plaintextBytes = ByteArray(0), sourceFile = it) }
    return DocumentReadOutcome(
        attachments = listOfNotNull(staged),
        failures = if (staged == null) setOf(pick?.failure.toDocumentReadFailure()) else emptySet(),
        albumOverflowed = false,
        totalBytes = 0L,
    )
}

/** Attachment budget result independent of a conversation or its lifecycle. */
internal data class BudgetedAttachments(
    val attachments: List<PendingAttachment>,
    val totalBytes: Long,
    val overflowed: Boolean,
)

/** Preserves pick order while rejecting attachments that exceed the remaining native album budget. */
internal fun limitAttachmentsToBudget(
    attachments: List<PendingAttachment>,
    bytesBudget: Long,
): BudgetedAttachments {
    val accepted = mutableListOf<PendingAttachment>()
    var totalBytes = 0L
    var overflowed = false
    attachments.forEach { attachment ->
        val nextTotal = totalBytes + attachment.plaintextBytes.size
        if (nextTotal > bytesBudget) {
            overflowed = true
        } else {
            totalBytes = nextTotal
            accepted += attachment
        }
    }
    return BudgetedAttachments(accepted, totalBytes, overflowed)
}

/** Admits [item] into this message budget, treating stored draft files as file-backed transfers. */
internal fun FileBackedPickBudget.admitAttachment(item: PendingAttachment): FileBackedPickFailure? =
    admit(item.byteCount, inMemory = item.sourceFile == null, storedDraftId = item.draftFile?.attachmentId)

/** Checks whether a small raw pick declaring [declaredSize] already exceeds the shared budget before reading it. */
internal fun DocumentReadAccumulator.preReadSmallDocRefusal(
    declaredSize: Long,
    inMemoryCap: Long,
): FileBackedPickFailure? =
    if (declaredSize in 1L..inMemoryCap) {
        fileBacked?.canAdmit(declaredSize, inMemory = true)
    } else {
        null
    }

/** Admits newly read documents starting at [fromIndex] into [DocumentReadAccumulator.fileBacked], if present. */
internal fun admitNewDocumentToFileBudget(
    state: DocumentReadAccumulator,
    fromIndex: Int,
) {
    state.totalBytes -=
        admitPreparedDocumentToFileBudget(state.attachments, fromIndex, state.failures, state.fileBacked)
}

/**
 * Admits documents added from [fromIndex] into the single-message [budget]. Any item that exceeds the remaining
 * ciphertext or disk bound is removed, its staged file is closed, its refusal is recorded in [failures], and its
 * removed in-memory byte count is returned so the caller's running total stays accurate.
 */
internal fun admitPreparedDocumentToFileBudget(
    attachments: MutableList<PendingAttachment>,
    fromIndex: Int,
    failures: MutableSet<DocumentReadFailure>,
    budget: FileBackedPickBudget?,
): Long {
    if (budget == null || fromIndex >= attachments.size) return 0L
    var removedInMemoryBytes = 0L
    var index = fromIndex
    while (index < attachments.size) {
        val item = attachments[index]
        val refusal = budget.admitAttachment(item)
        if (refusal == null) {
            index++
        } else {
            attachments.removeAt(index)
            removedInMemoryBytes += item.plaintextBytes.size
            item.sourceFile?.closeQuietly()
            failures += refusal.toDocumentReadFailure()
        }
    }
    return removedInMemoryBytes
}

/** Applies unconfirmed-PDF filtering and, for prepared drafts, single-message file-budget admission. */
internal fun MutableList<PendingAttachment>.finalizeStagedDocument(
    fromIndex: Int,
    failures: MutableSet<DocumentReadFailure>,
    keepPdfMetadata: Boolean,
    isPreparedDraft: Boolean,
    fileBacked: FileBackedPickBudget?,
): Long {
    val dropped = dropUnconfirmedPdfMetadata(fromIndex, failures, keepPdfMetadata)
    val refused = if (isPreparedDraft) admitPreparedDocumentToFileBudget(this, fromIndex, failures, fileBacked) else 0L
    return dropped + refused
}
