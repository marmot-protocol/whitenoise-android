package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class RecordingForwardTransport(
    private val failUploadOnceFor: MutableSet<String> = mutableSetOf(),
    private val stallUploadOnceFor: MutableSet<String> = mutableSetOf(),
    /** Destinations whose message at [scriptedMessageIndex] behaves once like a given MDK admission outcome. */
    private val scriptedOutcomeOnce: MutableMap<String, ScriptedAdmission> = mutableMapOf(),
    private val scriptedMessageIndex: Int = 1,
    private val uploadGate: CompletableDeferred<Unit>? = null,
    private val uploadGates: ArrayDeque<CompletableDeferred<Unit>> = ArrayDeque(),
    /** Destinations whose every upload waits on their own gate, ahead of the shared gates. */
    private val uploadGateFor: Map<String, CompletableDeferred<Unit>> = emptyMap(),
    private val publishGate: CompletableDeferred<Unit>? = null,
    private val materializeGate: CompletableDeferred<Unit>? = null,
    private val materializeGates: ArrayDeque<CompletableDeferred<Unit>> = ArrayDeque(),
    private val failMaterializationCleanup: Boolean = false,
    private val onMaterializationCleanup: () -> Unit = {},
    private val failMaterializeOnCall: Int? = null,
    private val materializedByteCount: Int = 1,
    private val materializedBytes: ByteArray? = null,
    private val onUpload: () -> Unit = {},
) : ForwardTransport {
    val materializedIndices = mutableListOf<Int>()
    val uploadTargets = mutableListOf<String>()
    val publishStartIndices = mutableListOf<Int>()

    /** MDK's token ledger: one status per admitted token, as `localSendStatus` would report it. */
    val tokenStatuses = mutableMapOf<String, LocalSendStatusFfi>()

    /** Tokens admitted while their message was held at Queued, which [releaseQueued] hands to the engine. */
    private val heldQueued = mutableSetOf<String>()

    /** Tokens whose admission stalled past the deadline and that [landStalledAdmissions] lets land later. */
    private val stalledAdmissions = mutableListOf<Triple<String, Int, String>>()

    /** Every rejected message, as (destination, message index), each of which left a failed bubble. */
    val rejected = mutableListOf<Pair<String, Int>>()

    /** Reference hashes encrypted at an epoch the destination has left, which MDK refuses to admit again. */
    private val staleReferenceHashes = mutableSetOf<String>()

    /** Every reference hash uploaded to each destination, all of which an epoch change there makes stale. */
    private val uploadedHashesByTarget = mutableMapOf<String, MutableSet<String>>()

    /** Hands every message held at Queued to the engine, as MDK's account worker eventually does. */
    fun releaseQueued() {
        heldQueued.forEach { token -> tokenStatuses[token] = LocalSendStatusFfi.EngineOwned("11".repeat(32)) }
        heldQueued.clear()
    }

    /** Lets admissions that outlived their wait land after all, the way MDK finishes them in the background. */
    fun landStalledAdmissions() {
        stalledAdmissions.forEach { (target, index, token) ->
            tokenStatuses[token] = LocalSendStatusFfi.EngineOwned("11".repeat(32))
            published += target to index
        }
        stalledAdmissions.clear()
    }

    /** How many distinct messages MDK holds for [index] to [target], whatever their state. */
    fun admissionsOf(
        target: String,
        index: Int,
    ): Int = published.count { it == target to index } + rejected.count { it == target to index }

    val published = mutableListOf<Pair<String, Int>>()

    /** Every client token the session supplied, as (destination, message index, token), in admission order. */
    val admissionTokens = mutableListOf<Triple<String, Int, String>>()

    /** The tokens supplied for message [index] across every destination and attempt, in order. */
    fun tokensForMessage(index: Int): List<String> =
        admissionTokens
            .filter { it.second == index }
            .map { it.third }

    val publishedMediaHashes = mutableMapOf<String, List<String>>()
    val publishedMediaCaptions = mutableMapOf<String, List<String?>>()
    val publishedMediaFileNames = mutableMapOf<String, List<String>>()
    val publishedMediaTypes = mutableMapOf<String, List<String>>()
    var cancelledMaterializations = 0
    private var materializeCallCount = 0

    /** Suspends on the configured attempt gate before returning source metadata and plaintext. */
    override suspend fun materialize(
        sourceGroupIdHex: String,
        sourceMessageIdHex: String,
        source: ForwardAttachmentSource,
    ): PendingAttachment {
        materializedIndices += source.attachmentIndex
        (materializeGates.removeFirstOrNull() ?: materializeGate)?.await()
        materializeCallCount += 1
        if (materializeCallCount == failMaterializeOnCall) error("materialize failed")
        return PendingAttachment(
            plaintextBytes =
                materializedBytes
                    ?: ByteArray(materializedByteCount) { source.attachmentIndex.toByte() },
            mediaType = source.reference.mediaType,
            fileName = source.reference.fileName,
            dim = source.reference.dim,
            thumbhash = source.reference.thumbhash,
        )
    }

    /** Records the session's request to discard transport work that exceeded its preparation lifetime. */
    override fun cancelStalledMaterialization() {
        cancelledMaterializations += 1
        onMaterializationCleanup()
        if (failMaterializationCleanup) error("cleanup failed")
    }

    /**
     * Records the upload and waits on its per-attempt gate, then fails or never starts once per chosen target, or
     * uploads.
     */
    override suspend fun upload(
        targetGroupIdHex: String,
        message: PreparedForwardMessage.Media,
    ): List<MediaAttachmentReferenceFfi> {
        uploadTargets += targetGroupIdHex
        onUpload()
        uploadGateFor[targetGroupIdHex]?.await()
        (uploadGates.removeFirstOrNull() ?: uploadGate)?.await()
        if (failUploadOnceFor.remove(targetGroupIdHex)) error("upload failed")
        if (stallUploadOnceFor.remove(targetGroupIdHex)) throw ForwardUploadStalledException(null)
        // Each upload encrypts afresh, so a re-upload yields references distinct from any earlier, stale ones.
        val uploadNumber = uploadTargets.size
        return message.attachments
            .mapIndexed { index, attachment ->
                forwardTestReference(
                    fileName = attachment.fileName,
                    hashPrefix = "$targetGroupIdHex-$index-u$uploadNumber",
                )
            }.also { references ->
                uploadedHashesByTarget.getOrPut(targetGroupIdHex) { mutableSetOf() } +=
                    references.map(MediaAttachmentReferenceFfi::ciphertextSha256)
            }
    }

    /**
     * Waits on the publish gate, then publishes each message through the production [admitForwardPublish]
     * against this transport's token ledger, so session tests exercise the real admission, handoff and
     * no-duplicate rules rather than exceptions thrown by a fake.
     */
    override suspend fun publishBatch(
        targetGroupIdHex: String,
        messages: List<PreparedForwardMessage>,
        uploadedReferences: Map<Int, List<MediaAttachmentReferenceFfi>>,
        startIndex: Int,
        clientTokenFor: (messageIndex: Int) -> String,
        onBeforeMessagePublished: (messageIndex: Int) -> Unit,
        onMessagePublished: (messageIndex: Int) -> Unit,
    ) {
        publishStartIndices += startIndex
        publishGate?.await()
        for (index in startIndex until messages.size) {
            currentCoroutineContext().ensureActive()
            onBeforeMessagePublished(index)
            val token = clientTokenFor(index)
            admissionTokens += Triple(targetGroupIdHex, index, token)
            val scripted = if (index == scriptedMessageIndex) scriptedOutcomeOnce[targetGroupIdHex] else null
            admitForwardPublish(
                messageIndex = index,
                token = token,
                probe = { probeToken(token) },
                admit = {
                    admitToken(targetGroupIdHex, index, token, scripted, uploadedReferences[index].orEmpty())
                },
            )
            val message = messages[index]
            if (message is PreparedForwardMessage.Media) {
                publishedMediaHashes[targetGroupIdHex] =
                    uploadedReferences.getValue(index).map(MediaAttachmentReferenceFfi::ciphertextSha256)
                publishedMediaCaptions[targetGroupIdHex] = listOf(message.caption)
                publishedMediaFileNames[targetGroupIdHex] = message.attachments.map(PendingAttachment::fileName)
                publishedMediaTypes[targetGroupIdHex] = message.attachments.map(PendingAttachment::mediaType)
            }
            onMessagePublished(index)
        }
    }

    /** Reads a token the way `localSendStatus` does. */
    private fun probeToken(token: String): LocalSendStatusFfi? = tokenStatuses[token]

    /**
     * Admits a token as MDK would: an owned token returns its existing identity without a new message, a fresh
     * one creates exactly one, and the scripted outcome for this destination's scripted message applies once.
     */
    @Suppress("LongMethod")
    private suspend fun admitToken(
        target: String,
        index: Int,
        token: String,
        scripted: ScriptedAdmission?,
        references: List<MediaAttachmentReferenceFfi>,
    ): LocalSendAcceptanceFfi {
        val acceptance = LocalSendAcceptanceFfi(clientToken = token, messageIdHex = "message-$token")
        if (tokenStatuses[token] != null) return acceptance
        val hashes = references.map(MediaAttachmentReferenceFfi::ciphertextSha256)
        if (hashes.any(staleReferenceHashes::contains)) throw staleEpochRefusal()
        if (scripted != null) scriptedOutcomeOnce.remove(target)
        when (scripted) {
            ScriptedAdmission.FailBeforeAdmission -> error("admission refused before it was stored")
            ScriptedAdmission.StallAdmission -> {
                stalledAdmissions += Triple(target, index, token)
                awaitCancellation()
            }
            ScriptedAdmission.HoldQueued -> {
                tokenStatuses[token] = LocalSendStatusFfi.Queued("11".repeat(32))
                heldQueued += token
                published += target to index
            }
            ScriptedAdmission.RejectWhileQueued -> {
                tokenStatuses[token] = LocalSendStatusFfi.Queued("11".repeat(32))
                rejected += target to index
                // The account worker drains it and fails validation after an epoch change, so every reference
                // uploaded to this destination before it is stale from now on.
                tokenStatuses[token] = LocalSendStatusFfi.Rejected
                staleReferenceHashes += uploadedHashesByTarget[target].orEmpty()
            }
            ScriptedAdmission.RefuseStaleEpoch -> {
                staleReferenceHashes += uploadedHashesByTarget[target].orEmpty()
                throw staleEpochRefusal()
            }
            null -> {
                tokenStatuses[token] = LocalSendStatusFfi.EngineOwned("11".repeat(32))
                published += target to index
            }
        }
        return acceptance
    }
}

/** One scripted MDK admission outcome for a destination's scripted message. */
internal enum class ScriptedAdmission {
    /** The admission call fails and nothing is stored. */
    FailBeforeAdmission,

    /** The admission call never returns within the deadline; [RecordingForwardTransport.landStalledAdmissions]. */
    StallAdmission,

    /** Admitted, but held at Queued until [RecordingForwardTransport.releaseQueued]. */
    HoldQueued,

    /** Admitted and queued, then rejected when the account worker drains it; its references are stale after. */
    RejectWhileQueued,

    /** Refused synchronously at admission because its references were encrypted at an epoch the group left. */
    RefuseStaleEpoch,
}

/** Builds a complete encrypted-media reference while allowing tests to retain the source MIME type. */
internal fun forwardTestReference(
    fileName: String,
    hashPrefix: String,
    sourceEpoch: ULong = 7uL,
    mediaType: String = "application/octet-stream",
) = MediaAttachmentReferenceFfi(
    locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$hashPrefix")),
    ciphertextSha256 = "$hashPrefix-${"a".repeat(64)}",
    plaintextSha256 = "b".repeat(64),
    nonceHex = "c".repeat(24),
    fileName = fileName,
    mediaType = mediaType,
    version = EncryptedMediaVersionFfi.V1,
    sourceEpoch = sourceEpoch,
    dim = null,
    thumbhash = null,
)

/** MDK's synchronous refusal of a media reference encrypted at an epoch the destination has left. */
private fun staleEpochRefusal() = MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
