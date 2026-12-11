package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.loadAccountWideForwardTargets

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
