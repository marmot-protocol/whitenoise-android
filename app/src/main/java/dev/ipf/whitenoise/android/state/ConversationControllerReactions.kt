package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import kotlinx.coroutines.CancellationException

/** Owns reaction admission, native settlement and the projected chips of one conversation. */
internal class ConversationControllerReactions(
    private val controller: ConversationController,
) {
    // Keep keyed Compose reads on the same observable map for the lifetime of the controller.
    private val reactionsState = mutableStateMapOf<String, List<ReactionTally>>()
    val tallies: Map<String, List<ReactionTally>> get() = reactionsState

    private val optimisticReactionChanges = linkedMapOf<String, OptimisticReactionChange>()
    private val unprojectedOwnReactions = mutableSetOf<Pair<String, String>>()
    private val reactionIntentConflator = ReactionIntentConflator()
    private val reactionTapAdmissions = KeyedMutexPool()

    val hasOptimisticChanges: Boolean get() = optimisticReactionChanges.isNotEmpty()

    val optimisticTargets: Sequence<String>
        get() = optimisticReactionChanges.values.asSequence().map { it.targetMessageId }

    fun retainOptimisticTargets(retained: Set<String>) {
        optimisticReactionChanges.entries.removeAll { (_, change) -> change.targetMessageId !in retained }
    }

    fun removeProjectedRecord(messageIdHex: String) {
        optimisticReactionChanges.entries.removeAll { (_, change) -> change.targetMessageId == messageIdHex }
        reactionsState.remove(messageIdHex)
    }

    /** Optimistically adds or removes [emoji], then reconciles the authoritative Marmot mutation. */
    suspend fun toggleReaction(
        emoji: String,
        message: AppMessageRecordFfi,
        onLocalIntent: (Boolean) -> Unit,
        stillAvailable: () -> Boolean,
    ) {
        val owner = controller.reactionTarget(message, stillAvailable) ?: return
        val target = owner.messageId
        val key = target.lowercase() to emoji
        val initialMine = admitReactionTap(owner, emoji, onLocalIntent) ?: return
        val optimisticId = reactionIntentOverlayId(target, emoji)

        val outcome =
            try {
                convergeReactionIntent(emoji, key, initialMine)
            } catch (cancel: CancellationException) {
                recomputeReactions(optimisticReactionChanges.clearReactionIntent(optimisticId, target))
                throw cancel
            }

        when (outcome) {
            is ReactionIntentDrainOutcome.Failed -> {
                recomputeReactions(optimisticReactionChanges.clearReactionIntent(optimisticId, target))
                controller.appState.presentReactionMutationFailure(outcome.throwable)
            }
            is ReactionIntentDrainOutcome.Settled -> {
                if (!outcome.mutated) {
                    recomputeReactions(optimisticReactionChanges.clearReactionIntent(optimisticId, target))
                }
                if (outcome.addedReaction) controller.markReactionTargetRead(target)
            }
        }
    }

    /** Reads and maps a complete canonical reaction snapshot off the UI thread for this conversation. */
    suspend fun participants(targetMessageId: String): List<ReactionParticipant> =
        controller.readReactionRecords(targetMessageId) { rows ->
            rows.map { ReactionParticipant(it.sender, it.emoji, it.reactedAt, it.reactionMessageIdHex) }
        }

    /** Overlays pending own mutations onto a complete snapshot; never expands the chip preview. */
    fun reactionParticipantsFor(
        targetMessageId: String,
        confirmed: List<ReactionParticipant>,
    ): List<ReactionParticipant> =
        reactionDetailsParticipants(
            confirmed = confirmed,
            mine = controller.conversationAccountIdHex,
            changes = optimisticReactionChanges.values.filter { it.targetMessageId == targetMessageId },
            now = controller.nowSeconds(),
        )

    /** Drives native state toward the newest intent without blocking later optimistic taps. */
    private suspend fun convergeReactionIntent(
        emoji: String,
        key: Pair<String, String>,
        initialMine: Boolean,
    ): ReactionIntentDrainOutcome =
        drainReactionIntent(key, reactionIntentConflator, initialMine) { intent ->
            fun isCurrent() = reactionIntentConflator.latest(key) === intent

            // The group lock may outlive this tap, even if a later tap chooses the same state.
            val owner = intent.owner.copy(stillAvailable = { isCurrent() && intent.owner.stillAvailable() })
            retryBusyReactionMutation(stillDesired = ::isCurrent) {
                if (intent.desiredMine) {
                    controller.commitReactionAdd(owner, emoji) {
                        if (controller.window
                                .references(owner.messageId)
                                ?.reactions
                                ?.viewerReactedTo(emoji) != true
                        ) {
                            unprojectedOwnReactions.add(key)
                        }
                    }
                } else {
                    controller.commitReactionRemoval(owner, emoji) { unprojectedOwnReactions.remove(key) }
                }
            }
        }

    fun recomputeReactions() {
        // Lowercased to match baseReactionSenders(): hex account-id casing can
        // drift between the active account and reaction senders, and a mismatch
        // would render your own reaction as not-mine. See #143.
        val mine = controller.conversationAccountIdHex?.lowercase()
        val sendersByTarget = controller.baseReactionSenders()
        if (mine != null) {
            optimisticReactionChanges.values.forEach { change ->
                val sendersByEmoji = sendersByTarget.getOrPut(change.targetMessageId) { linkedMapOf() }
                val senders = sendersByEmoji.getOrPut(change.emoji) { linkedSetOf() }
                if (change.add) {
                    senders.add(mine)
                } else {
                    senders.remove(mine)
                }
            }
        }
        val computed =
            reactionTalliesForWindow(
                sendersByTarget,
                controller.window.frame?.references,
                optimisticReactionChanges.values,
                mine,
            )
        reactionsState.keys.retainAll(computed.keys)
        reactionsState.putAll(computed)
    }

    fun recomputeReactions(targetMessageIds: Set<String>) {
        if (targetMessageIds.isEmpty()) return
        targetMessageIds.forEach { target ->
            val changes = optimisticReactionChanges.values.filter { it.targetMessageId == target }
            val tallies = controller.reactionTalliesFor(target, changes)
            if (tallies.isEmpty()) {
                reactionsState.remove(target)
            } else {
                reactionsState[target] = tallies
            }
        }
    }

    /** An omitted-kind lookup waits only on its message and emoji. Later taps invert the latest intent. */
    private suspend fun admitReactionTap(
        owner: ReactionMutationTarget,
        emoji: String,
        onLocalIntent: (Boolean) -> Unit,
    ): Boolean? {
        val target = owner.messageId
        val key = target.lowercase() to emoji
        val overlay = reactionIntentOverlayId(target, emoji)
        return reactionTapAdmissions.withLock(overlay) {
            if (!controller.ownsRetainedForegroundPresentation) return@withLock null
            val prior = reactionIntentConflator.latest(key)?.desiredMine
            val base =
                runCatchingCancellable { resolveReactionTapBase(owner, emoji, prior) }.getOrElse {
                    if (controller.ownsRetainedForegroundPresentation) {
                        controller.appState.presentReactionMutationFailure(it)
                    }
                    return@withLock null
                }
            val desired = !base
            optimisticReactionChanges[overlay] = OptimisticReactionChange(target, emoji, add = desired)
            recomputeReactions(setOf(target))
            val submitted = reactionIntentConflator.submit(key, desired, owner)
            onLocalIntent(desired)
            base.takeIf { submitted.shouldDrain }
        }
    }

    /** A clipped summary has no answer for an omitted emoji; a newer reference can supersede its exact read. */
    private suspend fun resolveReactionTapBase(
        owner: ReactionMutationTarget,
        emoji: String,
        prior: Boolean?,
    ): Boolean {
        if (prior != null) return prior
        val target = owner.messageId
        val key = target.lowercase() to emoji
        val summary = controller.window.references(target)?.reactions
        val viewerReacted = summary?.viewerReactedTo(emoji)
        return if (summary != null && viewerReacted == null) {
            val mine = controller.readOwnReaction(target, emoji)
            check(controller.ownsRetainedForegroundPresentation)
            owner.requireAvailable()
            unprojectedOwnReactions.remove(key)
            controller.window
                .references(target)
                ?.reactions
                ?.viewerReactedTo(emoji) ?: mine
        } else {
            val overlay = optimisticReactionChanges[reactionIntentOverlayId(target, emoji)]
            val projected =
                viewerReacted ?: controller.timelineRecords[target]?.reactions?.userReactions.orEmpty().any {
                    it.emoji == emoji && it.sender.equals(controller.conversationAccountIdHex, ignoreCase = true)
                }
            overlay?.add ?: (key in unprojectedOwnReactions || projected)
        }
    }

    /** Settles reaction overlays once the authoritative projection matches their intended state. */
    fun pruneConfirmedOptimisticReactions() {
        if (optimisticReactionChanges.isEmpty() && unprojectedOwnReactions.isEmpty()) return
        confirmedOptimisticReactionKeys(
            activeAccountIdHex = controller.conversationAccountIdHex,
            optimisticChanges = optimisticReactionChanges,
            confirmedSendersByTarget = controller.baseReactionSenders(),
            references = controller.window.frame?.references,
        ).forEach(optimisticReactionChanges::remove)
        unprojectedOwnReactions.removeAll { (target, emoji) ->
            controller.window
                .references(target)
                ?.reactions
                ?.viewerReactedTo(emoji) == true
        }
    }
}

/** A seeded member may react, but a blocked leave or a pending invitation still takes precedence. */
internal fun ConversationController.canPublishReaction(): Boolean {
    if (showsBlockedLeave || dmPeerBlocked || group.pendingConfirmation) return false
    return canAcceptReaction(
        accountRef = conversationAccountRef,
        membersVerified = membersVerified,
        isSelfMember = isSelfMember,
        seededSelfMember = seededSelfMember,
        selfLeft = selfMembership.selfLeft,
        unrecoverable = group.unrecoverable,
        disbanding = group.disbanding,
        disbanded = group.isRetired,
    )
}

/** Capture the account and message at admission, preserving the caller's live target check. */
private fun ConversationController.reactionTarget(
    message: AppMessageRecordFfi,
    stillAvailable: () -> Boolean,
): ReactionMutationTarget? {
    val accountRef = conversationAccountRef
    if (!canPublishReaction()) {
        appState.present(R.string.toast_reaction_failed)
        return null
    }
    val target = message.messageIdHex
    return if (target.isBlank()) {
        appState.present(R.string.toast_reaction_failed)
        null
    } else {
        accountRef?.let { ReactionMutationTarget(it, target, stillAvailable) }
    }
}

/** Chips for one message: window references when retained, otherwise confirmed senders plus optimistic changes. */
private fun ConversationController.reactionTalliesFor(
    targetMessageId: String,
    changes: List<OptimisticReactionChange>,
): List<ReactionTally> {
    window.references(targetMessageId)?.let { return windowReactionTallies(it.reactions, changes) }
    val confirmed = linkedMapOf<String, MutableSet<String>>()
    timelineRecords[targetMessageId]?.reactions?.byEmoji.orEmpty().forEach { summary ->
        confirmed.getOrPut(summary.emoji) { linkedSetOf() }.addAll(summary.senders)
    }
    return reactionTalliesForSenders(
        activeAccountIdHex = conversationAccountIdHex,
        confirmedSendersByEmoji = confirmed,
        optimisticChanges = changes,
    )
}

private fun ConversationController.baseReactionSenders() =
    linkedMapOf<String, LinkedHashMap<String, MutableSet<String>>>().apply {
        timelineRecords.values.forEach { record ->
            val byEmoji = getOrPut(record.messageIdHex) { linkedMapOf() }
            record.reactions.byEmoji.forEach { summary ->
                // Lowercased so the optimistic add/remove and mine checks agree. See #143.
                byEmoji.getOrPut(summary.emoji) { linkedSetOf() }.addAll(summary.senders.map { it.lowercase() })
            }
        }
    }
