package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/** Runs selected chat commands, read-only reconciliation and pin reordering one at a time. */
internal class ChatListBatchActions(
    private val controller: ChatsController,
) {
    var inProgress by mutableStateOf(false)
        private set

    /**
     * The immutable captured ids survive filter removal; no source projection is cached here.
     * Admission/finally own one batch; both pre-read and post-read owner fences must stop the loop.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount", "LoopWithTooManyJumpStatements")
    suspend fun runChatListBatch(
        ids: Collection<String>,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
        folderId: String? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): ChatListBatchResult? =
        runExclusive(owner, null) {
            val targets = ids.map { it.lowercase(Locale.ROOT) }.distinct()
            val outcomes = targets.associateWith { ChatListBatchOutcome.NOT_STARTED }.toMutableMap()
            val attemptedIds = mutableSetOf<String>()
            if (command == ChatListBatchCommand.ARCHIVE || command == ChatListBatchCommand.RESTORE) {
                return@runExclusive runChatListArchiveBatch(targets, command, owner, onProgress)
            }
            for ((index, id) in targets.withIndex()) {
                if (!controller.chatListActionIsCurrent(owner)) break
                onProgress(index, targets.size)
                val result =
                    runCatchingCancellable {
                        withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) {
                            val row = controller.liveSubscriptions.presentedRowByGroup?.invoke(owner.accountRef, id)
                            if (!controller.chatListActionIsCurrent(owner)) return@withTimeoutOrNull null
                            if (row == null) return@withTimeoutOrNull ChatListBatchOutcome.SKIPPED
                            check(row.row.groupIdHex.equals(id, ignoreCase = true))
                            if (command == ChatListBatchCommand.EXCLUDE_FOLDER) {
                                return@withTimeoutOrNull excludeChatListBatchTarget(id, folderId, owner)
                            }
                            chatListBatchDisposition(row, command) ?: run {
                                val activeAccountId = controller.appState.activeAccount?.accountIdHex
                                val item = controller.projectPresentedRow(row, activeAccountId)
                                attemptedIds += id
                                outcomes[id] = ChatListBatchOutcome.UNCONFIRMED
                                val applied = applyChatListBatchCommand(item, command, owner)
                                if (!controller.chatListActionIsCurrent(owner)) return@withTimeoutOrNull null
                                val pinCommand =
                                    command == ChatListBatchCommand.PIN || command == ChatListBatchCommand.UNPIN
                                if (!applied && pinCommand && !reconcileNativePinState(owner)) {
                                    return@withTimeoutOrNull ChatListBatchOutcome.UNCONFIRMED
                                }
                                val committed =
                                    controller.liveSubscriptions.presentedRowByGroup?.invoke(owner.accountRef, id)
                                if (committed == null) {
                                    ChatListBatchOutcome.UNCONFIRMED
                                } else {
                                    check(committed.row.groupIdHex.equals(id, ignoreCase = true))
                                    val disposition = chatListBatchDisposition(committed, command)
                                    if (disposition == ChatListBatchOutcome.SATISFIED) {
                                        if (controller.chatListActionIsCurrent(owner)) {
                                            controller.applyChatListActionRow(committed.row)
                                        }
                                        ChatListBatchOutcome.CHANGED
                                    } else {
                                        ChatListBatchOutcome.FAILED
                                    }
                                }
                            }
                        } ?: outcomes.getValue(id).takeIf { it == ChatListBatchOutcome.UNCONFIRMED }
                            ?: ChatListBatchOutcome.FAILED
                    }.getOrElse {
                        outcomes.getValue(id).takeIf { it == ChatListBatchOutcome.UNCONFIRMED }
                            ?: ChatListBatchOutcome.FAILED
                    }
                if (!controller.chatListActionIsCurrent(owner)) break
                outcomes[id] = result
                onProgress(index + 1, targets.size)
            }
            ChatListBatchResult(outcomes.toMap(), attemptedIds.toSet())
        }

    /** Read-only recovery never replays an operation whose completion is unknown. */
    suspend fun reconcileChatListBatch(
        previous: ChatListBatchResult,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
    ): ChatListBatchResult? =
        runExclusive(owner, null) {
            val targets = previous.outcomes.filterValues { it == ChatListBatchOutcome.UNCONFIRMED }.keys
            val outcomes = targets.associateWith { ChatListBatchOutcome.UNCONFIRMED }.toMutableMap()
            for (id in targets) {
                if (!controller.chatListActionIsCurrent(owner)) break
                val confirmed = reconcileChatListBatchTarget(id, command, owner)
                outcomes[id] =
                    if (confirmed == ChatListBatchOutcome.SATISFIED && id in previous.attemptedIds) {
                        ChatListBatchOutcome.CHANGED
                    } else {
                        confirmed
                    }
            }
            ChatListBatchResult(outcomes.toMap(), previous.attemptedIds.intersect(targets))
        }

    /** Reads MDK's complete pin universe, not the retained list window, and submits one exact permutation. */
    @Suppress("ReturnCount") // Reject stale native permutations before any write.
    suspend fun movePinnedSelection(
        ids: Set<String>,
        delta: Int,
        owner: ChatListActionOwner,
    ): ChatListPinMoveResult =
        runExclusive(owner, ChatListPinMoveResult.UNAVAILABLE) {
            val order = authoritativePinOrder(owner) ?: return@runExclusive ChatListPinMoveResult.UNAVAILABLE
            val keys = order.map { it.lowercase(Locale.ROOT) }.toSet()
            if (!ids.all { it.lowercase(Locale.ROOT) in keys }) return@runExclusive ChatListPinMoveResult.UNAVAILABLE
            val next = moveSelectedPinnedChats(order, ids, delta)
            if (next == order) return@runExclusive ChatListPinMoveResult.UNCHANGED
            var dispatched = false
            val state =
                runCatchingCancellable {
                    controller.appState.marmotIo {
                        if (controller.chatListActionIsCurrent(owner)) {
                            dispatched = true
                            setPinnedChatOrder(owner.accountRef, next)
                        } else {
                            null
                        }
                    }
                }.getOrNull()
            if (!dispatched) return@runExclusive ChatListPinMoveResult.UNAVAILABLE
            if (!controller.chatListActionIsCurrent(owner)) return@runExclusive ChatListPinMoveResult.UNCONFIRMED
            val confirmed =
                state?.orderedGroupIds ?: runCatchingCancellable { authoritativePinOrder(owner) }.getOrNull()
            if (confirmed == null || !controller.chatListActionIsCurrent(owner)) {
                return@runExclusive ChatListPinMoveResult.UNCONFIRMED
            }
            controller.applyPinState(ChatPinStateFfi(confirmed))
            val confirmedKeys = confirmed.map { it.lowercase(Locale.ROOT) }
            val requestedKeys = next.map { it.lowercase(Locale.ROOT) }
            if (confirmedKeys == requestedKeys) {
                ChatListPinMoveResult.MOVED
            } else {
                ChatListPinMoveResult.UNAVAILABLE
            }
        }

    private inline fun <T> runExclusive(
        owner: ChatListActionOwner,
        unavailable: T,
        block: () -> T,
    ): T {
        if (inProgress || !controller.chatListActionIsCurrent(owner)) return unavailable
        inProgress = true
        try {
            return block()
        } finally {
            inProgress = false
        }
    }

    /**
     * Shares the existing whole-selection overlay owner rather than introducing a second archive flow.
     * Classify the complete scope before its shared overlay; fence ownership before and after native reads.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    private suspend fun runChatListArchiveBatch(
        targets: List<String>,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
        onProgress: (Int, Int) -> Unit,
    ): ChatListBatchResult {
        val outcomes = targets.associateWith { ChatListBatchOutcome.NOT_STARTED }.toMutableMap()
        val attemptedIds = mutableSetOf<String>()
        val timedOutIds = mutableSetOf<String>()
        val rows = mutableListOf<ChatListRowFfi>()
        for (id in targets) {
            if (!controller.chatListActionIsCurrent(owner)) break
            val read =
                runCatchingCancellable {
                    val loaded =
                        withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) {
                            listOf(controller.liveSubscriptions.presentedRowByGroup?.invoke(owner.accountRef, id))
                        } ?: error("Native chat lookup timed out")
                    loaded.single()?.also { row ->
                        check(row.row.groupIdHex.equals(id, ignoreCase = true))
                    }
                }
            if (!controller.chatListActionIsCurrent(owner)) break
            val row = read.getOrNull()
            if (read.isFailure) {
                outcomes[id] = ChatListBatchOutcome.FAILED
            } else if (row == null) {
                outcomes[id] = ChatListBatchOutcome.SKIPPED
            } else {
                val disposition = chatListBatchDisposition(row, command)
                if (disposition == null) rows += row.row else outcomes[id] = disposition
            }
        }
        if (controller.chatListActionIsCurrent(owner)) {
            val commitContext = currentCoroutineContext()
            val commitIsCurrent = { commitContext.isActive && controller.chatListActionIsCurrent(owner) }
            controller.archiveActions.setArchivedRows(
                owner.accountRef,
                owner.bindEpoch,
                ResolvedArchiveRows(rows, commitIsCurrent),
                command == ChatListBatchCommand.ARCHIVE,
                false,
                onAttempted = { id ->
                    val key = id.lowercase(Locale.ROOT)
                    attemptedIds += key
                    outcomes[key] = ChatListBatchOutcome.UNCONFIRMED
                },
                onSettled = { id, changed ->
                    if (commitIsCurrent()) {
                        outcomes[id.lowercase(Locale.ROOT)] =
                            if (changed) ChatListBatchOutcome.CHANGED else ChatListBatchOutcome.UNCONFIRMED
                        onProgress(outcomes.values.count { it != ChatListBatchOutcome.NOT_STARTED }, targets.size)
                    }
                },
                stepTimeoutMillis = CHAT_LIST_BATCH_STEP_TIMEOUT_MS,
                onTimedOut = { id -> timedOutIds += id.lowercase(Locale.ROOT) },
                notifyFailures = false,
            )
        }
        for (id in targets) {
            if (!controller.chatListActionIsCurrent(owner)) break
            // A timed-out native attempt stays uncertain until an explicit read-only Check results.
            if (id in attemptedIds && id !in timedOutIds) {
                val confirmed = reconcileChatListBatchTarget(id, command, owner)
                outcomes[id] =
                    if (confirmed == ChatListBatchOutcome.SATISFIED) ChatListBatchOutcome.CHANGED else confirmed
            }
        }
        return ChatListBatchResult(outcomes.toMap(), attemptedIds.toSet())
    }

    /** Read the captured target again without replaying its native mutation. */
    private suspend fun reconcileChatListBatchTarget(
        id: String,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
    ): ChatListBatchOutcome =
        runCatchingCancellable {
            withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) {
                if (
                    (
                        command == ChatListBatchCommand.PIN ||
                            command == ChatListBatchCommand.UNPIN
                    ) &&
                    !reconcileNativePinState(owner)
                ) {
                    return@withTimeoutOrNull ChatListBatchOutcome.UNCONFIRMED
                }
                val row = controller.liveSubscriptions.presentedRowByGroup?.invoke(owner.accountRef, id)
                if (!controller.chatListActionIsCurrent(owner)) {
                    return@withTimeoutOrNull ChatListBatchOutcome.UNCONFIRMED
                }
                if (row == null) return@withTimeoutOrNull ChatListBatchOutcome.UNCONFIRMED
                check(row.row.groupIdHex.equals(id, ignoreCase = true))
                val disposition = chatListBatchDisposition(row, command)
                if (disposition == ChatListBatchOutcome.SATISFIED) controller.applyChatListActionRow(row.row)
                disposition ?: ChatListBatchOutcome.FAILED
            } ?: ChatListBatchOutcome.UNCONFIRMED
        }.getOrDefault(ChatListBatchOutcome.UNCONFIRMED)

    /** A pin may commit before native row hydration fails; recover all neighbouring positions too. */
    @Suppress("ReturnCount") // Reject stale or unavailable complete pin state before applying a projection.
    private suspend fun reconcileNativePinState(owner: ChatListActionOwner): Boolean {
        val order = authoritativePinOrder(owner) ?: return false
        if (!controller.chatListActionIsCurrent(owner)) return false
        controller.applyPinState(ChatPinStateFfi(order))
        return true
    }

    /** Read the current native pin universe before applying any complete-order projection. */
    @Suppress("ReturnCount") // Refuse retired or unavailable whole-list pin reads before they can alter a projection.
    private suspend fun authoritativePinOrder(owner: ChatListActionOwner): List<String>? {
        if (!controller.chatListActionIsCurrent(owner)) return null
        val rows = controller.liveSubscriptions.presentedChatList?.invoke(owner.accountRef, false) ?: return null
        if (!controller.chatListActionIsCurrent(owner)) return null
        val order =
            rows
                .map { it.row }
                .filter { it.pinned }
                .sortedBy { it.pinnedPosition }
                .map { it.groupIdHex }
        check(order.distinctBy { it.lowercase(Locale.ROOT) }.size == order.size)
        return order
    }

    /** Apply direct state commands after archive and folder requests have selected their dedicated owners. */
    private suspend fun applyChatListBatchCommand(
        item: ChatListItem,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
    ): Boolean =
        when (command) {
            ChatListBatchCommand.READ -> controller.markAllRead(item, owner)
            ChatListBatchCommand.UNREAD -> controller.markUnread(item, owner)
            ChatListBatchCommand.PIN -> controller.setPinned(item, true, owner)
            ChatListBatchCommand.UNPIN -> controller.setPinned(item, false, owner)
            ChatListBatchCommand.MUTE, ChatListBatchCommand.UNMUTE ->
                controller.appState.setConversationMutedAwaited(
                    owner.accountRef,
                    item.group.groupIdHex,
                    command == ChatListBatchCommand.MUTE,
                ) { controller.chatListActionIsCurrent(owner) }
            else -> error("Command $command must use its dedicated batch owner")
        }

    /** Exclude the captured ID only from the still-current captured folder preference owner. */
    @Suppress("ReturnCount") // Guard missing folders and satisfied exclusions before the existing preference mutation.
    private fun excludeChatListBatchTarget(
        id: String,
        folderId: String?,
        owner: ChatListActionOwner,
    ): ChatListBatchOutcome {
        val preferences = controller.appState.chatFolderPreferences
        if (folderId == null || preferences.foldersFor(owner.accountRef).none { it.id == folderId }) {
            return ChatListBatchOutcome.SKIPPED
        }
        if (id in preferences.excludedChats(owner.accountRef, folderId)) return ChatListBatchOutcome.SATISFIED
        if (!controller.chatListActionIsCurrent(owner)) return ChatListBatchOutcome.NOT_STARTED
        return if (preferences.excludeChat(owner.accountRef, folderId, id)) {
            ChatListBatchOutcome.CHANGED
        } else {
            ChatListBatchOutcome.FAILED
        }
    }
}

/** MDK resolved the selection without creating a group or publishing an invite. */
internal class NoGroupMembersSelectedException(
    val outcomes: List<MemberResolutionOutcomeFfi>,
) : IllegalStateException("No selected recipients were available")

/** Captured invocation state only; native membership is re-read before each departure or retry. */
internal class ChatListDepartureAttempt(
    val account: String,
    val groupId: String,
    val activeAccountId: String?,
    val isCurrent: () -> Boolean,
    val onStage: (ChatDepartureStage) -> Unit,
) {
    var members = emptyList<AppGroupMemberRecordFfi>()
    var cleanupOnly = false
    var demoted = false
    var soleMemberResult: Boolean? = null
}

/**
 * Whether a chat's row and the group record cached for it disagree on the invitation being answered. The list
 * shows such a chat as still being checked, because neither snapshot alone can establish consent. A pending row
 * with no cached record is shown as checked too, so it needs the same read: a chat another of the account's
 * devices adds can arrive in the list without its record ever reaching the chats stream.
 */
internal fun invitationSettlementDisagrees(
    rowPendingConfirmation: Boolean,
    cachedPendingConfirmation: Boolean?,
): Boolean = cachedPendingConfirmation?.let { it != rowPendingConfirmation } ?: rowPendingConfirmation

/** One outstanding native read for a row and the cached group it disagreed with, null when none was cached. */
internal class InvitationSettlementRead(
    val cached: AppGroupRecordFfi?,
) {
    var superseded = false
}

/** Re-read only a disagreement. Duplicate snapshots share the read; a replacement waits for its own answer. */
internal fun ChatsController.settleInvitationFromMdk(
    row: ChatListRowFfi,
    read: suspend (String, String) -> AppGroupRecordFfi = { account, groupId ->
        appState.marmotIo { groupDetails(account, groupId).group }
    },
) {
    val account = accountRef ?: return
    val key = chatRowKey(row.groupIdHex)
    val cached = groupRecordsById[row.groupIdHex]
    // Before the group snapshot arrives every row lacks its record, and the snapshot settles those rows itself.
    val disagrees =
        (cached != null || groupRecordsLoaded) &&
            invitationSettlementDisagrees(row.pendingConfirmation, cached?.pendingConfirmation)
    val request = claimInvitationRead(key, cached, disagrees) ?: return
    val epoch = bindEpoch
    recomputeScope.launch {
        try {
            val record = runCatchingCancellable { read(account, row.groupIdHex) }.getOrNull()
            val ownsRead = !request.superseded && isActiveBindEpoch(epoch) && accountRef == account
            val currentRow = chatRowsByGroup[key]
            val sameGroup = groupRecordsById[row.groupIdHex] == request.cached
            if (ownsRead && sameGroup && record?.settlesRow(row, currentRow) == true) {
                // The row stream already owns its newer archive, title and unread values. Only settle the record.
                foldGroup(record)
            }
        } finally {
            if (invitationReads.remove(key, request) && request.superseded && isActiveBindEpoch(epoch)) {
                chatRowsByGroup[key]?.let { settleInvitationFromMdk(it, read) }
            }
        }
    }
}

/** Both row projections must still describe the invitation state returned by MDK. */
private fun AppGroupRecordFfi.settlesRow(
    requested: ChatListRowFfi,
    current: ChatListRowFfi?,
): Boolean =
    groupIdHex == requested.groupIdHex &&
        pendingConfirmation == requested.pendingConfirmation &&
        pendingConfirmation == current?.pendingConfirmation

/**
 * Keeps one reader per group and remembers whether a later stream update retired its evidence: the row and record
 * now agree, or the cached record changed.
 */
private fun ChatsController.claimInvitationRead(
    key: String,
    cached: AppGroupRecordFfi?,
    disagrees: Boolean,
): InvitationSettlementRead? {
    val active = invitationReads[key]
    return if (active == null) {
        InvitationSettlementRead(cached).takeIf { disagrees }?.also { invitationReads[key] = it }
    } else {
        if (!disagrees || active.cached != cached) active.superseded = true
        null
    }
}
