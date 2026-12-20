package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi

/** Returns the native target for an accepted or rejected history row whose message, source and index agree. */
@Suppress("ReturnCount")
internal fun AttachmentEntryFfi.matchingAttachmentTarget(request: AttachmentTransferRequest): NativeAttachmentTarget? {
    if (!messageIdHex.equals(request.messageIdHex, ignoreCase = true)) return null
    if (
        request.sourceMessageIdHex != null &&
        !sourceMessageIdHex.equals(request.sourceMessageIdHex, ignoreCase = true)
    ) {
        return null
    }
    val index =
        when (val outcome = attachment) {
            is MediaAttachmentOutcomeFfi.Accepted -> outcome.attachmentIndex.toInt()
            is MediaAttachmentOutcomeFfi.Rejected -> outcome.attachmentIndex.toInt()
        }
    if (index != request.attachmentIndex) return null
    return NativeAttachmentTarget(messageIdHex, sourceMessageIdHex, index)
}

/**
 * Searches one stable native history generation for an accepted or rejected slot's target identity.
 */
internal suspend fun WhiteNoiseAppState.findNativeAttachmentTarget(
    request: AttachmentTransferRequest,
    restartBudget: Int = 1,
): NativeAttachmentTarget? =
    scanNativeAttachmentHistory(request.accountRef, request.groupIdHex, restartBudget, finish = { null }) {
        { entries -> entries.firstNotNullOfOrNull { it.matchingAttachmentTarget(request) } }
    }

/**
 * Resolves multiple attachment targets (accepted or rejected) in one stable native history scan.
 * Returns null when history kept changing past [restartBudget].
 */
internal suspend fun WhiteNoiseAppState.findNativeAttachmentTargets(
    accountRef: String,
    groupIdHex: String,
    requests: List<AttachmentTransferRequest>,
    restartBudget: Int = 1,
): Map<AttachmentTransferRequest, NativeAttachmentTarget>? {
    if (requests.isEmpty()) return emptyMap()
    val distinct = requests.distinct()
    var found = linkedMapOf<AttachmentTransferRequest, NativeAttachmentTarget>()
    return scanNativeAttachmentHistory(accountRef, groupIdHex, restartBudget, finish = { found.toMap() }) {
        found = linkedMapOf()
        val visit: (List<AttachmentEntryFfi>) -> Map<AttachmentTransferRequest, NativeAttachmentTarget>? =
            { entries ->
                for (request in distinct) {
                    if (request !in found) {
                        entries.firstNotNullOfOrNull { it.matchingAttachmentTarget(request) }?.let {
                            found[request] = it
                        }
                    }
                }
                found.toMap().takeIf { it.size == distinct.size }
            }
        visit
    }
}
