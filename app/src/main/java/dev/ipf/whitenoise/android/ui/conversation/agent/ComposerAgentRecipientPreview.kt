package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentControllerTargetHex

/** The agents the next message addresses. An absent override lets the toolbar show the saved default. */
internal data class ComposerAgentMention(
    val pubkeyHexes: List<String>,
)

internal val LocalComposerAgentMention = staticCompositionLocalOf<ComposerAgentMention?> { null }

/** [addressed] is null until the outgoing draft's recipients resolve. */
internal data class ComposerAgentRecipientPreview(
    val outgoing: String?,
    val addressed: List<String>?,
    val refresh: () -> Unit = {},
    val isCurrent: () -> Boolean,
) {
    /** Checks the submitted text and recipient eligibility against this preview. */
    fun canSend(text: String): Boolean = text == outgoing && addressed != null && isCurrent()
}

/** Reads the outgoing draft only in the composer slot. */
@Composable
internal fun rememberComposerAgentRecipientPreviewSlot(
    controller: ConversationController,
    target: String?,
): @Composable (String) -> ComposerAgentRecipientPreview? =
    remember(controller, target) { { outgoing -> rememberComposerAgentRecipientPreview(controller, target, outgoing) } }

/** Resolves the group agents the outbound draft addresses and pins that route through Send. */
@Composable
@Suppress("ReturnCount") // Direct chats, edits and groups with no eligible agent have no preview.
internal fun rememberComposerAgentRecipientPreview(
    controller: ConversationController,
    target: String?,
    outgoing: String,
): ComposerAgentRecipientPreview? {
    if (controller.isDirectConversation || controller.editingMessageId != null) return null
    val appState = controller.appState
    val savedTarget = appState.currentControllerTargetHex(controller)?.lowercase()
    val eligible = (rememberRosterAgents(controller).map(String::lowercase) + listOfNotNull(savedTarget)).distinct()
    if (eligible.isEmpty()) return null
    val attempt = remember(outgoing) { mutableIntStateOf(0) }
    val resolved = rememberComposerAgentMentions(controller, target, outgoing, attempt.intValue)
    val replyAuthor = controller.replyingTo?.sender?.lowercase()
    val addressed =
        resolved.mentions?.let { mentions ->
            // An empty draft is not parsed; the saved default gets the next message unless a reply names an agent.
            eligible
                .filter { it == replyAuthor || it in mentions }
                .ifEmpty { listOfNotNull(savedTarget.takeIf { outgoing.isBlank() }) }
        }
    return ComposerAgentRecipientPreview(
        outgoing,
        addressed,
        refresh = { attempt.intValue += 1 },
        isCurrent = resolved.isCurrent,
    )
}
