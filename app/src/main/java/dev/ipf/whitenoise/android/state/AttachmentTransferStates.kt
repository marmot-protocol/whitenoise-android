package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Presentation state for one received attachment transfer.
 *
 * This is short-lived controller state, not a second protocol-data store. MDK
 * remains authoritative for the attachment reference and the encrypted media
 * cache remains authoritative for local byte availability.
 */
internal enum class AttachmentTransferState {
    Resolving,
    Remote,
    Downloading,
    Available,
    NotRetained,
    Failed,

    /** The device lacks free space for this body; MDK keeps its checkpoint and readmits it once space frees. */
    StorageBlocked,
    Cancelled,
}

/** Native cancellation remains pending until acknowledged; an unconfirmed result never claims success. */
internal enum class AttachmentCancellationState { None, Pending, Unconfirmed }

/** True while a transfer is queued or running and can still be cancelled. */
internal fun AttachmentTransferState.isTransferInProgress(): Boolean =
    when (this) {
        AttachmentTransferState.Resolving,
        AttachmentTransferState.Downloading,
        -> true
        AttachmentTransferState.Remote,
        AttachmentTransferState.Available,
        AttachmentTransferState.NotRetained,
        AttachmentTransferState.Failed,
        AttachmentTransferState.StorageBlocked,
        AttachmentTransferState.Cancelled,
        -> false
    }

/** Detaches the host waiter for a user cancellation; native acknowledgement owns the Cancelled state. */
internal class AttachmentTransferCancelledByUserException : CancellationException(CANCELLED_BY_USER)

private const val CANCELLED_BY_USER = "attachment transfer cancelled by user"

/**
 * Carried by a load that a deliberate tap may join while it still probes the caches. [joined] reports such a tap and is
 * read as the load reaches acquisition, so the download is acquired as the tap's own (#4901).
 */
internal class AttachmentTapSignal(
    val joined: () -> Boolean,
) : AbstractCoroutineContextElement(AttachmentTapSignal) {
    /** The context key of [AttachmentTapSignal]. */
    companion object Key : CoroutineContext.Key<AttachmentTapSignal>
}
