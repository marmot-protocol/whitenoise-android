package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded coordinator-owned removal and pending-to-confirmed rebind fences, accessed strictly while holding the
 * owning [AttachmentHandoffCoordinator]'s state lock.
 */
internal class AttachmentHandoffFences {
    private val removalFenceSequence = AtomicLong()
    private val removalFences = ArrayDeque<RemovedHandoffFence>()
    private val groupRemovalFences = ArrayDeque<RemovedGroupHandoffFence>()
    private val reboundMessages = LinkedHashMap<String, ReboundHandoffTarget>()

    /** Returns the current monotonically increasing coordinator removal generation. */
    fun currentRemovalGeneration(): Long = removalFenceSequence.get()

    /** Records a bounded coordinator-owned group removal fence for ([accountRef], [normalizedGroupId]). */
    fun recordGroupRemoval(
        accountRef: String,
        normalizedGroupId: String,
    ) {
        val generation = removalFenceSequence.incrementAndGet()
        if (groupRemovalFences.size >= MAX_COORDINATOR_REMOVAL_FENCES) groupRemovalFences.removeFirst()
        groupRemovalFences.addLast(RemovedGroupHandoffFence(generation, accountRef, normalizedGroupId))
    }

    /** Records a bounded coordinator-owned removal fence for [accountRef] and returns its generation. */
    fun recordRemoval(
        accountRef: String,
        removedIds: Set<String>,
        removedHashes: Set<String>,
    ): Long {
        val generation = removalFenceSequence.incrementAndGet()
        if (removalFences.size >= MAX_COORDINATOR_REMOVAL_FENCES) removalFences.removeFirst()
        removalFences.addLast(RemovedHandoffFence(generation, accountRef, removedIds, removedHashes))
        return generation
    }

    /** Records a bounded pending-to-confirmed message rebind entry. */
    fun recordRebind(
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ) {
        if (reboundMessages.size >= MAX_COORDINATOR_REBINDS && tempKey !in reboundMessages) {
            val oldest = reboundMessages.keys.firstOrNull()
            if (oldest != null) reboundMessages.remove(oldest)
        }
        reboundMessages[tempKey] = ReboundHandoffTarget(confirmed, hashes)
    }

    /** Applies any previously recorded rebind to [inFlight]. */
    fun applyRecordedRebind(inFlight: InFlightHandoffControl) {
        val msgKey = inFlight.messageIdHex?.trim()?.lowercase(Locale.ROOT)
        val srcKey = inFlight.sourceMessageIdHex?.trim()?.lowercase(Locale.ROOT)
        val rebind = msgKey?.let(reboundMessages::get) ?: srcKey?.let(reboundMessages::get) ?: return
        val matchKey = if (msgKey != null && reboundMessages.containsKey(msgKey)) msgKey else srcKey!!
        applyRebindToInFlight(inFlight, matchKey, rebind.confirmedMessageIdHex, rebind.ciphertextSha256ByIndex)
    }

    /** Applies one rebind to matching in-flight acquisitions, cancelling any whose confirmed target was removed. */
    fun rebindInFlightAcquisitions(
        inFlightAcquisitions: Iterable<InFlightHandoffControl>,
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ) {
        inFlightAcquisitions.forEach { inFlight ->
            applyRebindToInFlight(inFlight, tempKey, confirmed, hashes)
        }
    }

    /** Rebinds matching tracked handles in place and returns any whose confirmed identity is already removed. */
    fun rebindTrackedHandles(
        trackedHandles: MutableMap<String, TrackedHandoff>,
        registry: AttachmentHandoffRegistry,
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ): List<RegisteredAttachmentHandoff> {
        val retiredRemoved = mutableListOf<RegisteredAttachmentHandoff>()
        val iterator = trackedHandles.entries.iterator()
        while (iterator.hasNext()) {
            val (token, tracked) = iterator.next()
            val current = tracked.entry
            val matchesMessage = current.messageIdHex?.equals(tempKey, ignoreCase = true) == true
            val matchesSource = current.sourceMessageIdHex?.equals(tempKey, ignoreCase = true) == true
            if (!matchesMessage && !matchesSource) continue
            val boundHash =
                current.ciphertextSha256 ?: hashes.getOrNull(current.attachmentIndex) ?: hashes.singleOrNull()
            val updatedMsg = if (matchesMessage) confirmed else current.messageIdHex
            val updatedSrc = if (matchesSource) confirmed else current.sourceMessageIdHex
            val updated =
                current.copy(
                    messageIdHex = updatedMsg,
                    sourceMessageIdHex = updatedSrc,
                    ciphertextSha256 = boundHash,
                )
            val alreadyRemoved =
                AttachmentCachePublication.hasExactMessageRemoval(confirmed, boundHash) ||
                    hasMatchingRemoval(current.accountRef, updatedMsg, updatedSrc, boundHash, 0L)
            if (alreadyRemoved) {
                iterator.remove()
                registry.unregister(token)
                retiredRemoved += updated
            } else {
                tracked.entry = updated
                registry.updateIdentity(token, updated.messageIdHex, updated.sourceMessageIdHex, boundHash)
            }
        }
        return retiredRemoved
    }

    /** True if a coordinator group-removal fence newer than [sinceGeneration] matches ([accountRef], [groupIdHex]). */
    fun hasMatchingGroupRemoval(
        accountRef: String,
        groupIdHex: String?,
        sinceGeneration: Long,
    ): Boolean {
        val normalized = groupIdHex?.trim()?.lowercase(Locale.ROOT) ?: return false
        return groupRemovalFences.any { fence ->
            fence.generation > sinceGeneration &&
                fence.accountRef == accountRef &&
                fence.groupIdHex == normalized
        }
    }

    /** True if a coordinator removal fence newer than [sinceGeneration] matches the target. */
    fun hasMatchingRemoval(
        accountRef: String,
        messageIdHex: String?,
        sourceMessageIdHex: String?,
        ciphertextSha256: String?,
        sinceGeneration: Long,
    ): Boolean =
        removalFences.any { fence ->
            fence.generation > sinceGeneration &&
                fence.accountRef == accountRef &&
                matchesRemovedHandoffTarget(
                    messageIdHex,
                    sourceMessageIdHex,
                    ciphertextSha256,
                    fence.removedIds,
                    fence.removedHashes,
                )
        }

    /** Applies one rebind to [inFlight] and cancels it if the confirmed identity was already removed. */
    private fun applyRebindToInFlight(
        inFlight: InFlightHandoffControl,
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ) {
        val matchesMsg = inFlight.messageIdHex?.equals(tempKey, ignoreCase = true) == true
        val matchesSrc = inFlight.sourceMessageIdHex?.equals(tempKey, ignoreCase = true) == true
        if (!matchesMsg && !matchesSrc) return
        val boundHash =
            inFlight.ciphertextSha256 ?: hashes.getOrNull(inFlight.attachmentIndex) ?: hashes.singleOrNull()
        if (matchesMsg) inFlight.messageIdHex = confirmed
        if (matchesSrc) inFlight.sourceMessageIdHex = confirmed
        inFlight.ciphertextSha256 = boundHash
        inFlight.rebound = true
        val removed =
            AttachmentCachePublication.hasExactMessageRemoval(confirmed, boundHash) ||
                hasMatchingRemoval(
                    inFlight.accountRef,
                    inFlight.messageIdHex,
                    inFlight.sourceMessageIdHex,
                    boundHash,
                    0L,
                )
        if (removed) inFlight.cancel()
    }
}

/** Selects and removes the oldest prior dispatched handles exceeding byte or lease-count bounds under lock. */
internal fun selectDispatchedEvictionsLocked(
    trackedHandles: MutableMap<String, TrackedHandoff>,
    registry: AttachmentHandoffRegistry,
    protectedTokens: Set<String>,
    maxDispatchedBytes: Long,
    maxDispatchedLeases: Int,
): List<RegisteredAttachmentHandoff> {
    val dispatched = trackedHandles.values.filter { it.dispatched }.sortedBy { it.dispatchSeq }
    var totalBytes = dispatched.sumOf { it.entry.byteCount }
    var totalCount = dispatched.size
    val evictable = dispatched.filter { it.entry.token !in protectedTokens }
    val evicted = mutableListOf<RegisteredAttachmentHandoff>()
    for (candidate in evictable) {
        if (totalBytes <= maxDispatchedBytes && totalCount <= maxDispatchedLeases) break
        trackedHandles.remove(candidate.entry.token)
        registry.unregister(candidate.entry.token)
        evicted += candidate.entry
        totalBytes = (totalBytes - candidate.entry.byteCount).coerceAtLeast(0L)
        totalCount -= 1
    }
    return evicted
}

/** Removes and unregisters every tracked handle matching [match] while holding the coordinator lock. */
internal fun removeTrackedHandlesLocked(
    trackedHandles: MutableMap<String, TrackedHandoff>,
    registry: AttachmentHandoffRegistry,
    openedBefore: Long = Long.MAX_VALUE,
    match: (RegisteredAttachmentHandoff) -> Boolean,
): List<RegisteredAttachmentHandoff> {
    val removed = mutableListOf<RegisteredAttachmentHandoff>()
    val iterator = trackedHandles.entries.iterator()
    while (iterator.hasNext()) {
        val (token, tracked) = iterator.next()
        if (tracked.removalGeneration < openedBefore && match(tracked.entry)) {
            iterator.remove()
            registry.unregister(token)
            removed += tracked.entry
        }
    }
    return removed
}
