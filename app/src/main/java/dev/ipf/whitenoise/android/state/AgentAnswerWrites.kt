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
