package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentLoadTarget
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.loadTarget
import dev.ipf.whitenoise.android.media.retryAfterAttachmentCleanup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import dev.ipf.whitenoise.android.state.nativeAttachmentSourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Returns the conversation's owning account or cancels outbound staging cleanly when unavailable. */
internal fun ConversationController.requireShareAccountRef(): String {
    val account = conversationAccountRef
    return account ?: cancelStagedShare("shared attachment account unavailable")
}

/** Captures the source alias before staging, including library rows that are outside the loaded timeline window. */
internal fun ConversationController.sharedAttachmentOwnership(messageIdHex: String): SharedMediaOwnership =
    SharedMediaOwnership(
        requireShareAccountRef(),
        group.groupIdHex,
        nativeAttachmentSourceId(messageIdHex) ?: messageIdHex,
    )

/** Cancels outbound staging when the owning attachment is gone. */
internal fun cancelStagedShare(reason: String): Nothing = throw CancellationException(reason)

/** Runs one staging pass, and once more if a cleanup that removed none of [sources] interrupted it. */
internal suspend fun <T> stageShareAcrossCleanup(
    accountRef: String,
    sources: List<AttachmentLoadTarget?>,
    stage: suspend (AttachmentBodyFence.Token) -> T,
): T =
    retryAfterAttachmentCleanup(
        account = accountRef,
        // An attachment without provenance cannot be checked against the removals, so its share is not repeated.
        targets = if (null in sources) emptyList() else sources.filterNotNull(),
        onRemoved = { cancelStagedShare("shared attachment was removed") },
    ) {
        stage(
            AttachmentBodyFence.capture(accountRef)
                ?: throw AttachmentBodyRetiredException("shared attachment cleanup is in progress"),
        )
    }

/** Stages [sources] as one bounded set, starting over once if a cleanup of other attachments interrupts it. */
internal suspend fun stageMessageShareStreams(
    context: Context,
    accountRef: String,
    sources: List<MessageShareAttachmentSource>,
    acquireHandoff: (suspend (MessageShareAttachmentSource) -> OwnedAttachmentHandoff?)? = null,
    resolveSource: suspend (MessageShareAttachmentSource) -> AttachmentPlaintext,
): StagedMessageShareStreams {
    if (sources.isEmpty()) return StagedMessageShareStreams(emptyList(), emptyList())
    // Captured once, so an account wipe or a message purge while a cleanup is awaited still ends the share.
    val writePermit = captureSharedPlaintextWrite(accountRef)
    val messageFence = AttachmentCachePublication.captureMessageFence()
    return stageShareAcrossCleanup(accountRef, sources.map { it.loadTarget() }) { bodyToken ->
        stageMessageShareStreams(
            context,
            accountRef,
            sources,
            bodyToken,
            writePermit,
            messageFence,
            acquireHandoff?.let { acquire -> { source -> acquireAcrossReset(bodyToken) { acquire(source) } } },
            resolveSource,
        )
    }
}

/**
 * Runs [acquire] for one staging pass. An account-wide reset also cancels a handoff that is still opening, which
 * would end the share without a message, so that is reported as a cleanup that retired [bodyToken].
 */
@Suppress("SuspendFunSwallowedCancellation") // The share's own cancellation is rethrown before the token is read.
private suspend fun acquireAcrossReset(
    bodyToken: AttachmentBodyFence.Token,
    acquire: suspend () -> OwnedAttachmentHandoff?,
): OwnedAttachmentHandoff? =
    try {
        acquire()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (AttachmentBodyFence.isCurrent(bodyToken)) throw cancelled
        throw AttachmentBodyRetiredException("shared attachment cleanup cancelled this handoff")
    }

/** Identifies the attachment behind [this] source by its original slot, or null when its owner is unknown. */
internal fun MessageShareAttachmentSource.loadTarget(): AttachmentLoadTarget? =
    ownership?.let { owner ->
        owner.loadTarget(messageIdHex ?: owner.sourceMessageIdHex, sourceAttachmentIndex, ciphertextSha256)
    }

/** Cancels share staging if [source] was purged, and reports a cleanup that retired [bodyToken]. */
internal fun requireShareSourceCurrent(
    messageFence: Long,
    source: MessageShareAttachmentSource,
    bodyToken: AttachmentBodyFence.Token,
) {
    if (!AttachmentCachePublication.isMessageFenceCurrent(messageFence, source.messageIdHex, source.ciphertextSha256)) {
        throw CancellationException("shared message was removed")
    }
    if (!AttachmentBodyFence.isCurrent(bodyToken)) {
        throw AttachmentBodyRetiredException("shared attachment cleanup retired this read")
    }
}
