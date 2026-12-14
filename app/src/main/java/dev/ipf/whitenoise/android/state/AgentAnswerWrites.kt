package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** Holds Send while a tapped agent option may still change this conversation's text or caption. */
@Stable
internal class AgentAnswerWrites {
    private var pending by mutableIntStateOf(0)

    /** Read by the button, keyboard and dictation immediately before admitting a send. */
    val inProgress: Boolean get() = pending > 0

    /** Include taps waiting behind an earlier parser read and release each claim even on cancellation. */
    suspend fun track(insert: suspend () -> Unit) {
        pending++
        try {
            insert()
        } finally {
            pending--
        }
    }
}

/** A replacement mounted controller for this account and group uses the same send guard. */
internal fun ConversationController.agentAnswerWrites(): AgentAnswerWrites =
    appState.retainedConversationStates.agentAnswerWrites(boundAccountRef, group.groupIdHex)

/**
 * Capture the text a tap may extend. Attachment preparation advances the draft without replacing its text.
 * Hydration can also publish a share to the store before the editor recomposes, even at the captured generation.
 */
internal fun ConversationController.captureAnswerDraft(text: String): () -> Boolean {
    val account = boundAccountRef ?: return { false }
    val groupId = group.groupIdHex
    val drafts = appState.messageDraftRepository.coordinated
    val generation = drafts.generation(account, groupId)
    return {
        account == appState.activeAccountRef &&
            conversationRuntimeGeneration == appState.runtimeGeneration &&
            drafts.isTextCurrent(account, groupId, generation) &&
            appState.draftFor(account, groupId).orEmpty() == text.ifBlank { "" }
    }
}
