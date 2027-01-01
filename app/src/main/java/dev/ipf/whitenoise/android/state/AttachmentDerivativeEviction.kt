package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
import dev.ipf.whitenoise.android.media.purgeAttachmentPlayback
import dev.ipf.whitenoise.android.media.removeSharedAttachmentBodies
import dev.ipf.whitenoise.android.media.resetSharedAttachmentBodies
import dev.ipf.whitenoise.android.media.stopAttachmentBodyProducers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Fences publication before consulting any store. Reconciliation never waits on readers or holds: cache probes
 * miss and producers skip persistence until finally releases this account. Only checked cleanup earns a cursor.
 * A reset clears unowned encrypted originals globally; all attributable derivative stores remain account scoped.
 */
internal suspend fun WhiteNoiseAppState.evictAttachmentBodies(
    account: String,
    removals: List<AttachmentBodyRemovalFfi>?,
    current: () -> Boolean,
) {
    if (removals?.isEmpty() == true) return
    val baseIdentities = removals?.map { AttachmentRemovalIdentity.from(account, it) }
    requireRemovalSession(current)
    check(AttachmentBodyFence.beginReconciliation(account)) { "attachment cleanup already running" }
    try {
        baseIdentities?.forEach(AttachmentRemovalIdentity::recordRemoval)
        val matchedSources =
            if (baseIdentities == null) {
                emptySet()
            } else {
                withContext(Dispatchers.IO) {
                    requireRemovalSession(current)
                    displayThumbnails.storedSources().filterTo(mutableSetOf()) { source ->
                        baseIdentities.any { it.matchesSource(source) }
                    }
                }
            }
        val identities = baseIdentities?.map { it.withMatchedSources(matchedSources) }
        // A display alias found only in thumbnail provenance is removed too, so it must not be loaded again either.
        identities?.filterNot(baseIdentities.orEmpty()::contains)?.forEach(AttachmentRemovalIdentity::recordRemoval)
        stopRemovalProducers(account, identities, current)
        clearRemovalMemory(account, identities, matchedSources, current)
        withContext(Dispatchers.IO) {
            requireRemovalSession(current)
            if (identities == null) {
                check(diskMediaCache.checkedClearAccount(account)) { "attachment originals could not be removed" }
                purgeAttachmentPlayback(account)
                resetSharedAttachmentBodies(appContext, account)
                check(attachmentHandoffs.retireAccountAndAwait(account)) { "attachment handoffs could not be retired" }
            } else {
                removeIncrementalBodies(account, requireNotNull(removals), identities, matchedSources, current)
            }
            requireRemovalSession(current)
            val explicitRemovals =
                identities?.filterIndexed { index, _ ->
                    requireNotNull(removals)[index].state == AttachmentBodyRemovalStateFfi.REMOVED
                }
            val thumbnailsRemoved =
                displayThumbnails.checkedRemoveSources(
                    predicate = { matchesRemovalSource(account, identities, it) },
                    retireShown = { matchesRemovalSource(account, explicitRemovals, it) },
                )
            check(thumbnailsRemoved) { "attachment thumbnails could not be removed" }
        }
    } finally {
        AttachmentBodyFence.endReconciliation(account)
        withContext(NonCancellable) { bumpAttachmentEvictionRevisions() }
    }
}

/** Publishes post-reconciliation cache revision bumps on Main after [AttachmentBodyFence.endReconciliation]. */
private suspend fun WhiteNoiseAppState.bumpAttachmentEvictionRevisions() =
    withContext(Dispatchers.Main.immediate) {
        bumpMediaCacheRevision()
        mediaThumbnailRevisionState.update { it + 1L }
    }

/** Stops active decoders before dropping L1 references, including sources whose indexed files already disappeared. */
private suspend fun WhiteNoiseAppState.stopRemovalProducers(
    account: String,
    identities: List<AttachmentRemovalIdentity>?,
    current: () -> Boolean,
) = withContext(Dispatchers.Main.immediate) {
    requireRemovalSession(current)
    if (identities == null) {
        stopAttachmentBodyProducers(account)
        receivedVoiceTranscripts.forgetAccount(account)
    } else {
        identities.forEach { identity ->
            stopAttachmentBodyProducers(account, identity.group, identity.messages, identity.index)
            receivedVoiceTranscripts.forgetAttachment(account, identity.group, identity.messages, identity.index)
        }
    }
}

/** Drops process cache references without recycling pixels still borrowed by Compose; every removal bumps revision. */
private suspend fun WhiteNoiseAppState.clearRemovalMemory(
    account: String,
    identities: List<AttachmentRemovalIdentity>?,
    matchedSources: Set<DisplayThumbnailSource>,
    current: () -> Boolean,
) = withContext(Dispatchers.Main.immediate) {
    requireRemovalSession(current)
    val sourceKeys = matchedSources.mapTo(HashSet()) { it.attachmentKey }
    mediaMemoryCacheKeysSnapshot()
        .filter { key ->
            if (identities == null) {
                attachmentCacheAccount(key) == account
            } else {
                key in sourceKeys || identities.any { it.matchesKey(key) }
            }
        }.forEach(::removeMediaMemoryCacheEntry)
    bumpMediaCacheRevision()
    mediaThumbnailRevisionState.update { it + 1L }
}

/** Uses persisted thumbnail provenance plus direct display/source keys, never reading a removed native body. */
private suspend fun WhiteNoiseAppState.removeIncrementalBodies(
    account: String,
    removals: List<AttachmentBodyRemovalFfi>,
    identities: List<AttachmentRemovalIdentity>,
    matchedSources: Set<DisplayThumbnailSource>,
    current: () -> Boolean,
) {
    val sourceKeys = matchedSources.map { it.attachmentKey }
    val originalKeys = sourceKeys + identities.flatMap { it.directKeys() }
    requireRemovalSession(current)
    originalKeys.toSet().forEach { key ->
        check(diskMediaCache.checkedRemove(key)) { "attachment original could not be removed" }
    }
    identities.forEach { identity ->
        requireRemovalSession(current)
        purgeAttachmentPlayback(account, identity.group, identity.messages, identity.index)
    }
    val aliasesBySlot =
        identities.groupBy({ it.group to it.index }, { it.messages }).mapValues { (_, sets) -> sets.flatten().toSet() }
    requireRemovalSession(current)
    removeSharedAttachmentBodies(appContext, account, removals) { removal ->
        aliasesBySlot[removal.groupIdHex.lowercase() to removal.attachmentIndex.toInt()].orEmpty()
    }
    val removedMessages = identities.flatMapTo(HashSet()) { it.messages }
    check(attachmentHandoffs.retireMessages(account, removedMessages)) { "attachment handoffs could not be retired" }
}

/** Matches both native aliases and authenticated source provenance, preserving other owners and source slots. */
private fun matchesRemovalSource(
    account: String,
    identities: List<AttachmentRemovalIdentity>?,
    source: DisplayThumbnailSource,
): Boolean =
    if (identities == null) {
        attachmentCacheAccount(source.attachmentKey) == account
    } else {
        identities.any { it.matchesSource(source) }
    }

/** Rejects an account-switch continuation before it can touch another account's shared host resources. */
private fun requireRemovalSession(current: () -> Boolean) {
    if (!current()) throw CancellationException("attachment removal session retired")
}
