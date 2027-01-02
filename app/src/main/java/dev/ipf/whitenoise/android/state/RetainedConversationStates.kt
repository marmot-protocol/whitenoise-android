package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.ui.conversation.BatchDeletePresentation
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionDrafts
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Per-conversation send state that outlives one conversation controller: optimistic rows, ordering
 * overrides, send phases, accepted-text bridges and retained uploads. One lock guards the records,
 * their bounded retention window and the account wipe. Accessors return the same live collections
 * until the conversation is evicted or the account is wiped, so a replacement controller after
 * navigation continues the sends its predecessor started. Retained upload bytes stay within [uploadLimits]
 * across every retained conversation, see [RetainedUploadBudget].
 */
@Suppress("TooManyFunctions") // One accessor per retained collection keeps the controller call sites unchanged.
internal class RetainedConversationStates(
    maxRetained: Int,
    isProtected: (String) -> Boolean,
    private val activeConversationKey: () -> String?,
    private val closeStagedUploadSource: (StagedUploadSource) -> Unit,
    uploadLimits: RetainedUploadLimits = RetainedUploadLimits(),
) {
    private val lock = Any()
    private val states = mutableMapOf<String, ConversationSendState>()
    private val retention =
        ConversationStateRetention(maxRetained) { key ->
            isProtected(key) ||
                states[key]?.holdsPolls() == true ||
                states[key]
                    ?.batchDeletePresentation
                    ?.existing
                    ?.inFlight
                    ?.value == true
        }
    private val uploadBudget = RetainedUploadBudget(uploadLimits, closeStagedUploadSource, ::uploadOwners)

    // Transient view invalidation, bounded with the retained conversation state. Snapshot state so a
    // composition reading a revision outside the lock observes later cleanups.
    private val nativeComposerCleanupRevisions = mutableStateMapOf<String, Long>()

    // Never reuse a stamp after conversation eviction or account-cache cleanup.
    private var nativeComposerCleanupSequence = 0L

    // Transient accepted-reply cleanups deferred only after persistent CAS contention; cleared on reconcile or wipe.
    private val pendingAcceptedReplyCleanups = mutableMapOf<String, MutableList<MediaReplyDraft>>()

    /**
     * Unfinished answers to agents' questions, outside the conversation window and media session resets above: an
     * account switch keeps them, as it keeps composer drafts. They end with the question, the chat or the account.
     */
    val questionDrafts = AgentQuestionDrafts()

    /** Returns the live optimistic-row map retained for this account and group, creating it on first use. */
    fun optimisticMessages(
        accountRef: String?,
        groupIdHex: String,
    ): SnapshotStateMap<String, TimelineMessage> = retained(accountRef, groupIdHex) { optimisticMessages }

    /** Returns the live map of callbacks run once a send is durably accepted, retained for this account and group. */
    fun durableAcceptanceCallbacks(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, () -> Unit> = retained(accountRef, groupIdHex) { durableAcceptanceCallbacks }

    /** Returns the agent request progress retained for this account and group, creating it on first use. */
    fun agentRequestProgress(
        accountRef: String?,
        groupIdHex: String,
    ): AgentRequestProgress = retained(accountRef, groupIdHex) { agentRequests }

    /** Returns this chat's agent row lookups, which hold rows' places only while the chat follows its changes. */
    fun agentHistory(
        accountRef: String?,
        groupIdHex: String,
    ): AgentHistory = retained(accountRef, groupIdHex) { agentHistory }

    /** Every composer and dictation send for this draft waits for the same pending option taps. */
    fun agentAnswerWrites(
        accountRef: String?,
        groupIdHex: String,
    ): AgentAnswerWrites = retained(accountRef, groupIdHex) { answerWrites }

    fun batchDeletePresentation(
        accountRef: String?,
        groupIdHex: String,
    ): BatchDeletePresentation = retained(accountRef, groupIdHex) { batchDeletePresentation }

    /** Retains in-flight poll votes and unsent polls for the same account and chat across controller replacement. */
    fun pollVotes(
        accountRef: String?,
        groupIdHex: String,
    ): ConversationPollVotes = retained(accountRef, groupIdHex) { pollVotes }

    fun projectedMessageIds(
        accountRef: String?,
        groupIdHex: String,
    ): MutableSet<String> = retained(accountRef, groupIdHex) { projectedMessageIds }

    fun timelineOrderOverrides(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, ULong> = retained(accountRef, groupIdHex) { timelineOrderOverrides }

    fun timelineTimestampOverrides(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, ULong> = retained(accountRef, groupIdHex) { timelineTimestampOverrides }

    fun optimisticSendPositionPreserves(
        accountRef: String?,
        groupIdHex: String,
    ): OptimisticSendPositionPreserves = retained(accountRef, groupIdHex) { optimisticSendPositionPreserves }

    fun retentionAtSend(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, ULong> = retained(accountRef, groupIdHex) { retentionAtSend }

    fun acceptedPendingTextOptimisticIds(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, String> = retained(accountRef, groupIdHex) { acceptedPendingTextOptimisticIds }

    fun optimisticSendPhases(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, OptimisticSendPhase> = retained(accountRef, groupIdHex) { optimisticSendPhases }

    /** Sends the user discarded while they were still in flight. Every controller of the chat must see them. */
    fun discardedDuringRetry(
        accountRef: String?,
        groupIdHex: String,
    ): MutableSet<String> = retained(accountRef, groupIdHex) { discardedDuringRetry }

    fun optimisticCancellationGeneration(
        accountRef: String?,
        groupIdHex: String,
    ): MutableStateFlow<Long> = retained(accountRef, groupIdHex) { optimisticCancellationGeneration }

    /** Reads the accepted-text bridge without retaining or creating state for the conversation. */
    fun acceptedPendingTextOptimisticId(
        accountRef: String?,
        groupIdHex: String,
        confirmedMessageIdHex: String,
    ): String? =
        synchronized(lock) {
            states[key(accountRef, groupIdHex)]
                ?.acceptedPendingTextOptimisticIds
                ?.existing
                ?.get(confirmedMessageIdHex)
        }

    fun retainedMediaUploads(
        accountRef: String?,
        groupIdHex: String,
    ): ByteSizeLruCache<String, RetainedMediaUpload> = retained(accountRef, groupIdHex) { retainedMediaUploads }

    fun activeUploadKeys(
        accountRef: String?,
        groupIdHex: String,
    ): MutableSet<String> = retained(accountRef, groupIdHex) { activeUploadKeys }

    fun pendingProjectionsAwaitingBridge(
        accountRef: String?,
        groupIdHex: String,
    ): MutableMap<String, TimelineMessageRecordFfi> =
        retained(accountRef, groupIdHex) {
            pendingProjectionsAwaitingBridge
        }

    /** Revision used to reconcile this exact owner's native-restored media shelf during cleanup. */
    fun nativeComposerCleanupRevision(
        accountRef: String?,
        groupIdHex: String,
    ): Long = nativeComposerCleanupRevisions[key(accountRef, groupIdHex)] ?: 0L

    /** Invalidates this draft's restoration snapshots with a revision never used before in this process. */
    fun recordNativeComposerCleanup(
        accountRef: String?,
        groupIdHex: String,
    ) {
        synchronized(lock) {
            advanceNativeComposerCleanup(retain(accountRef, groupIdHex))
        }
    }

    /** Wakes a retained composer without evicting an unrelated chat for an owner that has left. */
    fun recordRetainedNativeComposerCleanup(
        accountRef: String,
        groupIdHex: String,
    ) {
        synchronized(lock) {
            val key = key(accountRef, groupIdHex)
            if (retention.contains(key)) advanceNativeComposerCleanup(key)
        }
    }

    private fun advanceNativeComposerCleanup(key: String) {
        nativeComposerCleanupSequence += 1
        nativeComposerCleanupRevisions[key] = nativeComposerCleanupSequence
    }

    /** Retains an accepted reply's staging fingerprints when CAS contention deferred its sent-row cleanup. */
    fun enqueueAcceptedReplyCleanup(
        accountRef: String?,
        groupIdHex: String,
        staged: MediaReplyDraft,
    ) {
        synchronized(lock) {
            val key = retain(accountRef, groupIdHex)
            val entries = pendingAcceptedReplyCleanups.getOrPut(key) { mutableListOf() }
            if (entries.none { it === staged }) entries += staged
        }
    }

    /** Snapshots any deferred accepted-reply cleanups waiting to run before this conversation restores its draft. */
    fun snapshotAcceptedReplyCleanups(
        accountRef: String?,
        groupIdHex: String,
    ): List<MediaReplyDraft> =
        synchronized(lock) {
            pendingAcceptedReplyCleanups[key(accountRef, groupIdHex)]?.toList().orEmpty()
        }

    /** Drops [staged] once its accepted-reply cleanup has succeeded or found nothing left to remove. */
    fun finishAcceptedReplyCleanup(
        accountRef: String?,
        groupIdHex: String,
        staged: MediaReplyDraft,
    ) {
        synchronized(lock) {
            val key = key(accountRef, groupIdHex)
            val entries = pendingAcceptedReplyCleanups[key] ?: return
            entries.removeAll { it === staged }
            if (entries.isEmpty()) pendingAcceptedReplyCleanups.remove(key)
        }
    }

    /** Protects the conversation now on screen and moves its existing state to the recent end. */
    fun promote(
        accountRef: String?,
        groupIdHex: String,
    ) {
        synchronized(lock) {
            val key = key(accountRef, groupIdHex)
            retention
                .promote(key, protectedKey = key)
                .forEach(::remove)
        }
    }

    /**
     * Evicts conversations whose active-upload protection has ended and that overflow the window, then lets the
     * upload budget release bytes the settled upload no longer protects. Main only.
     */
    fun prune() {
        synchronized(lock) {
            retention.prune(activeConversationKey()).forEach(::remove)
        }
        uploadBudget.enforce()
    }

    /** Selects retained conversations by key and whether each still owns a mutation or its recovery. */
    fun conversationsWhere(keep: (conversationKey: String, hasRetainedMutation: Boolean) -> Boolean) =
        synchronized(lock) {
            val keys = states.keys + nativeComposerCleanupRevisions.keys + pendingAcceptedReplyCleanups.keys
            keys.filterTo(mutableSetOf()) { key ->
                val state = states[key]
                val batch = state?.batchDeletePresentation?.existing
                keep(
                    key,
                    state?.hasRetainedSend() == true ||
                        key in pendingAcceptedReplyCleanups ||
                        state?.holdsPolls() == true ||
                        batch?.inFlight?.value == true ||
                        batch?.retryState?.value != null,
                )
            }
        }

    /**
     * A media session reset: empty every retained collection outside [kept], including the ones controllers still
     * hold, then drop those records from the retention window. Kept records stay in order and the cleanup
     * sequence continues.
     */
    fun clearAllExcept(kept: Set<String>) {
        synchronized(lock) {
            states.filterKeys { it !in kept }.forEach { (key, state) ->
                state.wipe()
                states.remove(key)
            }
            retention.removeAll { it !in kept }
            nativeComposerCleanupRevisions.keys.retainAll(kept)
            pendingAcceptedReplyCleanups.keys.retainAll(kept)
        }
    }

    private inline fun <T> retained(
        accountRef: String?,
        groupIdHex: String,
        field: ConversationSendState.() -> Lazy<T>,
    ): T =
        synchronized(lock) {
            val key = retain(accountRef, groupIdHex)
            states.getOrPut(key) { ConversationSendState(key, closeStagedUploadSource, uploadBudget) }.field().value
        }

    /** Every retained upload queue, least recently used conversation first. */
    private fun uploadOwners(): List<RetainedUploadOwner> =
        synchronized(lock) {
            retention.keysSnapshot().mapNotNull { key ->
                states[key]?.retainedMediaUploads?.existing?.let { RetainedUploadOwner(key, it) }
            }
        }

    private fun retain(
        accountRef: String?,
        groupIdHex: String,
    ): String {
        val key = key(accountRef, groupIdHex)
        retention
            .retain(key, protectedKey = activeConversationKey())
            .forEach(::remove)
        return key
    }

    /** Drops all cached conversation overlays and clears the retained queue to release its source owners. */
    private fun remove(staleKey: String) {
        nativeComposerCleanupRevisions.remove(staleKey)
        pendingAcceptedReplyCleanups.remove(staleKey)
        states.remove(staleKey)?.evict()
    }

    /** Each collection is created on first access, with the type and policy its callers expect. */
    private class ConversationSendState(
        conversationKey: String,
        closeStagedUploadSource: (StagedUploadSource) -> Unit,
        uploadBudget: RetainedUploadBudget,
    ) {
        val optimisticMessages = unguarded { mutableStateMapOf<String, TimelineMessage>() }

        // A failed optimistic send can be retried by a replacement controller after
        // navigation. Keep its one-shot acceptance cleanup beside the retained row,
        // under the same bounded conversation-state lifecycle.
        val durableAcceptanceCallbacks = unguarded { mutableMapOf<String, () -> Unit>() }
        val batchDeletePresentation = unguarded { BatchDeletePresentation() }
        val agentRequests = unguarded { AgentRequestProgress() }
        val agentHistory = unguarded { AgentHistory() }
        val answerWrites = unguarded { AgentAnswerWrites() }
        val pollVotes = unguarded { ConversationPollVotes() }
        val projectedMessageIds = unguarded { mutableSetOf<String>() }
        val timelineOrderOverrides = unguarded { mutableMapOf<String, ULong>() }
        val timelineTimestampOverrides = unguarded { mutableMapOf<String, ULong>() }
        val optimisticSendPositionPreserves = unguarded { OptimisticSendPositionPreserves() }
        val retentionAtSend = unguarded { mutableMapOf<String, ULong>() }

        // Canonical MDK app-event id -> local optimistic text id. MDK can accept a
        // text intent before publishing it, so the eventual projection needs this
        // exact bridge instead of matching identical pending texts heuristically.
        val acceptedPendingTextOptimisticIds = unguarded { mutableMapOf<String, String>() }

        // Stable client-key phase for each optimistic send. The controller keeps
        // this beside the retained optimistic row so a replacement conversation
        // can still distinguish cancellable pre-acceptance work from an intent
        // already owned by MDK.
        val optimisticSendPhases = unguarded { mutableMapOf<String, OptimisticSendPhase>() }
        val discardedDuringRetry = unguarded { mutableSetOf<String>() }
        val optimisticCancellationGeneration = unguarded { MutableStateFlow(0L) }

        // Retained-upload bytes survive screen disposal so a user who navigates
        // out of a chat mid-send and returns sees the pending bubble still carry
        // its preview/filename instead of an empty placeholder. The cache only
        // counts them: every put lets the shared budget apply the per-conversation
        // and process caps, which spill to files before anything is evicted.
        val retainedMediaUploads =
            unguarded {
                ByteSizeLruCache<String, RetainedMediaUpload>(
                    maxBytes = Long.MAX_VALUE,
                    sizeOf = { upload -> upload.inMemoryByteCount.toInt() },
                    onEntryRemoved = { upload -> upload.releaseSource(closeStagedUploadSource) },
                    // A send whose items all live in private files holds no heap, so it counts nothing.
                    isEvictable = { upload -> upload.inMemoryByteCount > 0L },
                    onPut = { key -> uploadBudget.enforce(added = conversationKey to key) },
                )
            }
        val activeUploadKeys = unguarded { mutableSetOf<String>() }
        val pendingProjectionsAwaitingBridge = unguarded { linkedMapOf<String, TimelineMessageRecordFfi>() }

        /**
         * Whether votes or polls need this state. A pending poll row stays until MDK's row replaces it, also when its
         * delivery is unknown, because a chat that lost it would invite the user to post the poll again.
         */
        fun holdsPolls(): Boolean =
            pollVotes.existing?.mustBeRetained() == true ||
                optimisticMessages.existing?.values?.any { it.isPendingSend && it.localPoll != null } == true

        /** Keep pending and retryable dictation or emoji sends with their acceptance callbacks across switches. */
        fun hasRetainedSend(): Boolean =
            (retainedMediaUploads.existing?.size() ?: 0) > 0 ||
                optimisticMessages.existing?.values?.any { row ->
                    val phase = optimisticSendPhases.existing?.get(row.id)
                    val dictated = durableAcceptanceCallbacks.existing?.get(row.id) is MountedDictationAcceptance
                    (dictated || row.mayHaveEmojiArtwork) &&
                        (phase == OptimisticSendPhase.PRE_ACCEPTANCE || phase == OptimisticSendPhase.FAILED)
                } == true

        /**
         * Eviction releases one-shot acceptance cleanups and retained upload sources; a controller that
         * still holds the other collections keeps their contents.
         */
        fun evict() {
            durableAcceptanceCallbacks.existing?.clear()
            agentRequests.existing?.clear()
            retainedMediaUploads.existing?.clear()
        }

        /**
         * The optimistic rows hold decrypted outgoing records and the override maps their ordering
         * keys, so the account wipe empties every collection a controller may still hold. Only the random ids of
         * sends deleted while they wait survive, because such a send reads its mark once its turn comes.
         */
        fun wipe() {
            retainedMediaUploads.existing?.clear()
            activeUploadKeys.existing?.clear()
            pendingProjectionsAwaitingBridge.existing?.clear()
            optimisticMessages.existing?.clear()
            durableAcceptanceCallbacks.existing?.clear()
            agentRequests.existing?.clear()
            batchDeletePresentation.existing?.clear()
            agentHistory.existing?.clear()
            pollVotes.existing?.clear()
            projectedMessageIds.existing?.clear()
            timelineOrderOverrides.existing?.clear()
            timelineTimestampOverrides.existing?.clear()
            optimisticSendPositionPreserves.existing?.clear()
            retentionAtSend.existing?.clear()
            acceptedPendingTextOptimisticIds.existing?.clear()
            optimisticSendPhases.existing?.keys?.retainAll(discardedDuringRetry.existing.orEmpty())
        }
    }

    companion object {
        /** Retention and in-flight upload key; the upload registry matches on this exact prefix. */
        fun key(
            accountRef: String?,
            groupIdHex: String,
        ): String = "${accountRef.orEmpty()}\u0000$groupIdHex"

        /** Whether [conversationKey] names one of [accountRef]'s conversations. */
        fun isForAccount(
            conversationKey: String,
            accountRef: String,
        ): Boolean = conversationKey.startsWith("$accountRef\u0000")

        /** Records are only touched under [lock], so their lazy collections need no lock of their own. */
        private fun <T> unguarded(create: () -> T): Lazy<T> = lazy(LazyThreadSafetyMode.NONE, create)

        private val <T> Lazy<T>.existing: T?
            get() = if (isInitialized()) value else null
    }
}
