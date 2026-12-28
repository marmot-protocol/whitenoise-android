package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly

internal data class DocumentReadOutcome(
    val attachments: List<PendingAttachment>,
    val failures: Set<DocumentReadFailure>,
    val albumOverflowed: Boolean,
    val totalBytes: Long,
    val providerTimedOut: Boolean = false,
    val providerSaturated: Boolean = false,
)

/** The visual album read for one send. [videoMetadataRefused] reports a video refused for its private metadata. */
internal data class VisualReadOutcome(
    val attachments: List<PendingAttachment>,
    val albumOverflowed: Boolean,
    val storageUnavailable: Boolean = false,
    val videoMetadataRefused: Boolean = false,
    val providerTimedOut: Boolean = false,
    val providerSaturated: Boolean = false,
)

// Decoded outcome of the document read pass, surfaced so the unified
// sendStagedAttachments path can blend its results with the image decode.
internal data class DocumentReadAccumulator(
    val attachments: MutableList<PendingAttachment> = mutableListOf(),
    val failures: MutableSet<DocumentReadFailure> = mutableSetOf(),
    var albumOverflowed: Boolean = false,
    var totalBytes: Long = 0L,
    var providerTimedOut: Boolean = false,
    var providerSaturated: Boolean = false,
    val checkCancellation: () -> Unit = {},
    val staging: FileBackedSendStaging = FileBackedSendStaging(),
    val providerHandle: ProviderReadHandle? = null,
    val fileBacked: FileBackedPickBudget? = null,
) {
    /** Freezes this pass into the result callers blend with the image decode. */
    fun outcome(): DocumentReadOutcome {
        val frozen =
            DocumentReadOutcome(attachments, failures, albumOverflowed, totalBytes, providerTimedOut, providerSaturated)
        return frozen
    }

    /** Merges one completed per-URI outcome into this accumulator on the caller's coroutine. */
    fun merge(single: DocumentReadOutcome) {
        attachments += single.attachments
        failures += single.failures
        albumOverflowed = albumOverflowed || single.albumOverflowed
        totalBytes += single.totalBytes
        providerTimedOut = providerTimedOut || single.providerTimedOut
        providerSaturated = providerSaturated || single.providerSaturated
    }
}

/** Mutable accumulator for ordered visual attachment reads and post-admission worker budget adoption. */
internal class VisualReadAccumulator {
    val attachments = mutableListOf<PendingAttachment>()
    var consumedBytes: Long = 0L
    var overflowed: Boolean = false
    var storageUnavailable: Boolean = false
    var videoMetadataRefused: Boolean = false
    var providerTimedOut: Boolean = false
    var providerSaturated: Boolean = false

    /** Merges one per-URI visual read outcome, adopting staged files into [fileBacked] only after admission passes. */
    fun merge(
        outcome: ImageAttachmentReadOutcome,
        fileBacked: FileBackedPickBudget?,
    ) {
        overflowed = overflowed || outcome.overflowed
        storageUnavailable = storageUnavailable || outcome.storageUnavailable
        videoMetadataRefused = videoMetadataRefused || outcome.videoMetadataRefused
        providerTimedOut = providerTimedOut || outcome.providerTimedOut
        providerSaturated = providerSaturated || outcome.providerSaturated
        val attachment = outcome.attachment ?: return
        val source = attachment.sourceFile
        val refusal = fileBacked?.admit(attachment.byteCount, source == null)
        if (refusal == null) {
            if (source != null) fileBacked?.adoptStagedFromWorker(source)
            consumedBytes += attachment.plaintextBytes.size
            attachments += attachment
        } else {
            source?.closeQuietly()
            if (refusal == FileBackedPickFailure.TOO_LARGE) overflowed = true
            if (refusal == FileBackedPickFailure.STORAGE) storageUnavailable = true
        }
    }

    /** Merges a full [VisualReadOutcome] from [ConversationAttachmentReader.readPickedImages] under [domain]. */
    fun mergeOutcome(
        read: VisualReadOutcome,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    ) {
        attachments += read.attachments.map { it.copy(outgoingDomain = domain) }
        consumedBytes += read.attachments.sumOf { it.plaintextBytes.size.toLong() }
        overflowed = overflowed || read.albumOverflowed
        storageUnavailable = storageUnavailable || read.storageUnavailable
        videoMetadataRefused = videoMetadataRefused || read.videoMetadataRefused
        providerTimedOut = providerTimedOut || read.providerTimedOut
        providerSaturated = providerSaturated || read.providerSaturated
    }

    /** Freezes accumulated visual attachments and failure flags into one [VisualReadOutcome]. */
    fun outcome(): VisualReadOutcome {
        val frozen =
            VisualReadOutcome(
                attachments,
                overflowed,
                storageUnavailable,
                videoMetadataRefused,
                providerTimedOut,
                providerSaturated,
            )
        return frozen
    }
}
