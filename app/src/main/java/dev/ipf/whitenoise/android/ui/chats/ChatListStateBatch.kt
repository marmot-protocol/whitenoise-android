package dev.ipf.whitenoise.android.ui.chats

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListBatchCommand
import dev.ipf.whitenoise.android.state.ChatListBatchOutcome
import dev.ipf.whitenoise.android.state.ChatListBatchResult
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import java.util.concurrent.atomic.AtomicBoolean

/** Owns the captured chat-list batch and keeps its recovery independent of the visible selection. */
internal class ChatListStateBatch(
    private val controller: ChatsController,
    private val batchScope: AtomicBoolean,
    private val pinFollow: ChatPinFollowOwner,
    private val selectedChatIds: Set<String>,
    private val completeSelection: State<ChatListCompleteSelection?>,
) {
    private var pendingStateBatch by mutableStateOf<PendingChatListBatch?>(null)
    private var directBatchResult by mutableStateOf<ChatListBatchResult?>(null)
    private var directBatchAttempt by mutableIntStateOf(0)
    private var directBatchChecking by mutableStateOf(false)
    private var directBatchRunning by mutableStateOf(false)

    val hasPendingBatch: Boolean get() = pendingStateBatch != null

    /** Capture the selected IDs and owner before any native action can change the visible filter. */
    fun start(command: ChatListBatchCommand) {
        if (
            pendingStateBatch != null ||
            controller.chatListBatchInProgress ||
            completeSelection.value?.resolved == false
        ) {
            return
        }
        val owner = controller.captureChatListActionOwner { batchScope.get() }
        if (owner == null || !controller.chatListActionIsCurrent(owner)) return
        directBatchResult = null
        directBatchAttempt = 0
        directBatchChecking = false
        directBatchRunning = true
        pendingStateBatch =
            PendingChatListBatch(
                selectedChatIds.toList(),
                command,
                owner,
                followScope = pinFollow.currentScope.takeIf { command == ChatListBatchCommand.PIN },
                completeScope = completeSelection.value?.takeIf { it.resolved }?.scope,
            )
    }

    /** Captures the selected IDs for the folder exclusion dialog. */
    fun startFolderExclusion(folderId: String) {
        val owner = controller.captureChatListActionOwner { batchScope.get() }
        if (
            owner != null &&
            pendingStateBatch == null &&
            controller.chatListActionIsCurrent(owner)
        ) {
            pendingStateBatch =
                PendingChatListBatch(
                    selectedChatIds.toList(),
                    ChatListBatchCommand.EXCLUDE_FOLDER,
                    owner,
                    folderId,
                )
        }
    }

    /** Runs a captured state command or shows the folder exclusion dialog at the screen's batch call site. */
    @Suppress("FunctionNaming")
    @Composable
    @NonRestartableComposable
    fun BatchEffect(
        appState: WhiteNoiseAppState,
        resources: Resources,
    ) {
        pendingStateBatch?.let { request ->
            if (request.command == ChatListBatchCommand.EXCLUDE_FOLDER) {
                ChatListBatchDialog(request, controller) { pendingStateBatch = null }
            } else {
                // This owner and immutable capture outlive selected rows leaving the active filter.
                LaunchedEffect(request, directBatchAttempt) {
                    runDirectBatch(request, appState, resources)
                }
            }
        }
    }

    /** Shows recovery in the top bar even when the captured rows leave the selection or filter. */
    @Suppress("FunctionNaming")
    @Composable
    @NonRestartableComposable
    fun RecoveryControls() {
        val recoveryRequest = pendingStateBatch
        val recoveryResult = directBatchResult
        if (
            recoveryRequest != null &&
            recoveryResult != null &&
            recoveryRequest.command != ChatListBatchCommand.EXCLUDE_FOLDER
        ) {
            ChatListBatchRecoveryControls(
                command = recoveryRequest.command,
                result = recoveryResult,
                current = controller.chatListActionSessionIsCurrent(recoveryRequest.owner),
                running = directBatchRunning,
                onCheck = {
                    if (!directBatchRunning && controller.chatListActionIsCurrent(recoveryRequest.owner)) {
                        directBatchRunning = true
                        directBatchChecking = true
                        directBatchAttempt++
                    }
                },
                onRetry = {
                    if (!directBatchRunning && controller.chatListActionIsCurrent(recoveryRequest.owner)) {
                        directBatchRunning = true
                        directBatchChecking = false
                        directBatchAttempt++
                    }
                },
                onDismiss = {
                    if (!directBatchRunning) {
                        directBatchResult = null
                        pendingStateBatch = null
                    }
                },
            )
        }
    }

    private suspend fun runDirectBatch(
        request: PendingChatListBatch,
        appState: WhiteNoiseAppState,
        resources: Resources,
    ) {
        directBatchRunning = true
        try {
            val previous = directBatchResult
            val attempt = nextDirectAttempt(request, previous)
            if (controller.chatListActionSessionIsCurrent(request.owner)) {
                val result =
                    if (attempt == null && previous == null) {
                        ChatListBatchResult(
                            request.ids.associateWith {
                                ChatListBatchOutcome.NOT_STARTED
                            },
                        )
                    } else {
                        (previous ?: ChatListBatchResult(emptyMap())).withAttempt(attempt)
                    }
                directBatchResult = result
                pinFollow.issue(request.followScope, newlyConfirmedPins(request.command, previous, attempt))
                if (!result.needsRecovery) {
                    directBatchResult = null
                    pendingStateBatch = null
                } else if (previous == null) {
                    appState.presentTransient(
                        resources.getString(R.string.toast_couldnt_update_chat),
                        kind = TransientNoticeKind.Information,
                    )
                }
            } else {
                directBatchResult = null
                pendingStateBatch = null
            }
        } finally {
            directBatchChecking = false
            directBatchRunning = false
        }
    }

    private suspend fun nextDirectAttempt(
        request: PendingChatListBatch,
        previous: ChatListBatchResult?,
    ): ChatListBatchResult? {
        if (directBatchChecking && previous != null) {
            return controller.reconcileChatListBatch(previous, request.command, request.owner)
        }

        // A complete selection first drops chats that have since left its native view;
        // without that answer nothing starts, so stale unloaded IDs are never commanded.
        val completeScope = request.completeScope
        val ids =
            when {
                previous != null -> previous.retryIds
                completeScope == null -> request.ids
                else ->
                    runCatchingCancellable {
                        resolveCompleteChatListIds {
                            controller.revalidateCompleteChatListIds(
                                completeScope,
                                request.ids,
                                request.owner,
                            )
                        }
                    }.getOrNull()
            }
        return ids?.let { controller.runChatListBatch(it, request.command, request.owner) }
    }
}
