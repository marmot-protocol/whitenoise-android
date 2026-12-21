@file:Suppress("MatchingDeclarationName") // Transfer control and native gateway share one thin FFI boundary.

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import java.io.IOException

/** Cancelable progress handle for one MDK attachment handoff copy. */
internal interface HandoffTransferControl : AutoCloseable {
    /** Signals native cancellation without cancelling the awaiting coroutine. */
    fun cancel()

    /** True once [cancel] has been requested on this control. */
    fun isCancelled(): Boolean

    /** Bytes copied so far by MDK. */
    fun processedBytes(): ULong
}

/** Production wrapper around MDK's [MediaFileTransferControlFfi]. */
@Suppress("MissingUseCall") // Owned and closed by NativeHandoffTransferControl.close().
internal class NativeHandoffTransferControl(
    val ffi: MediaFileTransferControlFfi = MediaFileTransferControlFfi(),
) : HandoffTransferControl {
    /** Signals native cancellation on the wrapped FFI control. */
    override fun cancel() = ffi.cancel()

    /** Reports whether cancellation has been signalled on the wrapped FFI control. */
    override fun isCancelled(): Boolean = ffi.isCancelled()

    /** Reports bytes copied so far on the wrapped FFI control. */
    override fun processedBytes(): ULong = ffi.processedBytes()

    /** Releases the native FFI control handle after the open settles. */
    override fun close() = ffi.close()
}

/** Thin native seam for MDK attachment handoff lease acquisition and release. */
internal interface AttachmentHandoffGateway {
    /** Opens a plaintext handoff copy for a retained message attachment, or null if not retained locally. */
    suspend fun openMessageHandoff(
        accountRef: String,
        groupIdHex: String,
        target: AttachmentLocalTargetFfi,
        control: HandoffTransferControl,
    ): AttachmentHandoffFfi?

    /** Opens a plaintext handoff copy for a draft attachment, or null if absent from [revision]. */
    suspend fun openDraftHandoff(
        accountRef: String,
        revision: MessageDraftRevisionFfi,
        attachmentId: String,
        control: HandoffTransferControl,
    ): AttachmentHandoffFfi?

    /** Releases a previously issued MDK handoff lease by its opaque lease ID. */
    suspend fun releaseHandoff(lease: String)
}

/** Native gateway backed by the active [WhiteNoiseAppState] runtime's `marmotIo` channel. */
internal fun WhiteNoiseAppState.attachmentHandoffGateway(): AttachmentHandoffGateway =
    object : AttachmentHandoffGateway {
        /** Delegates message handoff acquisition to MDK on `marmotIo`. */
        override suspend fun openMessageHandoff(
            accountRef: String,
            groupIdHex: String,
            target: AttachmentLocalTargetFfi,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? {
            val nativeControl = (control as NativeHandoffTransferControl).ffi
            return marmotIo { openAttachmentHandoff(accountRef, groupIdHex, target, nativeControl) }
        }

        /** Delegates draft handoff acquisition to MDK on `marmotIo`. */
        override suspend fun openDraftHandoff(
            accountRef: String,
            revision: MessageDraftRevisionFfi,
            attachmentId: String,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? {
            val nativeControl = (control as NativeHandoffTransferControl).ffi
            return marmotIo { openMessageDraftAttachmentHandoff(accountRef, revision, attachmentId, nativeControl) }
        }

        /** Delegates lease deletion to MDK on `marmotIo`. */
        override suspend fun releaseHandoff(lease: String) {
            marmotIo { releaseAttachmentHandoff(lease) }
        }
    }

/** True when a handoff release error indicates a transient I/O failure that stays leased and should be retried. */
@Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
internal fun isHandoffReleaseRetryable(error: Throwable): Boolean = error is MarmotKitException.Io || error is IOException

/** True when a handoff release error indicates a malformed lease ID that must never be retried. */
@Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
internal fun isHandoffReleasePermanentFailure(error: Throwable): Boolean = error is MarmotKitException.InvalidMediaReference

/** True when MDK reported transfer cancellation via [MediaFileTransferControlFfi]. */
internal fun isHandoffTransferCancelledError(error: Throwable): Boolean =
    error is MarmotKitException.InvalidMediaReference &&
        error.message.contains("cancelled", ignoreCase = true)
