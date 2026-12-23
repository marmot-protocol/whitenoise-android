package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Bounded, strictly transient in-memory presentation cache for quick-switch accounts.
 *
 * MDK remains the sole source of truth: no persistent Android database or file store is created,
 * every entry is fenced to the exact runtime generation, profile reset epoch, public-avatar lifetime,
 * and top-bar identity list, invalidated immediately on MDK/unread/chat/draft mutations, and wiped on
 * App Lock, sign-out, wipe, runtime replacement, or presentation memory trim.
 */
internal class ShortcutAccountSwitchWarmCache(
    private val maxAccounts: Int = MAX_TOP_BAR_OTHER_ACCOUNTS,
) {
    /** One cached transient presentation snapshot bound to its validating runtime and profile epochs. */
    internal data class Entry(
        val accountRef: String,
        val runtimeGeneration: Int,
        val profileResetEpoch: Int,
        val publicProfileLifetime: Long,
        val topBarIds: List<String>,
        val snapshot: AccountSwitchLocalSnapshot,
    ) {
        /** Reports whether this cached entry still matches every live runtime, profile, and top-bar fence. */
        fun matches(
            runtimeGeneration: Int,
            profileResetEpoch: Int,
            publicProfileLifetime: Long,
            expectedTopBarIds: List<String>,
        ): Boolean =
            this.runtimeGeneration == runtimeGeneration &&
                this.profileResetEpoch == profileResetEpoch &&
                this.publicProfileLifetime == publicProfileLifetime &&
                this.topBarIds == expectedTopBarIds
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(maxAccounts + 1, 0.75f, true)
    private var nextInvalidationVersion = 0L
    private var globalInvalidationVersion = 0L
    private val accountInvalidationVersions = HashMap<String, Long>()
    private var warmupJob: Job? = null
    private var warmupRequested = false

    /** Returns the monotonic invalidation version for [accountRef], advancing on any per-account or global clear. */
    fun invalidationVersion(accountRef: String): Long = synchronized(lock) { versionLocked(accountRef) }

    /**
     * Stores [entry] within [maxAccounts] only when [entry]'s account invalidation version still equals
     * [expectedVersion], preventing an older background read from overwriting a newer mutation or clear.
     */
    fun putIfUnchanged(
        entry: Entry,
        expectedVersion: Long,
    ): Boolean =
        synchronized(lock) {
            if (versionLocked(entry.accountRef) != expectedVersion) return@synchronized false
            entries[entry.accountRef] = entry
            while (entries.size > maxAccounts) {
                val oldest =
                    entries.entries
                        .iterator()
                        .next()
                        .key
                entries.remove(oldest)
            }
            true
        }

    /**
     * Consumes and returns [accountRef]'s cached snapshot only when every runtime, profile, and top-bar fence
     * matches the caller's live state; stale entries are dropped.
     */
    fun takeIfValid(
        accountRef: String,
        runtimeGeneration: Int,
        profileResetEpoch: Int,
        publicProfileLifetime: Long,
        expectedTopBarIds: List<String>,
    ): AccountSwitchLocalSnapshot? =
        synchronized(lock) {
            val entry = entries.remove(accountRef) ?: return@synchronized null
            if (entry.matches(runtimeGeneration, profileResetEpoch, publicProfileLifetime, expectedTopBarIds)) {
                entry.snapshot
            } else {
                null
            }
        }

    /** Reports whether [accountRef] already holds a valid warm snapshot for the caller's live state. */
    fun hasValid(
        accountRef: String,
        runtimeGeneration: Int,
        profileResetEpoch: Int,
        publicProfileLifetime: Long,
        expectedTopBarIds: List<String>,
    ): Boolean =
        synchronized(lock) {
            entries[accountRef]?.matches(
                runtimeGeneration,
                profileResetEpoch,
                publicProfileLifetime,
                expectedTopBarIds,
            ) == true
        }

    /** Drops any cached snapshot for [accountRef] and advances its invalidation version. */
    fun invalidate(accountRef: String) {
        synchronized(lock) {
            entries.remove(accountRef)
            accountInvalidationVersions[accountRef] = ++nextInvalidationVersion
        }
    }

    /** Drops cached snapshots for accounts no longer present in [eligibleAccounts] and invalidates removed keys. */
    fun retainOnly(eligibleAccounts: Set<String>) {
        synchronized(lock) {
            val removed = entries.keys.filter { it !in eligibleAccounts }
            removed.forEach { key ->
                entries.remove(key)
                accountInvalidationVersions[key] = ++nextInvalidationVersion
            }
        }
    }

    /** Cancels any pending background warmup, advances the global invalidation version, and wipes every snapshot. */
    fun clear() {
        val jobToCancel =
            synchronized(lock) {
                entries.clear()
                globalInvalidationVersion = ++nextInvalidationVersion
                accountInvalidationVersions.clear()
                warmupRequested = false
                warmupJob.also { warmupJob = null }
            }
        jobToCancel?.cancel()
    }

    /** Computes [accountRef]'s monotonic invalidation version while holding [lock]. */
    private fun versionLocked(accountRef: String): Long =
        maxOf(
            globalInvalidationVersion,
            accountInvalidationVersions[accountRef] ?: 0L,
        )

    /** Batches requests on the first request's deadline and keeps one follow-up if a read is in flight. */
    fun requestWarmup(
        scope: CoroutineScope,
        delayMs: Long,
        warm: suspend () -> Unit,
    ) {
        val job =
            synchronized(lock) {
                warmupRequested = true
                if (warmupJob != null) return
                scope
                    .launch(start = CoroutineStart.LAZY) { runWarmup(coroutineContext.job, delayMs, warm) }
                    .also { warmupJob = it }
            }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (warmupJob === job) warmupJob = null
            }
        }
        job.start()
    }

    /** Claims pending requests before each pass and releases the worker atomically with the final check. */
    private suspend fun runWarmup(
        job: Job,
        delayMs: Long,
        warm: suspend () -> Unit,
    ) {
        while (true) {
            delay(delayMs)
            synchronized(lock) {
                if (warmupJob !== job) return
                warmupRequested = false
            }
            warm()
            val continueWarming =
                synchronized(lock) {
                    val ownsWorker = warmupJob === job
                    if (ownsWorker && !warmupRequested) warmupJob = null
                    ownsWorker && warmupRequested
                }
            if (!continueWarming) return
        }
    }

    /** Current number of warm snapshots held in memory, for focused unit tests. */
    internal fun sizeForTest(): Int = synchronized(lock) { entries.size }
}

/** Releases transient warm snapshots under Android memory trim without touching durable ownership. */
internal fun ShortcutAccountSwitchWarmCache.trimMemory(
    @Suppress("UNUSED_PARAMETER") trim: PresentationMemoryTrim,
) {
    clear()
}

/**
 * Returns already-cached memory avatar hits immediately on interactive switches; cold disk/worker decodes
 * are deferred until [launchPostPublishSwitchAvatarPrewarm] runs after `clearPreviousAccountState()` so they
 * land in the new avatar cache lifetime instead of being evicted mid-flight.
 */
@Suppress("LongParameterList") // Carries the exact switch fence and preload policy into avatar preparation.
internal fun WhiteNoiseAppState.startSwitchAvatarPrewarm(
    scope: CoroutineScope,
    accountRef: String,
    presentedRows: List<PresentedChatRowFfi>,
    generation: Long,
    plan: AccountSwitchPreloadPlan,
    decode: Boolean,
): Deferred<List<FirstFrameDurableAvatar>> =
    if (!plan.awaitColdAvatarWorkers && !plan.startupRestoration) {
        CompletableDeferred(cachedFirstFrameDurableAvatars(accountRef, presentedRows))
    } else {
        scope.async { prewarmSwitchAvatars(accountRef, presentedRows, generation, plan, decode) }
    }

/**
 * Decodes uncached first-frame durable avatars off-path after account publication has already cleared the
 * previous account's stored-avatar cache and advanced `AvatarImageLoader`'s cache lifetime.
 */
internal fun WhiteNoiseAppState.launchPostPublishSwitchAvatarPrewarm(
    accountRef: String,
    presentedRows: List<PresentedChatRowFfi>,
    generation: Long,
): Job {
    val capturedRuntime = runtimeGeneration
    return mutationsScope.launch(Dispatchers.Default) {
        val stillCurrent = {
            runtimeGeneration == capturedRuntime &&
                activeAccountRef == accountRef &&
                accountSwitchHandoff.isCurrent(generation)
        }
        if (stillCurrent()) {
            prewarmFirstFrameDurableAvatars(
                accountRef = accountRef,
                rows = presentedRows,
                preparation =
                    FirstFrameAvatarPreparation(
                        awaitColdWorkers = false,
                        decode = true,
                        stillCurrent = stillCurrent,
                    ),
            )
        }
    }
}

/** Effective profile-reset epoch for top-bar retained pixels, skipping interactive account-switch cache resets. */
internal fun WhiteNoiseAppState.retainedTopBarAvatarResetEpoch(): Int = profiles.revisions.retainedAvatarResetEpoch

/**
 * Collects only already-in-memory decoded avatars for the first visible [rows], performing zero disk I/O
 * and zero decoder waits so interactive account switches publish immediately once rows are ready.
 */
internal fun WhiteNoiseAppState.cachedFirstFrameDurableAvatars(
    accountRef: String,
    rows: List<PresentedChatRowFfi>,
): List<FirstFrameDurableAvatar> {
    val items =
        firstFrameChatListItems(rows) { groupIdHex -> draftStore.draftedAtSecondsFor(accountRef, groupIdHex) }
    val selections = durableAvatarSelectionsOf(items, accountRef)
    val privatePictures = firstFramePrivateContactPictures(items, accountRef)
    val diskGeneration = displayAvatars.generation(accountRef)
    val publishIfCurrent: (() -> Unit) -> Unit = { displayAvatars.publishIfCurrent(diskGeneration, it) }
    val keys = selections.mapNotNull { it.asset.cacheKey(accountRef) } + privatePictures.map { it.cacheKey }
    return keys.mapNotNull { key ->
        AvatarImageLoader.cachedImage(key)?.let { image ->
            FirstFrameDurableAvatar(
                key,
                image,
                AvatarImageLoader.peekAnimatedSource(key),
                AvatarImageLoader.cachedAnimationClassification(key),
                publishIfCurrent,
            )
        }
    }
}

/** Retains warm cache entries only for currently signed-in, setup-eligible [refreshedAccounts]. */
internal fun WhiteNoiseAppState.pruneShortcutWarmCacheForAccounts(refreshedAccounts: List<AccountSummaryFfi>) {
    val eligible =
        refreshedAccounts
            .filter { it.isSignedInSigningAccount() && accountSetup.eligible(it) }
            .mapTo(mutableSetOf(), AccountSummaryFfi::label)
    shortcutSwitchWarmCache.retainOnly(eligible)
}

/** Evicts transient warm switch state and cached action colors for one wiped account without touching others. */
internal fun WhiteNoiseAppState.evictWipedAccountSwitchCaches(wipedRef: String) {
    shortcutSwitchWarmCache.invalidate(wipedRef)
    evictAccountActionColors(wipedRef)
}

/** Runs post-publish avatar prewarm and mention name recheck, then idle warming for other shortcut accounts. */
internal fun WhiteNoiseAppState.onAccountSwitchPublished(
    label: String,
    generation: Long,
    switchingAccounts: Boolean,
    snapshot: AccountSwitchLocalSnapshot?,
) {
    if (snapshot?.prewarmAvatarsAfterPublish == true && snapshot.presentedRows != null) {
        launchPostPublishSwitchAvatarPrewarm(label, snapshot.presentedRows, generation)
    }
    snapshot?.let { refreshSwitchPreviewMentionNames(label, it.previewMentionAccountIds.values) }
    scheduleAttachmentRemovalDrain()
    if (switchingAccounts) scheduleShortcutAccountSwitchWarmup()
}

/** Clears transient sensitive caches at background and task-removal boundaries. */
internal fun WhiteNoiseAppState.clearBackgroundTransientCaches() {
    receivedVoiceTranscripts.clear()
    shortcutSwitchWarmCache.clear()
}

/** Invalidates synchronously and schedules an idle refill when a visible shortcut account changed. */
internal fun WhiteNoiseAppState.invalidateShortcutWarmCacheForEvent(event: MarmotEventFfi) {
    val accountRef =
        when (event) {
            is MarmotEventFfi.MessageReceived -> event.received.accountLabel
            is MarmotEventFfi.ProjectionUpdated -> event.update.accountLabel
            is MarmotEventFfi.GroupEvent -> event.accountLabel
            is MarmotEventFfi.GroupStateUpdated -> event.accountLabel
            is MarmotEventFfi.GroupJoined -> event.accountLabel
            is MarmotEventFfi.ChatHistoryImportsChanged -> event.accountLabel
            is MarmotEventFfi.DeviceUnlinked -> event.accountLabel
            else -> return
        }
    if (event is MarmotEventFfi.DeviceUnlinked) {
        shortcutSwitchWarmCache.invalidate(accountRef)
    } else {
        invalidateShortcutWarmCacheForAccountChange(accountRef)
    }
}

/** Refills a shortcut after a projection event or a changed unread total drops its snapshot. */
internal fun WhiteNoiseAppState.invalidateShortcutWarmCacheForAccountChange(accountRef: String) {
    shortcutSwitchWarmCache.invalidate(accountRef)
    scheduleShortcutWarmupForChangedAccount(accountRef)
}
