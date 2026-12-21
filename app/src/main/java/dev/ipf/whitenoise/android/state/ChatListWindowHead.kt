package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListViewFfi

/** Returns the installed head frame or the current live frame if the native command lost a race. */
internal suspend fun ChatsController.returnChatListToTopFrame(view: ChatListViewFfi): ChatListFrameMark? {
    val windows = chatListWindows
    val account = accountRef
    if (windows == null || account == null) return null
    var observedSequence: ULong? = null
    val returned = windows.returnToTop(view) { sequence -> observedSequence = sequence }
    val mark = ChatListFrameMark(windows, windows.currentRevision, observedSequence)
    return if (returned == null) {
        mark.takeIf { !windows.closed && chatListWindows === windows }
    } else {
        mark.takeIf { applyChatListWindowRows(account, windows) }
    }
}

/** A shifted or not-yet-presented head must reach the list before a jump can land on it. */
@Suppress("ReturnCount")
internal fun ChatsController.chatListHeadTarget(view: ChatListViewFfi): ChatListHeadTarget? {
    val windows = chatListWindows ?: return null
    val position = windows.position(view) ?: return null
    val presentedRevision = presentedChatListFrame?.takeIf { it.windows === windows }?.revision
    val headSince = position.headSinceRevision
    if (headSince != null && presentedRevision != null && presentedRevision >= headSince) return null
    val mark = ChatListFrameMark(windows, position.revision, position.sequence)
    return ChatListHeadTarget(mark, needsReturn = headSince == null)
}

/** Waits for the selected view's head or identifies a replacement that can retry the request. */
internal fun ChatsController.chatListHeadReadiness(
    view: ChatListViewFfi,
    mark: ChatListFrameMark,
): ChatListHeadReadiness? {
    val presented = presentedChatListFrame
    val position = mark.windows.position(view)
    val observedSequence = mark.observedSequence
    return when {
        chatListWindows !== mark.windows || position == null -> ChatListHeadReadiness.Retired
        position.headSinceRevision != null ->
            ChatListHeadReadiness.Presented.takeIf {
                presented?.windows === mark.windows && presented.revision >= position.revision
            }
        observedSequence != null && position.sequence > observedSequence -> ChatListHeadReadiness.Retry
        else -> null
    }
}
