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
 * The recordings of [chat] that no notice has mentioned and nobody has seen there yet. The composer of that chat reads
 * this to know for which of them the time in front of someone still counts.
 */
internal fun ConversationDictationController.unseenRecoveriesOf(chat: ConversationDictationKey): List<Long> =
    unseenRecoverySessions.filter { sessionId ->
        waitingFailure(sessionId)?.target?.matchesConversation(chat.accountRef, chat.groupIdHex) == true
    }

/**
 * Someone had the Retry and Discard of these recordings of [chat] in front of them, so no notice has to mention them
 * any more. Being in the chat is not enough: a search, chat info or another page takes the place of the composer.
 */
internal fun ConversationDictationController.onRecoveriesSeen(
    chat: ConversationDictationKey,
    sessionIds: List<Long>,
) {
    if (landing?.chat == chat) unseenRecoverySessions.removeAll(sessionIds)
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
