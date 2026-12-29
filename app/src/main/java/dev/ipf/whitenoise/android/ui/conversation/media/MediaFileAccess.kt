package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.INERT_READER_MIME
import dev.ipf.whitenoise.android.media.readWithin
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.media.useClosingOffMain
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentOpenPhase
import dev.ipf.whitenoise.android.state.AttachmentOpenRequest
import dev.ipf.whitenoise.android.state.AttachmentOpenTrace
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.downloadBoundedAttachmentSource
import dev.ipf.whitenoise.android.state.enqueueInteractiveAttachmentDownload
import dev.ipf.whitenoise.android.state.isAttachmentRetryPending
import dev.ipf.whitenoise.android.state.retainedDocumentAsset
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.io.File

/** Builds a traced [AttachmentDispatchGuard] for conversation file opens, including its message-removal fence. */
internal fun tracedMediaFileDispatchGuard(
    request: AttachmentOpenRequest,
    canDispatch: () -> Boolean,
    removalFence: AttachmentRemovalFence,
): AttachmentDispatchGuard =
    AttachmentDispatchGuard(
        canDispatch = {
            canDispatch().also { visible ->
                AttachmentOpenTrace.phase(
                    request,
                    AttachmentOpenPhase.VisibilityEligibility,
                    outcome = if (visible) "eligible" else "stale",
                )
            }
        },
        onPlatformDispatchStarted = {
            AttachmentOpenTrace.phase(request, AttachmentOpenPhase.PlatformDispatchStarted)
        },
        onPlatformDispatchResult = { result ->
            AttachmentOpenTrace.phase(
                request,
                AttachmentOpenPhase.PlatformDispatchResult,
                outcome = result.name.lowercase(java.util.Locale.ROOT),
            )
        },
        removalFence = removalFence,
    )

/** Materializes a reusable artifact for external viewers without duplicating an active transfer. */
internal suspend fun materializeMediaFile(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): File? {
    val retained = retainedMediaFileBytes(controller, messageIdHex, attachmentIndex, mine)
    return runCatchingCancellable {
        materializeDocumentFile(context, controller, messageIdHex, attachmentIndex, reference, retained)
    }.onFailure {
        logMediaFileDownloadFailure()
    }.getOrNull()
}

/**
 * Builds a document's reusable file from the sender's in-memory retry bytes when there are some, and
 * otherwise streams it from the native source, so a file of any size is never read into one array.
 * Open and Save share this path; failures propagate to the caller.
 */
@Suppress("MissingUseCall") // materializeDocumentAttachmentSource closes the resolved source via .use.
internal suspend fun materializeDocumentFile(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    retained: ByteArray?,
    requireVerification: Boolean = retained == null,
): File {
    // The library checks source availability on its next tap. A saved viewer file cannot satisfy that check.
    if (retained == null && !requireVerification) {
        controller.enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, reference)
    }
    return materializeDocumentAttachmentSource(
        context = context,
        accountRef = controller.requireShareAccountRef(),
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        ownership = controller.sharedAttachmentOwnership(messageIdHex),
        requireVerification = requireVerification,
        resolveVerification = { controller.retainedDocumentAsset(messageIdHex, attachmentIndex) },
        resolveSource = {
            if (retained != null) {
                AttachmentPlaintext.Bytes(
                    controller
                        .requestAttachmentTransfer(
                            messageIdHex = messageIdHex,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            retainedPlaintext = retained,
                        ).await(),
                )
            } else {
                // Verified reopens need durable work only after the viewer cache misses.
                if (requireVerification) {
                    controller.enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, reference)
                }
                controller.downloadAttachmentSource(
                    messageIdHex,
                    attachmentIndex,
                    reference,
                    AttachmentDownloadPriority.Interactive,
                    requireVerification = requireVerification,
                )
            }
        },
    )
}

/**
 * Keeps a persisted viewer intent alive when the foreground attempt fails but
 * durable work can still publish the same attachment into the encrypted cache.
 * A full disk ends it at once and passes true to [onTerminalFailure]: the file
 * is already here, so no later cache publication would answer the wait.
 */
internal suspend fun <T> materializePersistedAttachmentOpen(
    materialize: suspend () -> T?,
    durableAvailabilityExpected: Boolean,
    awaitNextDurableAvailability: suspend () -> Unit,
    awaitDurableWorkFinished: suspend () -> Unit,
    isCachedAfterDurableWork: suspend () -> Boolean,
    onWaitingForDurableAvailability: () -> Unit,
    onTerminalFailure: suspend (storageFull: Boolean) -> Unit,
): T? =
    try {
        coroutineScope {
            var waitingReported = false
            var artifact: T? = null
            while (artifact == null) {
                val freshAvailability =
                    if (durableAvailabilityExpected) {
                        async(start = CoroutineStart.UNDISPATCHED) { awaitNextDurableAvailability() }
                    } else {
                        null
                    }
                artifact = materialize()
                if (artifact != null) {
                    freshAvailability?.cancel()
                    break
                }
                if (!waitingReported) {
                    onWaitingForDurableAvailability()
                    waitingReported = true
                }
                if (freshAvailability == null) {
                    onTerminalFailure(false)
                    return@coroutineScope null
                }
                if (durableWorkFinishedFirst(freshAvailability, awaitDurableWorkFinished)) {
                    // The terminal event can race cache publication. Probe the
                    // retained bytes before another materialization, or a failed
                    // job would accidentally start a fresh network transfer.
                    artifact = if (isCachedAfterDurableWork()) materialize() else null
                    if (artifact == null) {
                        onTerminalFailure(false)
                        return@coroutineScope null
                    }
                }
            }
            artifact
        }
    } catch (_: MarmotKitException.StorageFull) {
        onTerminalFailure(true)
        null
    }

/**
 * Waits for [freshAvailability] or the end of durable work, and returns whether the work ended first. The
 * availability observer starts before materialization so a fast cache publication cannot be missed. Only start
 * watching terminal work after a failed foreground attempt has enqueued its owner.
 */
private suspend fun CoroutineScope.durableWorkFinishedFirst(
    freshAvailability: Deferred<Unit>,
    awaitDurableWorkFinished: suspend () -> Unit,
): Boolean {
    val finished = async(start = CoroutineStart.UNDISPATCHED) { awaitDurableWorkFinished() }
    return try {
        select<Boolean> {
            freshAvailability.onAwait { false }
            finished.onAwait { true }
        }
    } finally {
        freshAvailability.cancel()
        finished.cancel()
    }
}

/**
 * An own pending item's retained bytes, otherwise what [download] returns for the authoritative reference once durable
 * work backs it. The caller closes the source.
 */
@Suppress("MissingUseCall") // Caller owns and closes the returned AttachmentPlaintext.
internal suspend fun resolveAttachmentSource(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    download: suspend (MediaAttachmentReferenceFfi) -> AttachmentPlaintext,
): AttachmentPlaintext {
    if (mine) {
        controller
            .pendingAttachmentsList(messageIdHex)
            .getOrNull(attachmentIndex)
            ?.inMemoryBytes
            ?.let { return AttachmentPlaintext.Bytes(it) }
    }
    val resolvedReference =
        authoritativeVisualMediaReference(reference, mine) {
            controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
        }
    // Durable work backs the foreground stream, as it does for a streaming Open or Save, and coalesces with any
    // earlier request for the same attachment.
    controller.enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, resolvedReference)
    return download(resolvedReference)
}

/**
 * Reads at most [maxBytes] of an attachment for the text reader, streamed from its source so a large file is never
 * copied whole onto the heap. A source declaring or streaming more throws [AttachmentTooLargeToPresentException],
 * which the reader presents as too large to preview rather than as a failed download.
 */
@Suppress("MissingUseCall") // useClosingOffMain closes the source.
internal suspend fun loadTextReaderBytes(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): ByteArray {
    val source =
        resolveAttachmentSource(controller, messageIdHex, attachmentIndex, reference, mine) { resolved ->
            controller.downloadBoundedAttachmentSource(messageIdHex, attachmentIndex, resolved, TEXT_READ_MAX_BYTES)
        }
    return source.useClosingOffMain { readForTextReader(it) }
}

/** What a reader's Retry does before it calls `reload` to load the file again. */
internal typealias ReaderLoadRetry = (reload: () -> Unit) -> Unit

/**
 * Restarts a download that failed for good before [reload] reads it again, because loading alone only joins the
 * failed one. A file with no download to restart, such as the sender's own pending copy, reloads at once. A tap while
 * an earlier Retry still waits to be accepted does nothing, because that Retry reloads the file itself.
 */
internal fun retryReaderLoad(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reload: () -> Unit,
) {
    if (controller.isAttachmentRetryPending(messageIdHex, attachmentIndex)) return
    val restarting =
        controller.retryAttachmentTransfer(
            messageIdHex,
            attachmentIndex,
            onAccepted = reload,
            onReferenceNotReady = {
                reload()
                true
            },
            onFailure = {},
        )
    if (!restarting) reload()
}

/**
 * Reads one byte past the reader's preview limit, enough for the decoder to tell an over-limit file apart, and
 * never more, so a large or misreported source is never copied whole onto the heap.
 */
internal suspend fun readForTextReader(source: AttachmentPlaintext): ByteArray {
    source.requirePreview(INERT_READER_MIME)
    return source.readWithin(TEXT_READ_MAX_BYTES)
}

/** One byte past [TEXT_ATTACHMENT_PREVIEW_MAX_BYTES], the most the text reader ever reads from a source. */
private const val TEXT_READ_MAX_BYTES = TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1L

/** The sender's own in-memory retry bytes for a pending file, or null so the caller reads MDK's copy instead. */
internal fun retainedMediaFileBytes(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    mine: Boolean,
): ByteArray? =
    if (mine) {
        controller
            .pendingAttachmentsList(messageIdHex)
            .getOrNull(attachmentIndex)
            ?.inMemoryBytes
    } else {
        null
    }

private fun logMediaFileDownloadFailure() {
    Log.w("MediaFileBubble", "attachment_download_failed")
}
