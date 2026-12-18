package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal data class ComposerAgentRecipientPreview(
    val outgoing: String?,
    val names: List<String>?,
    val hasCaptionedCollection: Boolean,
    val refresh: () -> Unit = {},
    val isCurrent: () -> Boolean,
) {
    fun canSend(text: String): Boolean = text == outgoing && names != null && isCurrent()
}

/** Shows the addressed group agents for the outbound draft and pins that route through Send. */
@Composable
internal fun rememberComposerAgentRecipientPreview(
    controller: ConversationController,
    target: TargetAgent?,
    outgoing: String,
    hasCaptionedCollection: Boolean,
): ComposerAgentRecipientPreview? {
    if (controller.isDirectConversation || controller.editingMessageId != null || !controller.membersLoaded) return null
    val appState = controller.appState
    val savedTarget = appState.currentControllerTargetHex(controller)?.lowercase()
    val eligible = rememberRosterAgents(controller).map(String::lowercase) + listOfNotNull(savedTarget)
    if (eligible.isEmpty()) return null
    val attempt = remember(outgoing) { mutableIntStateOf(0) }
    val resolved = rememberComposerAgentMentions(controller, target, outgoing, attempt.intValue)
    val replyAuthor = controller.replyingTo?.sender?.lowercase()
    val account = controller.conversationAccountRef
    val names =
        resolved.mentions?.let { addressed ->
            eligible.distinct().filter { it == replyAuthor || it in addressed }.map { appState.displayNameForAccount(account, it) }
        }
    return ComposerAgentRecipientPreview(
        outgoing,
        names,
        hasCaptionedCollection,
        refresh = { attempt.intValue += 1 },
        isCurrent = resolved.isCurrent,
    )
}

@Composable
internal fun ComposerAgentRecipientLabel(preview: ComposerAgentRecipientPreview) {
    val names = preview.names
    if (names?.isEmpty() == true) return
    Column(Modifier.padding(horizontal = WhiteNoiseSpacing.FormField, vertical = WhiteNoiseSpacing.Related)) {
        Text(
            text = if (names == null) {
                stringResource(R.string.composer_agent_recipients_checking)
            } else {
                stringResource(R.string.composer_agent_recipients, listNames(names))
            },
            style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (names != null && preview.hasCaptionedCollection) {
            Text(
                text = stringResource(R.string.composer_agent_split_caption),
                modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
