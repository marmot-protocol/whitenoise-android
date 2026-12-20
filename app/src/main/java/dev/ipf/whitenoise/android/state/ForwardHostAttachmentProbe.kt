@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardMediaNeedsLocalBytes
import dev.ipf.whitenoise.android.core.isLocalRetainedForwardCandidate
import dev.ipf.whitenoise.android.media.DiskByteCachePresence
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local-bytes attachment slots on a media forward payload whose availability must be confirmed locally. */
internal fun ForwardMessagePayload.Media.localForwardSlots(): List<ForwardLocalAttachmentSlot> =
    attachments.mapNotNull { attachment ->
        ForwardLocalAttachmentSlot(sourceMessageIdHex, attachment.attachmentIndex)
            .takeIf { attachment.isLocalOnly }
    }

/** Subset of [localForwardSlots] that lack a parsed remote descriptor and require owner-scoped native retention. */
internal fun ForwardMessagePayload.Media.nativeOnlyForwardSlots(): Set<ForwardLocalAttachmentSlot> =
    attachments.mapNotNullTo(mutableSetOf()) { attachment ->
        ForwardLocalAttachmentSlot(sourceMessageIdHex, attachment.attachmentIndex)
            .takeIf { !attachment.allowsHostCache }
    }

/** Maps each payload's display message ID to its carried native source message ID when available. */
internal fun Collection<ForwardMessagePayload.Media>.nativeSourceMessageIdsByMessage(): Map<String, String> =
    buildMap {
        for (payload in this@nativeSourceMessageIdsByMessage) {
            val nativeSourceId = payload.attachments.firstNotNullOfOrNull { it.nativeSourceMessageIdHex }
            if (nativeSourceId != null) put(payload.sourceMessageIdHex, nativeSourceId)
        }
    }

/** Attachment indices on [MessageAttachmentSet] whose forwarding depends on local bytes rather than locators. */
internal fun MessageAttachmentSet.forwardLocalCandidateIndices(): List<Int> =
    buildList {
        accepted.forEach { entry ->
            if (forwardMediaNeedsLocalBytes(entry.value)) add(entry.index)
        }
        rejected.forEach { entry ->
            if (isLocalRetainedForwardCandidate(entry.value)) add(entry.index)
        }
    }.sorted()

/** Rejected attachment indices on [MessageAttachmentSet] eligible solely as owner-scoped native-retained sources. */
internal fun MessageAttachmentSet.nativeOnlyForwardCandidateIndices(): Set<Int> =
    rejected.mapNotNullTo(mutableSetOf()) { entry ->
        entry.index.takeIf { isLocalRetainedForwardCandidate(entry.value) }
    }

/** Indices on [item] whose forward eligibility depends on local bytes rather than remote locators. */
internal fun ConversationController.forwardLocalCandidateIndices(item: TimelineMessage): List<Int> =
    attachmentSetFor(item)
        .forwardLocalCandidateIndices()

/** Rejected indices on [item] whose forwarding relies exclusively on owner-scoped native retention. */
internal fun ConversationController.forwardNativeOnlyCandidateIndices(item: TimelineMessage): Set<Int> =
    attachmentSetFor(item).nativeOnlyForwardCandidateIndices()

/** Result of hydrated host-cache checks separating absent slots from unresolved startup-read envelopes. */
internal class HydratedHostProbeResult(
    val stillMissing: List<ForwardLocalAttachmentSlot>,
    val unresolvedSlots: Set<ForwardLocalAttachmentSlot>,
)

/** Checks L1 and hydrated L2 host cache presence without turning unresolved startup reads into misses. */
internal suspend fun WhiteNoiseAppState.probeHostCache(request: AttachmentTransferRequest): DiskByteCachePresence {
    val cacheKey = request.run { mediaCacheKey(accountRef, groupIdHex, messageIdHex, attachmentIndex) }
    val inMemory = withContext(Dispatchers.Main.immediate) { cachedMediaPlaintext(cacheKey) != null }
    if (inMemory) return DiskByteCachePresence.Present
    val diskPresence =
        withContext(Dispatchers.IO) {
            outgoingAttachmentCachePublications.await(cacheKey)
            diskMediaCache.presenceAfterHydration(cacheKey)
        }
    return when {
        diskPresence == DiskByteCachePresence.Present -> DiskByteCachePresence.Present
        withContext(Dispatchers.Main.immediate) { cachedMediaPlaintext(cacheKey) != null } ->
            DiskByteCachePresence.Present
        else -> diskPresence
    }
}

/** Hydrates host disk availability for [slots] off-main, tracking any transiently unresolved host entries. */
internal suspend fun ConversationController.probeHydratedHostSlots(
    account: String,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    available: MutableSet<ForwardLocalAttachmentSlot>,
): HydratedHostProbeResult {
    val stillMissing = mutableListOf<ForwardLocalAttachmentSlot>()
    val unresolved = mutableSetOf<ForwardLocalAttachmentSlot>()
    for (slot in slots) {
        val request =
            AttachmentTransferRequest(
                accountRef = account,
                groupIdHex = groupIdHex,
                messageIdHex = slot.messageIdHex,
                attachmentIndex = slot.attachmentIndex,
                sourceMessageIdHex = nativeAttachmentSourceId(slot.messageIdHex),
            )
        val presence =
            runCatchingCancellable { appState.probeHostCache(request) }
                .getOrDefault(DiskByteCachePresence.Unresolved)
        when (presence) {
            DiskByteCachePresence.Present -> available += slot
            DiskByteCachePresence.Absent -> stillMissing += slot
            DiskByteCachePresence.Unresolved -> {
                stillMissing += slot
                unresolved += slot
            }
        }
    }
    return HydratedHostProbeResult(stillMissing, unresolved)
}
