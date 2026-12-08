package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import dev.ipf.whitenoise.android.ui.conversation.media.fileUploadFits
import dev.ipf.whitenoise.android.ui.conversation.media.nativeFileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The app's retained send state, whose upload budget spills to this process's private upload staging directory
 * and counts an upload slot as in flight while a job in [inFlight] owns it.
 */
internal fun WhiteNoiseAppState.newRetainedConversationStates(
    maxRetained: Int,
    inFlight: InFlightMediaUploads,
    activeConversationKey: () -> String?,
): RetainedConversationStates =
    RetainedConversationStates(
        maxRetained,
        isProtected = inFlight::hasUploads,
        activeConversationKey = activeConversationKey,
        closeStagedUploadSource = ::closeStagedUploadSourceOffMain,
        uploadLimits =
            RetainedUploadLimits(
                isInFlight = inFlight::tracks,
                spiller = stagedFileUploadSpiller(),
                checksMainThread = BuildConfig.DEBUG,
            ),
    )

/**
 * Writes on the IO pool and answers on Main. The write and its answer survive cancellation, so a snapshot is
 * always either adopted or closed; one finished after an account wipe finds its send released and is closed.
 */
private fun WhiteNoiseAppState.stagedFileUploadSpiller() =
    RetainedUploadSpiller { attachments, done ->
        mutationsScope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                // A spill that throws still answers, so its send never stays marked as spilling.
                val spilled =
                    runCatchingCancellable {
                        withContext(Dispatchers.IO) {
                            val batchCiphertextBytes = nativeFileBackedSendLimits()?.batchCiphertextBytes
                            batchCiphertextBytes?.let {
                                spillToStagedFiles(attachments, uploadSourcesDirectory(appContext.cacheDir), it)
                            }
                        }
                    }.getOrNull()
                done(spilled)
            }
        }
    }

/**
 * The same items with each in-memory body moved into a private snapshot under [directory], exactly as send
 * preparation stages a large pick: the draft body it replaces is remembered first, so admission still
 * recognizes the draft's original. Null, with every snapshot it wrote deleted, when the send would not fit one
 * native file batch, the disk lacks room for the snapshots plus MDK's copy, or a write fails. Call off Main.
 */
internal fun spillToStagedFiles(
    attachments: List<PendingAttachment>,
    directory: File,
    batchCiphertextBytes: Long,
    usableBytes: Long = usableSpaceFor(directory),
): List<PendingAttachment>? {
    if (!fileUploadFits(attachments, batchCiphertextBytes, usableBytes)) return null
    val written = mutableListOf<StagedUploadSource>()
    try {
        // Lazily, so the first failed write stops the spill before it stages anything else.
        val spilled =
            attachments
                .asSequence()
                .map { attachment ->
                    val bytes = attachment.inMemoryBytes ?: return@map attachment
                    val read = readStagedDocument(directory, bytes.size.toLong()) { bytes.inputStream() }
                    val source = (read as? StagedDocumentRead.Success)?.source ?: return@map null
                    written += source
                    attachment.rememberingNativeDraftBody().copy(plaintextBytes = ByteArray(0), sourceFile = source)
                }.takeWhile { it != null }
                .filterNotNull()
                .toList()
        val complete = spilled.size == attachments.size
        if (complete) written.clear()
        return spilled.takeIf { complete }
    } finally {
        written.forEach(StagedUploadSource::closeQuietly)
    }
}
