package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
                            val loaded = loadBatchTargetRow(id, command, owner) ?: return@withTimeoutOrNull null
                            val row = loaded.value ?: return@withTimeoutOrNull ChatListBatchOutcome.SKIPPED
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
            ChatListBatchCommand.READ -> controller.markAllRead(item, owner, fromAuthoritativeRow = true)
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

    /** Drains in-flight visible reads before batch Mark unread inspects the authoritative row. */
    private suspend fun loadBatchTargetRow(
        id: String,
        command: ChatListBatchCommand,
        owner: ChatListActionOwner,
    ): AdmittedChatListAction<PresentedChatRowFfi?>? {
        if (command == ChatListBatchCommand.UNREAD) {
            controller.appState.attachedChatList.awaitInFlightVisibleReads(owner.accountRef)
        }
        val row =
            if (controller.chatListActionIsCurrent(owner)) {
                controller.liveSubscriptions.presentedRowByGroup?.invoke(owner.accountRef, id)
            } else {
                return null
            }
        return if (controller.chatListActionIsCurrent(owner)) AdmittedChatListAction(row) else null
    }
}
