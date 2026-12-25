package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.useClosingOffMain
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageHandoffRequest
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentHandoffs
import dev.ipf.whitenoise.android.state.attachmentTransferRequest
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.enqueueInteractiveAttachmentDownload
import dev.ipf.whitenoise.android.state.resolveNativeAttachmentTarget
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import java.io.File

/**
 * Acquires a native MDK handoff lease for [transfer], running [downloadIfMissing] once if MDK does not yet retain
 * the attachment body locally, and returns null only when no MDK-retained body exists after readiness.
 */
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun acquireAttachmentHandoffForTransfer(
    appState: WhiteNoiseAppState,
    transfer: AttachmentTransferRequest,
    reference: MediaAttachmentReferenceFfi,
    messageFenceGeneration: Long = AttachmentCachePublication.captureMessageFence(),
    mimeTypeOverride: String? = null,
    isStillWanted: () -> Boolean = { true },
    downloadIfMissing: (suspend () -> Unit)? = null,
): OwnedAttachmentHandoff? {
    val target = appState.resolveNativeAttachmentTarget(transfer) ?: return null
    val request =
        MessageHandoffRequest(
            accountRef = transfer.accountRef,
            groupIdHex = transfer.groupIdHex,
            target = target,
            ciphertextSha256 = reference.ciphertextSha256,
            messageFenceGeneration = messageFenceGeneration,
            mimeTypeOverride = mimeTypeOverride,
            isStillWanted = isStillWanted,
        )
    appState.attachmentHandoffs.acquireMessageHandoff(request)?.let { return it }
    if (downloadIfMissing == null) return null
    downloadIfMissing()
    return appState.attachmentHandoffs.acquireMessageHandoff(request)
}

/**
 * Acquires an external-open artifact backed by an MDK handoff lease for confirmed attachments, falling back to
 * [materializeDocumentFile] only for unconfirmed optimistic in-memory bytes or legacy cache-only entries.
 */
@Suppress("LongParameterList")
internal suspend fun acquireMediaFileForExternalOpen(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    removalFence: AttachmentRemovalFence? = null,
    mimeTypeOverride: String? = null,
): File {
    val retained = retainedMediaFileBytes(controller, messageIdHex, attachmentIndex, mine)
    if (retained != null) {
        return materializeDocumentFile(context, controller, messageIdHex, attachmentIndex, reference, retained)
    }
    val resolvedReference =
        authoritativeVisualMediaReference(reference, mine) {
            controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
        }
    val transfer = controller.attachmentTransferRequest(messageIdHex, attachmentIndex)
    val handoff =
        transfer?.let {
            acquireAttachmentHandoffForTransfer(
                appState = controller.appState,
                transfer = it,
                reference = resolvedReference,
                messageFenceGeneration = removalFence?.generation ?: AttachmentCachePublication.captureMessageFence(),
                mimeTypeOverride = mimeTypeOverride,
                isStillWanted = { removalFence?.isCurrent() != false },
                downloadIfMissing = {
                    controller.enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, resolvedReference)
                    controller
                        .downloadAttachmentSource(
                            messageIdHex = messageIdHex,
                            attachmentIndex = attachmentIndex,
                            reference = resolvedReference,
                            priority = AttachmentDownloadPriority.Interactive,
                            requireVerification = true,
                        ).useClosingOffMain { }
                },
            )
        }
    return if (handoff != null) {
        AttachmentHandoffFile(handoff)
    } else {
        materializeDocumentFile(
            context = context,
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = resolvedReference,
            retained = null,
            requireVerification = true,
        )
    }
}

/**
 * Variant of [acquireMediaFileForExternalOpen] matching [materializeMediaFile] callers: null for every failure except
 * a full disk, which still throws [MarmotKitException.StorageFull] so the caller can ask for space.
 */
@Suppress("LongParameterList")
internal suspend fun acquireMediaFileForExternalOpenOrNull(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    removalFence: AttachmentRemovalFence? = null,
    mimeTypeOverride: String? = null,
): File? =
    runCatchingCancellable {
        acquireMediaFileForExternalOpen(
            context = context,
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
            removalFence = removalFence,
            mimeTypeOverride = mimeTypeOverride,
        )
    }.onFailure { failure ->
        if (failure is MarmotKitException.StorageFull) throw failure
        Log.w("MediaFileBubble", "attachment_download_failed")
    }.getOrNull()

/**
 * Acquires an MDK handoff lease for outbound sharing of a confirmed attachment, preserving the explicit download
 * path when MDK does not yet hold the body locally. Returns null for unconfirmed optimistic in-memory bytes so
 * callers retain legacy fallback staging.
 */
@Suppress("LongParameterList", "MissingUseCall") // useClosingOffMain closes the resolved AttachmentPlaintext.
internal suspend fun acquireAttachmentHandoffForShare(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    messageFenceGeneration: Long = AttachmentCachePublication.captureMessageFence(),
    isStillWanted: () -> Boolean = { true },
): OwnedAttachmentHandoff? {
    if (retainedMediaFileBytes(controller, messageIdHex, attachmentIndex, mine) != null) return null
    val resolvedReference =
        authoritativeVisualMediaReference(reference, mine) {
            controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
        }
    val transfer = controller.attachmentTransferRequest(messageIdHex, attachmentIndex) ?: return null
    return acquireAttachmentHandoffForTransfer(
        appState = controller.appState,
        transfer = transfer,
        reference = resolvedReference,
        messageFenceGeneration = messageFenceGeneration,
        isStillWanted = isStillWanted,
        downloadIfMissing = {
            attachmentSource(
                controller = controller,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = resolvedReference,
                mine = mine,
            ).useClosingOffMain { }
        },
    )
}

/** Presents a file that never became openable, asking for space when a full disk is why. */
internal fun presentUnavailableFile(
    appState: WhiteNoiseAppState,
    storageFull: Boolean,
) {
    if (storageFull) {
        appState.present(R.string.media_couldnt_open, R.string.error_storage_full)
    } else {
        appState.present(R.string.media_couldnt_load)
    }
}

/** Presents a file bubble's external-open outcome using its localized messages. */
@Suppress("LongParameterList")
internal fun presentBubbleOpenOutcome(
    appState: WhiteNoiseAppState,
    result: OpenAttachmentResult,
    noOpenAppMessage: String,
    noInstallerMessage: String,
    installPermissionDeniedMessage: String,
    installPermissionUnavailableMessage: String,
    installUnsupportedMessage: String,
    invalidPackageMessage: String,
    couldntOpenMessage: String,
) {
    when (result) {
        OpenAttachmentResult.Opened,
        OpenAttachmentResult.DestinationNotVisible,
        -> Unit
        OpenAttachmentResult.SaveOnly -> appState.present(R.string.verified_attachment_save_only)
        OpenAttachmentResult.NoHandler -> appState.present(noOpenAppMessage)
        OpenAttachmentResult.NoInstaller -> appState.present(noInstallerMessage)
        OpenAttachmentResult.InstallPermissionDenied,
        OpenAttachmentResult.InstallPermissionRequired,
        -> appState.present(installPermissionDeniedMessage)
        OpenAttachmentResult.InstallPermissionUnavailable -> {
            appState.present(installPermissionUnavailableMessage, copyable = true)
        }
        OpenAttachmentResult.InstallUnsupported -> appState.present(installUnsupportedMessage)
        OpenAttachmentResult.InvalidPackage -> appState.present(invalidPackageMessage)
        OpenAttachmentResult.MissingArtifact,
        OpenAttachmentResult.SecurityFailure,
        OpenAttachmentResult.Error,
        -> appState.present(couldntOpenMessage, copyable = true)
    }
}
