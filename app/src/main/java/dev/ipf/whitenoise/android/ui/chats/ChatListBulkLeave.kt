package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.BulkLeaveExecutionResult
import dev.ipf.whitenoise.android.state.BulkLeavePreparation
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isNonMember
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.leaveKeepHistoryFromChatList
import dev.ipf.whitenoise.android.state.prepareBulkLeaveKeepHistory

/** Batch mode for [PendingChatDeparture]. */
internal enum class ChatDepartureMode {
    LEAVE_AND_DELETE,
    LEAVE_KEEP_HISTORY,
    ABANDON,
}

/** Whether [this] group is already known to have only the active account as member. */
internal fun ChatListItem.isKnownSoleMember(activeAccountIdHex: String?): Boolean {
    val snapshot = memberSnapshot?.takeIf { it.members.isNotEmpty() }
    val soleSnapshot =
        snapshot != null &&
            activeAccountIdHex != null &&
            GroupProjector.shouldDissolveAsSoleMember(snapshot.members, activeAccountIdHex)
    return presentationActiveAccountIsSoleMember || memberCount == 1 || soleSnapshot
}

private fun ChatListItem.isAlreadyInactiveGroup(): Boolean =
    removed ||
        group.selfMembership.isNonMember() ||
        projection?.selfMembership?.isNonMember() == true ||
        projection?.lifecycleState?.isRetired == true ||
        group.isRetired ||
        group.disbanding ||
        projection?.disbanding == true

/**
 * Classifies a non-DM group at selection time for bulk leave-and-keep-history (#5157).
 * Returns null when the group is eligible to enter the reviewed leave batch; otherwise returns
 * its immediate non-submitting outcome and optional block reason.
 */
internal data class BulkLeaveIneligibility(
    val outcome: ChatDepartureOutcome,
    val reason: BulkLeaveBlockReason? = null,
)

internal fun ChatListItem.bulkLeaveCaptureIneligibility(activeAccountIdHex: String?): BulkLeaveIneligibility? =
    when {
        group.leaveBlocked || projection?.leaveBlocked == true ->
            BulkLeaveIneligibility(ChatDepartureOutcome.BLOCKED, BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN)
        group.leaveRequestPending || projection?.leaveRequestPending == true ->
            BulkLeaveIneligibility(ChatDepartureOutcome.PENDING)
        group.pendingConfirmation || projection?.pendingConfirmation == true ->
            BulkLeaveIneligibility(ChatDepartureOutcome.BLOCKED, BulkLeaveBlockReason.PENDING_INVITE)
        isAlreadyInactiveGroup() ->
            BulkLeaveIneligibility(ChatDepartureOutcome.BLOCKED, BulkLeaveBlockReason.ALREADY_LEFT)
        isKnownSoleMember(activeAccountIdHex) ->
            BulkLeaveIneligibility(ChatDepartureOutcome.BLOCKED, BulkLeaveBlockReason.SOLE_MEMBER)
        actions?.canStartLeave == false ->
            BulkLeaveIneligibility(ChatDepartureOutcome.BLOCKED, null)
        else -> null
    }

/**
 * Bulk leave (keep local history) is offered only when at least one selected chat is an eligible
 * active multi-member group. Sole-member-only, DM-only, or already-left selections stay outside it.
 */
internal fun List<ChatListItem>.offersBulkLeaveKeepHistory(activeAccountIdHex: String?): Boolean =
    any { !it.isDm() && it.bulkLeaveCaptureIneligibility(activeAccountIdHex) == null }

/** Captures a reviewed bulk leave-and-keep-history selection, separating already-ineligible groups. */
internal fun captureBulkLeaveKeepHistory(
    items: List<ChatListItem>,
    controller: ChatsController,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
): PendingChatDeparture? {
    val activeAccountId = appState.activeAccount?.accountIdHex
    val groups =
        if (controller.accountRef == null) {
            emptyList()
        } else {
            items.filter { !it.isDm() }.distinctBy { it.group.groupIdHex.lowercase() }
        }
    val eligible = mutableListOf<ChatListItem>()
    val excludedTargets = mutableListOf<ChatDepartureTarget>()
    val preOutcomes = linkedMapOf<String, ChatDepartureOutcome>()
    val preReasons = linkedMapOf<String, BulkLeaveBlockReason>()
    groups.forEach { item ->
        val ineligibility = item.bulkLeaveCaptureIneligibility(activeAccountId)
        if (ineligibility == null) {
            eligible += item
        } else {
            val (outcome, reason) = ineligibility
            val title = chatListItemDisplayTitle(item, appState, titleCopy)
            excludedTargets += ChatDepartureTarget(item.group.groupIdHex, title, isDm = false)
            preOutcomes[item.group.groupIdHex] = outcome
            if (reason != null) preReasons[item.group.groupIdHex] = reason
        }
    }
    return eligible.takeIf { it.isNotEmpty() }?.let {
        PendingChatDeparture(
            items = it,
            controller = controller,
            appState = appState,
            titleCopy = titleCopy,
            mode = ChatDepartureMode.LEAVE_KEEP_HISTORY,
            preExcludedTargets = excludedTargets.toList(),
            preResolvedOutcomes = preOutcomes.toMap(),
            preResolvedReasons = preReasons.toMap(),
        )
    }
}

internal class BulkLeaveCallbacks(
    val prepare: suspend (String) -> BulkLeavePreparation,
    val choose: suspend (ChatDepartureTarget, List<AppGroupMemberRecordFfi>) -> DepartureChoice?,
    val leave: suspend (ChatDepartureTarget, AppGroupMemberRecordFfi?) -> BulkLeaveExecutionResult,
    val onProgress: (String, Int, Int) -> Unit = { _, _, _ -> },
    val questionOpen: () -> Boolean = { false },
)

private class BulkLeaveBatchState(
    targets: List<ChatDepartureTarget>,
    preOutcomes: Map<String, ChatDepartureOutcome>,
    preReasons: Map<String, BulkLeaveBlockReason>,
) {
    val outcomes =
        buildMap {
            putAll(preOutcomes)
            targets.forEach { putIfAbsent(it.groupId, ChatDepartureOutcome.NOT_STARTED) }
        }.toMutableMap()
    val blockReasons = preReasons.toMutableMap()
    val successors = linkedMapOf<String, AppGroupMemberRecordFfi?>()
}

/**
 * Runs a reviewed bulk leave-and-keep-history batch: preflights every eligible target, collects
 * any required sole-admin handover choices, then submits leaves while preserving local history.
 * Sole-member, already-left, pending, and blocked groups are reported by group without deletion.
 */
internal suspend fun runBulkLeaveKeepHistoryBatch(
    targets: List<ChatDepartureTarget>,
    isCurrent: () -> Boolean,
    callbacks: BulkLeaveCallbacks,
    preResolvedOutcomes: Map<String, ChatDepartureOutcome> = emptyMap(),
    preResolvedReasons: Map<String, BulkLeaveBlockReason> = emptyMap(),
): ChatDepartureBatchResult {
    val state = BulkLeaveBatchState(targets, preResolvedOutcomes, preResolvedReasons)
    val runnable = targets.filter { it.groupId !in preResolvedOutcomes }
    for (target in runnable) {
        if (!isCurrent()) break
        callbacks.onProgress(target.title, 0, runnable.size)
        preflightBulkLeaveTarget(target, isCurrent, callbacks, state)
    }
    for (target in runnable.filter { it.groupId in state.successors }) {
        if (!isCurrent()) break
        val settled =
            state.outcomes.values.count {
                it == ChatDepartureOutcome.COMPLETED || it == ChatDepartureOutcome.PENDING
            }
        callbacks.onProgress(target.title, settled, runnable.size)
        executeBulkLeaveTarget(target, isCurrent, callbacks, state)
    }
    return ChatDepartureBatchResult(state.outcomes.toMap(), state.blockReasons.toMap())
}

/** Resolve this group’s handover or refreshed eligibility before the batch changes any group. */
private suspend fun preflightBulkLeaveTarget(
    target: ChatDepartureTarget,
    isCurrent: () -> Boolean,
    callbacks: BulkLeaveCallbacks,
    state: BulkLeaveBatchState,
) {
    val preflight = departureStep(callbacks.questionOpen) { callbacks.prepare(target.groupId) }
    if (!isCurrent()) return
    val initial = preflight.getOrNull()
    val choice =
        if (initial is BulkLeavePreparation.NeedsSuccessor) {
            callbacks.choose(target, initial.candidates)
        } else {
            null
        }
    if (!isCurrent()) return
    val decision = (choice as? DepartureChoice.Refreshed)?.preparation ?: initial
    when (decision) {
        null -> state.outcomes[target.groupId] = ChatDepartureOutcome.FAILED
        BulkLeavePreparation.Ready -> state.successors[target.groupId] = null
        BulkLeavePreparation.Pending -> state.outcomes[target.groupId] = ChatDepartureOutcome.PENDING
        is BulkLeavePreparation.Blocked -> {
            state.outcomes[target.groupId] = ChatDepartureOutcome.BLOCKED
            state.blockReasons[target.groupId] = decision.reason
        }
        is BulkLeavePreparation.NeedsSuccessor -> {
            if (choice is DepartureChoice.Selected) {
                state.successors[target.groupId] = choice.member
            } else {
                state.outcomes[target.groupId] = ChatDepartureOutcome.BLOCKED
                state.blockReasons[target.groupId] = BulkLeaveBlockReason.SUCCESSOR_SKIPPED
            }
        }
    }
}

private suspend fun executeBulkLeaveTarget(
    target: ChatDepartureTarget,
    isCurrent: () -> Boolean,
    callbacks: BulkLeaveCallbacks,
    state: BulkLeaveBatchState,
) {
    val execution =
        departureStep(callbacks.questionOpen) {
            callbacks.leave(target, state.successors[target.groupId])
        }.getOrElse { BulkLeaveExecutionResult.Failed }
    if (!isCurrent()) return
    when (execution) {
        BulkLeaveExecutionResult.Completed -> state.outcomes[target.groupId] = ChatDepartureOutcome.COMPLETED
        BulkLeaveExecutionResult.Pending -> state.outcomes[target.groupId] = ChatDepartureOutcome.PENDING
        is BulkLeaveExecutionResult.Blocked -> {
            state.outcomes[target.groupId] = ChatDepartureOutcome.BLOCKED
            state.blockReasons[target.groupId] = execution.reason
        }
        BulkLeaveExecutionResult.Failed -> state.outcomes[target.groupId] = ChatDepartureOutcome.FAILED
    }
}

/** Binds bulk departure prompts to the current chat list and selection. */
internal fun bulkLeaveCallbacks(
    controller: ChatsController,
    ui: ChatDepartureUi,
    isCurrent: () -> Boolean,
    questionOpen: () -> Boolean,
): BulkLeaveCallbacks =
    BulkLeaveCallbacks(
        prepare = ui.prepare(controller, { it }, controller::prepareBulkLeaveKeepHistory),
        choose = { target, members -> chooseDepartureSuccessor(ui, target, members) },
        leave = { target, successor ->
            controller.leaveKeepHistoryFromChatList(target.groupId, successor) { stage ->
                if (isCurrent()) ui.stages[target.groupId] = stage
            }
        },
        onProgress = { title, completed, total -> ui.progress = "$completed / $total · $title" },
        questionOpen = questionOpen,
    )
