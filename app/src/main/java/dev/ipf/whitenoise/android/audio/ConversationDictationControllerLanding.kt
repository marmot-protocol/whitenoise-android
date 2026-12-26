package dev.ipf.whitenoise.android.audio

/**
 * The shell reports the screen it settled on, and null as soon as it leaves the screen or starts to go elsewhere. That
 * decides whether a recording that failed in the meantime needs a notice.
 */
internal fun ConversationDictationController.onShellLanded(landing: DictationLanding?) {
    this.landing = landing
    mentionUnseenRecovery()
}

/**
 * Whether someone can have the recording of [sessionId] in front of them now: no notice has mentioned it yet, and the
 * chat whose composer offers it is the screen in front. The composer has to know in addition that its card is visible.
 */
internal fun ConversationDictationController.canBeSeenNow(sessionId: Long): Boolean {
    val waiting = waitingFailure(sessionId).takeIf { sessionId in unseenRecoverySessions }
    return waiting != null && landing?.shows(waiting.target) == true
}

/**
 * Someone had the Retry and Discard of exactly this recording in front of them, so no notice has to mention it any
 * more. Being in its chat is not enough: a search, a new dictation or another recording takes the place of its card.
 */
internal fun ConversationDictationController.onRecoverySeen(sessionId: Long) {
    if (canBeSeenNow(sessionId)) unseenRecoverySessions.remove(sessionId)
}

/** The failure of [sessionId] while its recording waits in a chat, in the controller or set aside. */
internal fun ConversationDictationController.waitingFailure(sessionId: Long): ConversationDictationState.Failed? =
    (state as? ConversationDictationState.Failed)?.takeIf { it.sessionId == sessionId && !draftTargetRemoved }
        ?: parkedRecoveries.map { it.failure }.firstOrNull { it.sessionId == sessionId }

/** The screen a person sees after they opened, unlocked or navigated the app. Without a [chat] it is any other one. */
internal data class DictationLanding(
    val chat: ConversationDictationKey?,
) {
    /** Whether that screen is the chat of [target], whose composer shows its own recording. */
    fun shows(target: ConversationDictationTarget): Boolean {
        val own = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
        return chat == own
    }
}
