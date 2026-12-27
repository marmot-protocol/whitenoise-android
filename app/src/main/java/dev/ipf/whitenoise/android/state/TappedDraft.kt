package dev.ipf.whitenoise.android.state

/** This chat's draft as Send was tapped, before the send waits for anything. */
internal fun ConversationController.tappedDraft() = appState.captureDraftForSend(boundAccountRef, group.groupIdHex)

/**
 * The draft that a send tapped with [tapped] may clear once its checks are done. Files stored meanwhile belong to that
 * send, so they count, but a changed text or translation does not and leaves the newer draft alone. A send that never
 * waited has no [tapped] draft and takes the current one.
 */
internal fun ConversationController.draftToClear(tapped: DraftSendClearToken?): DraftSendClearToken? {
    if (tapped == null) return tappedDraft()
    val drafts = appState.messageDraftRepository.coordinated
    val ownsText = drafts.isTextCurrent(tapped.accountRef, tapped.groupIdHex, tapped.generation)
    val current = if (ownsText) appState.captureDraftForSend(tapped.accountRef, tapped.groupIdHex) else null
    return current?.copy(translationEdit = tapped.translationEdit) ?: tapped
}
