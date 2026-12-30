package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Terminal transfer failures that only a deliberate Retry restarts. MarmotKit 0.25.0 reports an explicit download past
 * MDK's hard size ceiling as `FAILED`.
 */
private val FAILED_IN_PLACE_DOWNLOAD_STATES =
    setOf(AttachmentTransferStateFfi.FAILED, AttachmentTransferStateFfi.RETRY_EXHAUSTED)

/**
 * Runs [acquire] and, when the reader's explicit download ends in a terminal transfer failure, retires its in-place
 * download intent and durable interactive demand before rethrowing. Reopening the chat then keeps the failure visible
 * and never asks MDK again without a new tap. Automatic work, policy blocks, cancellations and storage parks keep
 * their intents. [priority] is read after the failure, since a tap can promote the acquisition while it runs.
 * [acquire] calls its `markOwnerFailed` argument when the shared owner fails, before this waiter resumes. That
 * claims the taps made so far, so a Retry accepted in the gap keeps the intents it armed.
 */
internal suspend fun <T> WhiteNoiseAppState.retiringFailedInPlaceDownload(
    request: AttachmentTransferRequest,
    priority: () -> AttachmentDownloadPriority,
    persistInteractiveIntent: Boolean,
    acquire: suspend (markOwnerFailed: () -> Unit) -> T,
): T =
    AtomicReference<AttachmentDownloadClaim?>().let { claim ->
        try {
            acquire { claim.set(attachmentOpens.captureDownloadClaim(request)) }
        } catch (failure: NativeAttachmentTerminalException) {
            val hardFailure = failure.state in FAILED_IN_PLACE_DOWNLOAD_STATES
            if (priority() == AttachmentDownloadPriority.Interactive && hardFailure) {
                claim.get()?.let { attachmentOpens.retireFailedDownload(it, persistInteractiveIntent) }
            }
            throw failure
        }
    }

/**
 * The download a failed owner served: its in-place [request] while the chat is shown, and the [armStamp] its
 * attachment had reached. Every later tap that arms either intent changes that stamp.
 */
internal class AttachmentDownloadClaim(
    val transfer: AttachmentTransferRequest,
    val request: AttachmentOpenRequest?,
    val armStamp: Long,
)

/** Per-store arm stamps, read and written only under [AttachmentDownloadIntentStore.LOCK]. */
private val ARM_STAMPS = WeakHashMap<AttachmentDownloadIntentStore, MutableMap<String, Long>>()
private val ARM_STAMP_SOURCE = AtomicLong()

/** Records, under [AttachmentDownloadIntentStore.LOCK], that a tap armed [request]'s download or interactive intent. */
internal fun AttachmentDownloadIntentStore.stampArmLocked(request: AttachmentTransferRequest) {
    ARM_STAMPS.getOrPut(this, ::HashMap)[requestToken(request)] = ARM_STAMP_SOURCE.incrementAndGet()
}

/** Reads the newest arm stamp for [request], zero when nothing armed it in this process. */
internal fun AttachmentDownloadIntentStore.armStamp(request: AttachmentTransferRequest): Long =
    synchronized(AttachmentDownloadIntentStore.LOCK) { ARM_STAMPS[this]?.get(requestToken(request)) ?: 0L }

/**
 * Retires the claimed in-place download and, when [clearInteractive], its interactive demand, in one step under the
 * store lock, unless a tap armed either intent after the claim. Returns whether the download intent was retired.
 */
internal fun AttachmentDownloadIntentStore.retireFailedDownloadUnlessRearmed(
    claim: AttachmentDownloadClaim,
    clearInteractive: Boolean,
): Boolean =
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        if ((ARM_STAMPS[this]?.get(requestToken(claim.transfer)) ?: 0L) != claim.armStamp) return@synchronized false
        if (clearInteractive) setInteractive(claim.transfer, interactive = false)
        claim.request?.let(::consumeDownloadIntent) == true
    }
