package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
import dev.ipf.whitenoise.android.media.purgeAttachmentPlayback
import dev.ipf.whitenoise.android.media.removeSharedAttachmentBodies
import dev.ipf.whitenoise.android.media.resetSharedAttachmentBodies
import dev.ipf.whitenoise.android.media.stopAttachmentBodyProducers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    val identities = removals?.map { AttachmentRemovalIdentity.from(account, it) }
    requireRemovalSession(current)
    check(AttachmentBodyFence.beginReconciliation(account)) { "attachment cleanup already running" }
    try {
        stopRemovalProducers(account, identities, current)
        clearRemovalMemory(account, identities, current)
        withContext(Dispatchers.IO) {
            requireRemovalSession(current)
            if (identities == null) {
                check(diskMediaCache.checkedClear()) { "attachment originals could not be removed" }
                purgeAttachmentPlayback(account)
                resetSharedAttachmentBodies(appContext, account)
            } else {
                removeIncrementalBodies(account, requireNotNull(removals), identities, current)
            }
            requireRemovalSession(current)
            val thumbnailsRemoved =
                displayThumbnails.checkedRemoveSources { source -> matchesRemovalSource(account, identities, source) }
            check(thumbnailsRemoved) { "attachment thumbnails could not be removed" }
        }
    } finally {
        AttachmentBodyFence.endReconciliation(account)
    }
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
    current: () -> Boolean,
) = withContext(Dispatchers.Main.immediate) {
    requireRemovalSession(current)
    mediaMemoryCacheKeysSnapshot()
        .filter { key ->
            if (identities == null) attachmentCacheAccount(key) == account else identities.any { it.matchesKey(key) }
        }.forEach(::removeMediaMemoryCacheEntry)
    bumpMediaCacheRevision()
    mediaThumbnailRevisionState.value += 1L
}

/** Uses persisted thumbnail provenance plus direct display/source keys, never reading a removed native body. */
private suspend fun WhiteNoiseAppState.removeIncrementalBodies(
    account: String,
    removals: List<AttachmentBodyRemovalFfi>,
    identities: List<AttachmentRemovalIdentity>,
    current: () -> Boolean,
) {
    val sourceKeys =
        displayThumbnails
            .storedSources()
            .filter { source -> identities.any { it.matchesSource(source) } }
            .map { it.attachmentKey }
    val originalKeys = sourceKeys + identities.flatMap { it.directKeys() }
    withContext(Dispatchers.Main.immediate) {
        requireRemovalSession(current)
        sourceKeys.forEach(::removeMediaMemoryCacheEntry)
    }
    requireRemovalSession(current)
    originalKeys.toSet().forEach { key ->
        check(diskMediaCache.checkedRemove(key)) { "attachment original could not be removed" }
    }
    identities.forEach { identity ->
        requireRemovalSession(current)
        purgeAttachmentPlayback(account, identity.group, identity.messages, identity.index)
    }
    requireRemovalSession(current)
    removeSharedAttachmentBodies(appContext, account, removals)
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
