package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.media.SharedPlaintextWrite
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.loadTarget
import dev.ipf.whitenoise.android.media.recordSharedMediaMessageFile
import dev.ipf.whitenoise.android.media.retryAfterAttachmentCleanup
import dev.ipf.whitenoise.android.media.scheduleSharedFileCleanup
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

private val documentMaterializations = SingleFlight<String, File>()
private val documentGrantNamespace = UUID.randomUUID()

/**
 * Materialize a general document once into the bounded shared-media cache.
 * Opening and saving both reuse this complete artifact, avoiding a second
 * multi-megabyte byte-array-to-file copy after an attachment was downloaded.
 */
@VisibleForTesting
@Suppress("MissingUseCall") // materializeDocumentAttachmentSource closes the returned AttachmentPlaintext.
internal suspend fun materializeDocumentAttachment(
    context: Context,
    accountRef: String,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    resolveBytes: suspend () -> ByteArray,
): File =
    materializeDocumentAttachmentSource(context, accountRef, messageIdHex, attachmentIndex, reference) {
        AttachmentPlaintext.Bytes(resolveBytes())
    }

/**
 * Publishes a closeable document source and reuses a complete stable viewer file. A cleanup that did not remove this
 * attachment restarts the load once; without [ownership] that cannot be told, so the load fails.
 */
@Suppress("LongParameterList")
internal suspend fun materializeDocumentAttachmentSource(
    context: Context,
    accountRef: String,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    requireVerification: Boolean = false,
    resolveVerification: (suspend () -> AttachmentLocalAssetFfi?)? = null,
    ownership: SharedMediaOwnership? = null,
    resolveSource: suspend () -> AttachmentPlaintext,
): File {
    // Captured once, so an account wipe while a cleanup is awaited still ends the load.
    val writeGeneration = captureSharedPlaintextWrite(accountRef)
    val targets = listOfNotNull(ownership?.loadTarget(messageIdHex, attachmentIndex, reference.ciphertextSha256))
    return retryAfterAttachmentCleanup(accountRef, targets) {
        materializeCurrentDocument(
            context = context,
            accountRef = accountRef,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            requireVerification = requireVerification,
            resolveVerification = resolveVerification,
            ownership = ownership,
            writeGeneration = writeGeneration,
            resolveSource = resolveSource,
        )
    }
}

/** Loads the document under the body token that is current now. */
@Suppress("LongParameterList")
private suspend fun materializeCurrentDocument(
    context: Context,
    accountRef: String,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    requireVerification: Boolean,
    resolveVerification: (suspend () -> AttachmentLocalAssetFfi?)?,
    ownership: SharedMediaOwnership?,
    writeGeneration: SharedPlaintextWrite,
    resolveSource: suspend () -> AttachmentPlaintext,
): File {
    val bodyToken =
        AttachmentBodyFence.capture(accountRef)
            ?: throw AttachmentBodyRetiredException("attachment cleanup is in progress")
    val file =
        withContext(Dispatchers.IO) {
            documentAttachmentCacheFile(
                context = context,
                accountRef = accountRef,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = reference,
                writeGeneration = writeGeneration,
                bodyToken = bodyToken,
            )
        }
    val attachmentKey =
        AttachmentCachePublication.attachmentKey(messageIdHex, attachmentIndex, reference.sourceEpoch)
    val flightKey = documentMaterializationFlightKey(file, requireVerification)
    return documentMaterializations.run(flightKey) {
        withContext(Dispatchers.IO) {
            val permit =
                AttachmentCachePublication.capturePermit(attachmentKey, reference.ciphertextSha256)
                    ?: documentIo("attachment cache publication unavailable")
            val metadata = if (requireVerification) resolveVerification?.invoke() else null
            val existing =
                withSharedPlaintextWrite(writeGeneration) {
                    // Removal may have purged the file while we checked its verdict. Do not start a new download.
                    requireCurrentDocumentBody(bodyToken)
                    ensureViewerCurrent(attachmentKey, permit)
                    val candidate = if (requireVerification) file.verifiedViewer(metadata) else file
                    validatedAttachmentCacheFile(candidate)?.also {
                        scheduleSharedFileCleanup(context)
                    }
                }
            existing ?: publishNewDocumentArtifact(
                context = context,
                file = file,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = reference,
                requireVerification = requireVerification,
                ownership = ownership,
                writeGeneration = writeGeneration,
                attachmentKey = attachmentKey,
                permit = permit,
                bodyToken = bodyToken,
                resolveSource = resolveSource,
            )
        }
    }
}

/** Writes and indexes a newly resolved document copy under both the write and body fences. */
@Suppress("LongParameterList")
private suspend fun publishNewDocumentArtifact(
    context: Context,
    file: File,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    requireVerification: Boolean,
    ownership: SharedMediaOwnership?,
    writeGeneration: SharedPlaintextWrite,
    attachmentKey: String,
    permit: AttachmentCachePublication.Permit,
    bodyToken: AttachmentBodyFence.Token,
    resolveSource: suspend () -> AttachmentPlaintext,
): File =
    resolveSource().use { source ->
        val artifact = file.forVerifiedDocument(source.requireDocumentVerification(requireVerification))
        withSharedPlaintextWrite(writeGeneration) {
            // Resolve first. A slow download may outlive every previous cleanup job.
            // Arm under the publication lock so the worker cannot miss this file, even
            // during a long copy, and a failed enqueue cannot leave new plaintext.
            scheduleSharedFileCleanup(context)
            requireCurrentDocumentBody(bodyToken)
            ensureViewerCurrent(attachmentKey, permit)
            validatedAttachmentCacheFile(artifact)?.takeIf { it.length() == source.size }?.let {
                return@withSharedPlaintextWrite it
            }
            val published =
                AttachmentCachePublication.publishSourceWithPermit(
                    attachmentKey,
                    artifact,
                    source,
                    permit,
                    bodyToken,
                    ownership?.accountRef,
                )
            if (!published) {
                requireCurrentDocumentBody(bodyToken)
                documentIo("attachment cache publication aborted")
            }
            SharedAttachmentLinks.forget(artifact)
            recordSharedMediaMessageFile(
                context = context,
                file = artifact,
                messageIdHex = messageIdHex,
                ciphertextSha256 = reference.ciphertextSha256,
                attachmentIndex = attachmentIndex,
                messageFenceGeneration = permit.messageGeneration,
                ownership = ownership,
                bodyToken = bodyToken,
            )
            artifact
        }
    }

/** Requires verified attachment metadata whenever the document opener enforces verification. */
private fun AttachmentPlaintext.requireDocumentVerification(requireVerification: Boolean) =
    if (requireVerification && verification == null) {
        documentIo("attachment verification unavailable")
    } else {
        verification
    }

/** Derives a grant-isolated filename scoped to process namespace, write generation, and body generation. */
@Suppress("LongParameterList")
private fun documentAttachmentCacheFile(
    context: Context,
    accountRef: String,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    writeGeneration: SharedPlaintextWrite,
    bodyToken: AttachmentBodyFence.Token,
): File {
    // A surviving OS grant to a previously evicted file cannot regain access when it is staged after a wipe or restart.
    val digestInput =
        (
            "$documentGrantNamespace\u0000$writeGeneration\u0000${bodyToken.generation}\u0000" +
                "$messageIdHex\u0000$attachmentIndex\u0000${reference.plaintextSha256}\u0000" +
                "${reference.ciphertextSha256}\u0000${reference.sourceEpoch}"
        ).toByteArray()
    val digest =
        MessageDigest
            .getInstance("SHA-256")
            .digest(digestInput)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    val extension = documentAttachmentExtension(reference.fileName, reference.mediaType)
    return File(
        File(context.cacheDir, MediaCacheDirs.SHARED),
        "${sharedPlaintextPrefix(context, accountRef)}document_$digest.$extension",
    )
}

/** Normalizes the cached filename extension so active-content extensions stay inert. */
private fun documentAttachmentExtension(
    fileName: String,
    mediaType: String,
): String = inertDocumentExtension(documentHandoffExtension(fileName, mediaType), mediaType)

/** Rejects an admitted document reader after body eviction, before it can reuse or publish a viewer copy. */
private fun requireCurrentDocumentBody(token: AttachmentBodyFence.Token) {
    if (!AttachmentBodyFence.isCurrent(token)) throw AttachmentBodyRetiredException("attachment body was removed")
}

/** Raises a document materialization I/O error. */
private fun documentIo(message: String): Nothing = throw IOException(message)
