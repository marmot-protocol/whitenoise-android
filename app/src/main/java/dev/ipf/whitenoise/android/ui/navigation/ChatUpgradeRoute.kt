package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.dismissNotificationRouteCardsAsync
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.state.readChatUpgrade

/**
 * Reopen a stitched conversation under its real identity so the timeline, drafts and actions use a fresh
 * controller. An unstitched predecessor is re-read on open because the notice can age without a stream event.
 * The shell comes here with the open chat, or with null as soon as it closes, so this also notes each opening.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.FollowChatUpgrade(
    controller: ConversationController?,
    chats: ChatsController,
) {
    NoteVisit(controller)
    if (controller == null || !controller.ownsRetainedForegroundPresentation) return
    val selected = selectedChat.value ?: return
    val previousId = selected.id
    val live = controller.group
    val cached = chats.groupRecordsById[previousId]
    val successor = live.successorGroupIdHex ?: cached?.successorGroupIdHex
    val verified = chats.upgrades.verified[previousId]
    val known = successor != null && successor in chats.groupRecordsById
    val retired = live.reinitialized || cached?.reinitialized == true || selected.group.reinitialized
    if (retired || verified != null || live.isStitchedSuccessorOf(previousId)) {
        LaunchedEffect(controller, previousId, live.groupIdHex, known, verified, chats.boundAccountRef) {
            refreshSelectedChatUpgrade(controller, chats, previousId)
        }
    }
}

/**
 * Tells the chat that the user opened or closed it. A shell that is only gone for a while, because the app is locked or
 * the activity is built anew, closes nothing: its chat goes on where it was.
 */
@Suppress("FunctionNaming")
@Composable
private fun NoteVisit(controller: ConversationController?) {
    val shown = remember { arrayOfNulls<ConversationController>(1) }
    remember(controller) {
        shown[0]?.attachmentPresentation?.endVisit()
        shown[0] = controller?.apply { attachmentPresentation.beginVisit() }
        shown
    }
}

/** Keep the existing route for an unjoined group and never replace a more recent selection. */
private suspend fun MainShellStateHolder.refreshSelectedChatUpgrade(
    controller: ConversationController,
    chats: ChatsController,
    previousId: String,
) {
    val before = controller.group
    val record = chats.readChatUpgrade(previousId) ?: return
    if (!controller.ownsRetainedForegroundPresentation || selectedChat.value?.id != previousId) return
    if (record.isStitchedSuccessorOf(previousId)) {
        chats.accountRef?.let { chats.appState.dismissNotificationRouteCardsAsync(it, previousId) }
        val item =
            chats.chatItemForGroup(record.groupIdHex)
                ?: ChatListItem(
                    group = record,
                    latest = null,
                    otherMemberAccount = null,
                    memberCount = 0,
                    memberSnapshot = null,
                )
        val currentContext = selectedChatOpenContext.value
        val reboundContext =
            currentContext.notificationTarget
                ?.takeIf { it.groupIdHex.equals(previousId, ignoreCase = true) }
                ?.let { currentContext.copy(notificationTarget = it.copy(groupIdHex = record.groupIdHex)) }
                ?: currentContext
        // The replacement happens in the background, so a chat hidden behind the list stays hidden.
        dispatchShellNav(ShellNavEvent.OpenConversation(conversationRoute(item, reboundContext)), reveal = false)
    } else if (record.reinitialized && controller.group == before && before != record) {
        controller.applyGroupState(record)
    }
}

/** Keep immediate restoration for visible rows, deferring only the missing-id lookup to the effect. */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.RestoreChatOnLaunch(
    chats: ChatsController,
    account: String?,
) {
    val owner = account ?: return
    val previous = restoreConversationIfReady(chats, owner) ?: return
    LaunchedEffect(chats, owner, previous, chats.bindEpoch, chats.appState.runtimeGeneration) {
        resolveSavedUpgrade(chats, owner, previous)
    }
}

/** Only the same route, owner and runtime may consume the authenticated replacement after process death. */
internal suspend fun MainShellStateHolder.resolveSavedUpgrade(
    chats: ChatsController,
    owner: String,
    previous: String,
) {
    val revision = shellNavigator.revision
    val epoch = chats.bindEpoch
    val generation = chats.appState.runtimeGeneration
    val record = chats.readChatUpgrade(previous)
    val current =
        chats.isActiveBindEpoch(epoch) &&
            chats.boundAccountRef == owner &&
            chats.appState.activeAccountRef == owner &&
            chats.appState.runtimeGeneration == generation &&
            shellNavigator.revision == revision
    if (current) {
        val replacement = record?.takeIf { it.isStitchedSuccessorOf(previous) }?.groupIdHex
        finishSavedChat(previous, owner, replacement?.let(chats::chatItemForGroup))
    }
}
