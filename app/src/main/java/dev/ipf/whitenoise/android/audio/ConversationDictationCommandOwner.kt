package dev.ipf.whitenoise.android.audio

/**
 * The dictation whose Cancel, Paste and Send the on-screen controls show, and the action generation they were painted
 * at. The controls keep it with what they painted, so that a tap can be told from a tap on an older picture.
 */
internal data class ConversationDictationCommandOwner(
    val sessionId: Long?,
    val actionGeneration: Long,
)

/** Who Cancel, Paste and Send act on now: a waiting recording that owns them, the slot's dictation otherwise. */
internal val ConversationDictationController.commandOwner: ConversationDictationCommandOwner
    get() =
        ConversationDictationCommandOwner(
            sessionId = controlledFollowUp?.sessionId ?: state.sessionId,
            actionGeneration = notificationActionGeneration,
        )

/**
 * Runs [command] for the on-screen controls only while they still show the dictation they were painted for. The slot
 * can change hands between a frame and the tap on it, and the tap would then cancel, paste or send a dictation whose
 * command the person never saw, as a notification action of an older generation would. A caller that painted no owner
 * passes null and is not checked.
 */
internal fun ConversationDictationController.runShownCommand(
    shown: ConversationDictationCommandOwner?,
    command: () -> Unit,
) {
    if (shown != null && shown != commandOwner) {
        conversationDictationDiagnostic("event=completion_action accepted=false reason=stale_controls")
        return
    }
    command()
}
