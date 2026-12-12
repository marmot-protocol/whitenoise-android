package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.resolveShareDirectGroupId
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.loadAccountWideForwardTargets
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.stageInboundShareForFirstFrame

/** Resolves a visible Direct Share only from the active account's eligible forward targets. */
internal fun MainShellStateHolder.resolveVisibleShareDirectGroupId(
    activeAccountRef: String?,
    runtimeGeneration: Int,
): String? {
    val request = visibleShareRequest
    return if (request == null || request.shortcutId.isNullOrBlank() || activeAccountRef == null) {
        null
    } else {
        val eligibleGroupIds = eligibleShareTargetGroupIds(activeAccountRef, runtimeGeneration)
        if (eligibleGroupIds.isEmpty()) {
            null
        } else {
            resolveShareDirectGroupId(request, activeAccountRef, eligibleGroupIds)
        }
    }
}

/** Returns whether every group in [groupIds] is currently an eligible inbound share target. */
internal fun MainShellStateHolder.areEligibleShareTargets(
    activeAccountRef: String?,
    runtimeGeneration: Int,
    groupIds: List<String>,
): Boolean =
    groupIds.isNotEmpty() &&
        eligibleShareTargetGroupIds(activeAccountRef, runtimeGeneration).let { eligible ->
            groupIds.all { it in eligible }
        }

/** Returns whether [groupIdHex] is currently an eligible retained Direct Share target. */
internal fun MainShellStateHolder.isEligibleShareTarget(
    activeAccountRef: String?,
    runtimeGeneration: Int,
    groupIdHex: String,
): Boolean = areEligibleShareTargets(activeAccountRef, runtimeGeneration, listOf(groupIdHex))

private fun MainShellStateHolder.eligibleShareTargetGroupIds(
    activeAccountRef: String?,
    runtimeGeneration: Int,
): Set<String> {
    val controller = retainedChatsController(activeAccountRef, runtimeGeneration) ?: return emptySet()
    // Observe revision so Compose recomposes when row eligibility changes in place.
    controller.forwardTargetsRevision
    return controller.forwardTargets().mapTo(mutableSetOf()) { it.group.groupIdHex }
}

/** Opens a staged share immediately or leaves an account-switch handoff for the shell to consume. */
@Composable
internal fun stagedShareChatOpener(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    shellStateHolder: MainShellStateHolder,
    openChatForShare: (List<ChatListItem>, String) -> Boolean,
): (String, String, List<String>) -> Unit {
    StagedShareOpenEffect(appState, chatsController, shellStateHolder, openChatForShare)
    var pendingStagedShareOpen by shellStateHolder::pendingStagedShareOpen
    return openStagedShare@{ id, accountRef, groupIds ->
        if (groupIds.isEmpty()) return@openStagedShare
        val otherCount = groupIds.size - 1
        if (accountRef == appState.activeAccountRef) {
            val allChats = chatsController.items + chatsController.archivedItems
            val opened =
                openChatForShare(allChats, groupIds.first()) ||
                    openChatForShare(chatsController.forwardTargets(), groupIds.first())
            if (!opened) {
                appState.present(R.string.toast_notification_conversation_unavailable)
                return@openStagedShare
            }
            if (otherCount > 0) {
                appState.presentTransient(
                    AppText.Plural(R.plurals.toast_share_staged_other_chats, otherCount),
                )
            }
        } else {
            val pending =
                PendingStagedShareOpen(
                    requestId = id,
                    accountRef = accountRef,
                    groupIdHex = groupIds.first(),
                    otherChatCount = otherCount,
                )
            pendingStagedShareOpen = pending
            appState.launchMutation {
                // A newer share retires this open; its delayed switch must then not change the account (#3698).
                appState.setActiveAccount(accountRef, shouldActivate = { pendingStagedShareOpen === pending })
                if (appState.activeAccountRef != accountRef && pendingStagedShareOpen === pending) {
                    pendingStagedShareOpen = null
                }
            }
        }
    }
}

/**
 * Stages an explicit picker share after verifying live target eligibility, presenting
 * conversation unavailability when the account remains valid but a chosen chat is no longer eligible.
 */
internal suspend fun WhiteNoiseAppState.stageExplicitShareToChats(
    chatsController: ChatsController,
    request: ShareRequest,
    accountRef: String,
    groupIds: List<String>,
    ownsShare: (String) -> Boolean,
): Boolean {
    if (groupIds.isEmpty() || !ownsShare(request.requestId)) return false
    val targetsEligible = chatsController.explicitShareTargetEligibility(accountRef, groupIds)
    val stagingResult =
        if (targetsEligible == null) {
            Result.success(false)
        } else {
            runCatchingCancellable {
                stageInboundShareForFirstFrame(
                    accountRef = accountRef,
                    targetGroupIds = groupIds,
                    payload = request.payload,
                    isDestinationEligible = { targetsEligible() },
                    shouldCommit = { ownsShare(request.requestId) },
                )
            }
        }
    val staged = stagingResult.getOrDefault(false)
    if (!staged && ownsShare(request.requestId)) {
        val accountAvailable = accounts.any { it.label == accountRef && it.isSignedInSigningAccount() }
        val toast =
            when {
                stagingResult.isFailure -> R.string.share_import_storage
                accountAvailable && targetsEligible?.invoke() != true ->
                    R.string.toast_notification_conversation_unavailable
                else -> R.string.toast_notification_account_unavailable
            }
        present(toast)
    }
    return staged
}

/**
 * Builds a live eligibility predicate for explicit picker selections on [accountRef], checking
 * retained chats against [ChatsController.forwardTargets] and off-window chats against the
 * account-wide forward-target snapshot so eligible off-window conversations remain shareable.
 */
internal suspend fun ChatsController.explicitShareTargetEligibility(
    accountRef: String,
    groupIds: List<String>,
): (() -> Boolean)? {
    if (groupIds.isEmpty()) return null
    val check: () -> Boolean =
        if (boundAccountRef != accountRef) {
            { true }
        } else {
            val offWindowIds = groupIds.filterNot(::containsGroup)
            val accountWide = if (offWindowIds.isEmpty()) null else loadAccountWideForwardTargets()
            buildExplicitShareTargetCheck(accountRef, groupIds, accountWide)
        }
    return check.takeIf { it() }
}

/** Returns a predicate re-evaluating [groupIds] against retained and [accountWide] forward targets. */
private fun ChatsController.buildExplicitShareTargetCheck(
    accountRef: String,
    groupIds: List<String>,
    accountWide: AccountWideForwardTargets?,
): () -> Boolean =
    {
        if (boundAccountRef != accountRef) {
            false
        } else {
            val retainedEligible = forwardTargets().mapTo(hashSetOf()) { it.group.groupIdHex }
            val accountWideEligible =
                accountWide
                    ?.takeIf { it.hasCurrentMembership }
                    ?.items()
                    ?.mapTo(hashSetOf()) { it.group.groupIdHex }
                    .orEmpty()
            groupIds.all { id ->
                if (containsGroup(id)) id in retainedEligible else id in accountWideEligible
            }
        }
    }

/** Consumes the matching handoff once its account's chat list is ready. */
@Suppress("FunctionNaming")
@Composable
private fun StagedShareOpenEffect(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    shellStateHolder: MainShellStateHolder,
    openChatForShare: (List<ChatListItem>, String) -> Boolean,
) {
    var pendingStagedShareOpen by shellStateHolder::pendingStagedShareOpen
    LaunchedEffect(
        pendingStagedShareOpen,
        appState.activeAccountRef,
        appState.accounts,
        chatsController,
        chatsController.boundAccountRef,
        chatsController.isLoading,
        chatsController.items,
        chatsController.archivedItems,
    ) {
        val pending = pendingStagedShareOpen ?: return@LaunchedEffect
        if (!pending.isFresh()) {
            // A handoff that outlived its share must not open a chat the user has long left.
            pendingStagedShareOpen = null
            return@LaunchedEffect
        }
        if (appState.accounts.none { it.label == pending.accountRef && it.isSignedInSigningAccount() }) {
            pendingStagedShareOpen = null
            appState.present(R.string.toast_notification_account_unavailable)
            return@LaunchedEffect
        }
        if (appState.activeAccountRef != pending.accountRef) return@LaunchedEffect
        val chatListReady =
            chatsController.boundAccountRef == pending.accountRef &&
                !chatsController.isLoading
        if (!chatListReady) return@LaunchedEffect
        val allChats = chatsController.items + chatsController.archivedItems
        pendingStagedShareOpen = null
        val opened =
            openChatForShare(allChats, pending.groupIdHex) ||
                openChatForShare(chatsController.forwardTargets(), pending.groupIdHex)
        if (!opened) {
            appState.present(R.string.toast_notification_conversation_unavailable)
            return@LaunchedEffect
        }
        if (pending.otherChatCount > 0) {
            appState.presentTransient(
                AppText.Plural(R.plurals.toast_share_staged_other_chats, pending.otherChatCount),
            )
        }
    }
}
