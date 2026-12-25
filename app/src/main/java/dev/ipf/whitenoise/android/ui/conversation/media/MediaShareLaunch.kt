package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.media.SharedPlaintextWrite
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.forgetSharedMediaMessageFiles
import dev.ipf.whitenoise.android.media.loadTarget
import dev.ipf.whitenoise.android.media.recordSharedMediaMessageFile
import dev.ipf.whitenoise.android.media.retainUnlinkedSharedMediaFile
import dev.ipf.whitenoise.android.media.revokeSharedPlaintextGrant
import dev.ipf.whitenoise.android.media.scheduleSharedFileCleanup
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.sharedPlaintextSuffix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.share.OutboundShareStream
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException

/**
 * Stream an already-materialized video into a share-safe FileProvider temp and
 * open the outbound chooser, which excludes White Noise and throws
 * [ActivityNotFoundException] when no external target exists. A blank type
 * keeps the `video/mp4` fallback; other types are normalized by the outbound
 * contract.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun shareVideo(
    context: android.content.Context,
    source: java.io.File,
    fileName: String,
    mediaType: String,
    chooserTitle: String,
    accountRef: String,
    messageIdHex: String? = null,
    ciphertextSha256: String? = null,
    messageFence: Long = AttachmentCachePublication.captureMessageFence(),
    writePermit: SharedPlaintextWrite = captureSharedPlaintextWrite(accountRef),
    beforeLaunch: () -> Unit = {},
    ownership: SharedMediaOwnership? = null,
    attachmentIndex: Int = 0,
    bodyToken: AttachmentBodyFence.Token? = AttachmentBodyFence.capture(accountRef),
): Result<Unit> =
    runCatchingCancellable {
        val token = bodyToken ?: throw AttachmentBodyRetiredException("shared attachment cleanup is in progress")
        var stagedFile: java.io.File? = null
        try {
            val uri =
                withSharedPlaintextWrite(writePermit) {
                    if (!AttachmentBodyFence.isCurrent(token)) {
                        throw AttachmentBodyRetiredException("shared attachment cleanup retired this read")
                    }
                    requireVideoMessageFenceCurrent(messageFence, messageIdHex, ciphertextSha256)
                    val (file, providerUri) =
                        stageSharedVideoFile(
                            context,
                            source,
                            fileName,
                            accountRef,
                            messageIdHex,
                            ciphertextSha256,
                            messageFence,
                            ownership,
                            attachmentIndex,
                            token,
                        )
                    stagedFile = file
                    providerUri
                }
            scheduleSharedFileCleanup(context)
            beforeLaunch()
            requireVideoMessageFenceCurrent(messageFence, messageIdHex, ciphertextSha256)
            launchOutboundShare(
                context,
                outboundShareIntent(null, listOf(OutboundShareStream(uri, mediaType.ifBlank { "video/mp4" }))),
                chooserTitle,
            ).getOrThrow()
        } catch (failure: Throwable) {
            stagedFile?.let { file ->
                revokeSharedPlaintextGrant(context, file, MediaCacheDirs.SHARED) { _, _ -> }
                runCatching { file.delete() }
                runCatching { forgetSharedMediaMessageFiles(context, listOf(file)) }
            }
            throw failure
        }
    }

private fun requireVideoMessageFenceCurrent(
    messageFence: Long,
    messageIdHex: String?,
    ciphertextSha256: String?,
) {
    if (!AttachmentCachePublication.isMessageFenceCurrent(messageFence, messageIdHex, ciphertextSha256)) {
        throw CancellationException("shared video was removed")
    }
}

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private fun stageSharedVideoFile(
    context: android.content.Context,
    source: java.io.File,
    fileName: String,
    accountRef: String,
    messageIdHex: String?,
    ciphertextSha256: String?,
    messageFence: Long,
    ownership: SharedMediaOwnership?,
    attachmentIndex: Int,
    bodyToken: AttachmentBodyFence.Token,
): Pair<java.io.File, Uri> {
    val dir = java.io.File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
    val safeName = MediaPipeline.safeDisplayName(fileName)
    val file =
        java.io.File.createTempFile(
            "${sharedPlaintextPrefix(context, accountRef)}share_",
            sharedPlaintextSuffix(safeName),
            dir,
        )
    try {
        writeSharedMediaFile(file, source)
        recordSharedMediaMessageFile(
            context = context,
            file = file,
            messageIdHex = messageIdHex,
            ciphertextSha256 = ciphertextSha256,
            messageFenceGeneration = messageFence,
            attachmentIndex = attachmentIndex,
            ownership = ownership,
            bodyToken = bodyToken,
        )
    } catch (failure: Throwable) {
        runCatching { file.delete() }
        if (file.exists()) {
            retainUnlinkedSharedMediaFile(
                context,
                file,
                messageIdHex,
                ciphertextSha256,
                attachmentIndex,
                messageFence,
                ownership,
            )
        }
        throw failure
    }
    val uri =
        androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
            safeName,
        )
    return file to uri
}

internal fun launchImageShare(
    context: android.content.Context,
    uri: Uri,
    mediaType: String,
): Result<Unit> =
    runCatchingCancellable {
        val shareIntent =
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mediaType.ifBlank { MediaPipeline.RECOMPRESSED_MIME }
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(
            android.content.Intent.createChooser(shareIntent, null).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }

/** Stages and launches an outbound share for one viewer page, binding the shared file to its message identity. */
@Suppress("LongParameterList", "MissingUseCall") // shareAttachmentExternally owns and closes the returned lease.
internal suspend fun shareMediaViewerAttachment(
    context: android.content.Context,
    controller: ConversationController,
    request: MediaViewerShareRequest,
    chooserTitle: String,
    isCurrent: suspend () -> Boolean,
    requireOwner: () -> Unit,
) {
    val accountRef = controller.requireShareAccountRef()
    val retainedBytes =
        retainedMediaFileBytes(controller, request.messageIdHex, request.attachmentIndex, request.mine)
    if (MediaReferenceSupport.isVideoMedia(request.reference) && retainedBytes != null) {
        shareRetainedMediaViewerVideo(context, controller, accountRef, request, chooserTitle, requireOwner)
    } else {
        shareAttachmentExternally(
            context = context,
            accountRef = accountRef,
            attachmentIndex = request.attachmentIndex,
            reference = request.reference,
            chooserTitle = chooserTitle,
            isCurrent = isCurrent,
            messageIdHex = request.messageIdHex,
            acquireHandoff = {
                acquireAttachmentHandoffForShare(
                    controller = controller,
                    messageIdHex = request.messageIdHex,
                    attachmentIndex = request.attachmentIndex,
                    reference = request.reference,
                    mine = request.mine,
                )
            },
            ownership = controller.sharedAttachmentOwnership(request.messageIdHex),
        ) {
            attachmentSource(
                controller,
                request.messageIdHex,
                request.attachmentIndex,
                request.reference,
                request.mine,
            )
        }
    }
}

@Suppress("LongParameterList")
private suspend fun shareRetainedMediaViewerVideo(
    context: android.content.Context,
    controller: ConversationController,
    accountRef: String,
    request: MediaViewerShareRequest,
    chooserTitle: String,
    requireOwner: () -> Unit,
) {
    val ownership = controller.sharedAttachmentOwnership(request.messageIdHex)
    val messageFence = AttachmentCachePublication.captureMessageFence()
    val writePermit = captureSharedPlaintextWrite(accountRef)
    val target =
        ownership.loadTarget(request.messageIdHex, request.attachmentIndex, request.reference.ciphertextSha256)
    // A cleanup may also delete the materialized file, so a second pass resolves it again.
    stageShareAcrossCleanup(accountRef, listOf(target)) { bodyToken ->
        withMaterializedVideoFile(
            context,
            controller,
            request.messageIdHex,
            request.attachmentIndex,
            request.reference,
            request.mine,
        ) { video ->
            shareVideo(
                context = context,
                source = video.file,
                fileName = video.fileName,
                mediaType = video.mediaType,
                chooserTitle = chooserTitle,
                accountRef = accountRef,
                messageIdHex = request.messageIdHex,
                ciphertextSha256 = request.reference.ciphertextSha256,
                messageFence = messageFence,
                writePermit = writePermit,
                beforeLaunch = video.publishGate(requireOwner),
                ownership = ownership,
                attachmentIndex = request.attachmentIndex,
                bodyToken = bodyToken,
            ).getOrThrow()
        }
    }
}

/** Expected missing-handler outcomes stay non-diagnostic; operational failures retain their cause. */
internal fun WhiteNoiseAppState.presentMediaLaunchFailure(
    @StringRes titleRes: Int,
    operationCode: String,
    throwable: Throwable,
) {
    if (throwable is ActivityNotFoundException) {
        present(titleRes)
    } else {
        presentFailure(titleRes, operationCode, throwable)
    }
}

@Throws(java.io.IOException::class)
@Suppress("MaxLineLength", "TooGenericExceptionCaught")
private fun writeSharedMediaFile(
    file: java.io.File,
    source: java.io.File,
) {
    var sourceProtected = false
    var destinationProtected = false
    try {
        AttachmentPlaintextCache.protectPublicationFile(source)
        sourceProtected = true
        val sourceBytes =
            source.takeIf { it.isFile }?.length()?.takeIf { it > 0L }
                ?: throw java.io.IOException("missing video source")
        AttachmentPlaintextCache.requireEntryWithinLimit(file, sourceBytes)
        AttachmentPlaintextCache.protectPublicationFile(file)
        destinationProtected = true
        source.inputStream().use { input ->
            file.outputStream().use { output -> input.copyTo(output, DEFAULT_BUFFER_SIZE) }
        }
        AttachmentPlaintextCache.finishPublication(file)
        destinationProtected = false
    } catch (failure: Throwable) {
        if (destinationProtected) AttachmentPlaintextCache.unprotectPublicationFile(file)
        runCatching { file.delete() }
        throw failure
    } finally {
        if (sourceProtected) AttachmentPlaintextCache.unprotectPublicationFile(source)
    }
}
