package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi

/**
 * Evaluates media forwarding eligibility across both MarmotKit-accepted references and owner-scoped retained
 * local-only slots whose wire descriptor was rejected (such as legacy locator-less `imeta` tags).
 *
 * Remote descriptor validation stays intact: a rejected slot becomes a local-only [ForwardAttachmentSource]
 * (`reference = null`) only when its rejection kind permits local-only forwarding and [retainedLocalOnlyIndices]
 * confirms verified owner-scoped bytes in MarmotKit. Any other rejected or missing slot fails closed as
 * [ForwardBlockedReason.MalformedAttachment] so albums never silently drop siblings.
 */
@Suppress("LongParameterList", "ReturnCount") // Linear validation guards fail closed before constructing a payload.
internal fun evaluateForwardMediaEligibility(
    message: AppMessageRecordFfi,
    accepted: List<IndexedAttachment>,
    rejected: List<IndexedRejection>,
    mediaTagCount: Int,
    editedText: String?,
    cachedAttachmentIndices: Set<Int>,
    retainedLocalOnlyIndices: Set<Int>,
    nativeSourceMessageIdHex: String?,
    restrictedMediaForwardingTags: Set<String>,
): ForwardEligibility {
    if (message.tags.any { it.values.firstOrNull() in restrictedMediaForwardingTags }) {
        return ForwardEligibility.Blocked(ForwardBlockedReason.RestrictedAttachment)
    }
    val resolvedSlots =
        resolveForwardAttachmentSlots(
            messageIdHex = message.messageIdHex,
            accepted = accepted,
            rejected = rejected,
            mediaTagCount = mediaTagCount,
            cachedAttachmentIndices = cachedAttachmentIndices,
            retainedLocalOnlyIndices = retainedLocalOnlyIndices,
            nativeSourceMessageIdHex = nativeSourceMessageIdHex,
        )
    if (resolvedSlots is ResolvedForwardSlots.Blocked) {
        return ForwardEligibility.Blocked(resolvedSlots.reason)
    }
    val sources = (resolvedSlots as ResolvedForwardSlots.Ready).sources
    val caption = MessageProjector.mediaCaption(message, editedText ?: message.plaintext)
    if (caption?.let(MessageProjector::exceedsOutgoingMessageLimitTrimmed) == true) {
        return ForwardEligibility.Blocked(ForwardBlockedReason.TooLong)
    }
    return ForwardEligibility.Eligible(
        ForwardMessagePayload.Media(
            sourceGroupIdHex = message.groupIdHex,
            sourceMessageIdHex = message.messageIdHex,
            caption = caption,
            attachments = sources,
            expiresAtSeconds = message.retentionExpiresAt,
        ),
    )
}

private sealed interface ResolvedForwardSlots {
    data class Ready(
        val sources: List<ForwardAttachmentSource>,
    ) : ResolvedForwardSlots

    data class Blocked(
        val reason: ForwardBlockedReason,
    ) : ResolvedForwardSlots
}

/** Validates the complete 0..mediaTagCount-1 slot map and builds ordered [ForwardAttachmentSource] entries. */
@Suppress("LongParameterList", "ReturnCount")
private fun resolveForwardAttachmentSlots(
    messageIdHex: String,
    accepted: List<IndexedAttachment>,
    rejected: List<IndexedRejection>,
    mediaTagCount: Int,
    cachedAttachmentIndices: Set<Int>,
    retainedLocalOnlyIndices: Set<Int>,
    nativeSourceMessageIdHex: String?,
): ResolvedForwardSlots {
    if (mediaTagCount <= 0) return ResolvedForwardSlots.Blocked(ForwardBlockedReason.MalformedAttachment)
    val acceptedByIndex = accepted.associateBy { it.index }
    val rejectedByIndex = rejected.associateBy { it.index }
    val complete =
        acceptedByIndex.size == accepted.size &&
            rejectedByIndex.size == rejected.size &&
            acceptedByIndex.size + rejectedByIndex.size == mediaTagCount
    if (!complete) return ResolvedForwardSlots.Blocked(ForwardBlockedReason.MalformedAttachment)

    val sources = ArrayList<ForwardAttachmentSource>(mediaTagCount)
    var missingLocalBytes = false
    for (index in 0 until mediaTagCount) {
        val acceptedEntry = acceptedByIndex[index]
        val rejectedEntry = rejectedByIndex[index]
        val source =
            buildForwardSlotSource(
                messageIdHex = messageIdHex,
                index = index,
                acceptedEntry = acceptedEntry,
                rejectedEntry = rejectedEntry,
                retainedLocalOnlyIndices = retainedLocalOnlyIndices,
                nativeSourceMessageIdHex = nativeSourceMessageIdHex,
            ) ?: return ResolvedForwardSlots.Blocked(ForwardBlockedReason.MalformedAttachment)
        if (acceptedEntry != null &&
            forwardMediaNeedsLocalBytes(acceptedEntry.value) &&
            index !in cachedAttachmentIndices
        ) {
            missingLocalBytes = true
        }
        sources += source
    }
    return if (missingLocalBytes) {
        ResolvedForwardSlots.Blocked(ForwardBlockedReason.UnavailableAttachment)
    } else {
        ResolvedForwardSlots.Ready(sources)
    }
}

/** Builds a single [ForwardAttachmentSource] when [index] is uniquely accepted or locally retained, else null. */
@Suppress("LongParameterList")
private fun buildForwardSlotSource(
    messageIdHex: String,
    index: Int,
    acceptedEntry: IndexedAttachment?,
    rejectedEntry: IndexedRejection?,
    retainedLocalOnlyIndices: Set<Int>,
    nativeSourceMessageIdHex: String?,
): ForwardAttachmentSource? {
    val distinctNativeSource =
        nativeSourceMessageIdHex?.takeUnless { it.equals(messageIdHex, ignoreCase = true) }
    return when {
        acceptedEntry != null && rejectedEntry == null ->
            ForwardAttachmentSource(index, acceptedEntry.value, distinctNativeSource)
        acceptedEntry == null &&
            rejectedEntry != null &&
            isLocalRetainedForwardCandidate(rejectedEntry.value) &&
            index in retainedLocalOnlyIndices ->
            ForwardAttachmentSource(index, reference = null, nativeSourceMessageIdHex)
        else -> null
    }
}
