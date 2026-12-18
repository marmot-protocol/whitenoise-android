@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.state.mayMentionAgent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** An absent override lets the toolbar show the saved default. A null key suppresses the single-agent badge. */
internal data class ComposerAgentMention(
    val pubkeyHex: String?,
)

internal val LocalComposerAgentMention = staticCompositionLocalOf<ComposerAgentMention?> { null }

internal data class ComposerAgentRecipientPreview(
    val outgoing: String?,
    val names: List<String>?,
    val hasCaptionedCollection: Boolean,
    val refresh: () -> Unit = {},
    val mention: ComposerAgentMention = ComposerAgentMention(null),
    val isCurrent: () -> Boolean,
) {
    /** Checks the submitted text and recipient eligibility against this preview. */
    fun canSend(text: String): Boolean = text == outgoing && names != null && isCurrent()
}

/** Reads the outgoing draft only in the composer slot and includes caption splitting for attachment collections. */
@Composable
internal fun rememberComposerAgentRecipientPreviewSlot(
    controller: ConversationController,
    target: String?,
    hasAttachmentCollection: Boolean,
): @Composable (String) -> ComposerAgentRecipientPreview? =
    remember(controller, target, hasAttachmentCollection) {
        { outgoing ->
            val splitCaption = outgoing.isNotBlank() && controller.replyingTo == null && hasAttachmentCollection
            rememberComposerAgentRecipientPreview(controller, target, outgoing, splitCaption)
        }
    }

/** Shows the addressed group agents for the outbound draft and pins that route through Send. */
@Composable
@Suppress("ReturnCount") // Direct chats, edits and groups with no eligible agent have no preview.
internal fun rememberComposerAgentRecipientPreview(
    controller: ConversationController,
    target: String?,
    outgoing: String,
    hasCaptionedCollection: Boolean,
): ComposerAgentRecipientPreview? {
    if (controller.isDirectConversation || controller.editingMessageId != null) return null
    val appState = controller.appState
    val savedTarget = appState.currentControllerTargetHex(controller)?.lowercase()
    val eligible = (rememberRosterAgents(controller).map(String::lowercase) + listOfNotNull(savedTarget)).distinct()
    if (eligible.isEmpty()) return null
    val attempt = remember(outgoing) { mutableIntStateOf(0) }
    val resolved = rememberComposerAgentMentions(controller, target, outgoing, attempt.intValue)
    val replyAuthor = controller.replyingTo?.sender?.lowercase()
    val account = controller.conversationAccountRef
    val mentions = resolved.mentions
    val names =
        mentions?.let { addressed ->
            eligible.filter { it == replyAuthor || it in addressed }.map { appState.displayNameForAccount(account, it) }
        }
    val mention =
        when {
            mentions?.isNotEmpty() == true -> eligible.singleOrNull { it in mentions }
            replyAuthor in eligible -> null
            !outgoing.mayMentionAgent() -> savedTarget
            else -> null
        }
    return ComposerAgentRecipientPreview(
        outgoing,
        names,
        hasCaptionedCollection,
        refresh = { attempt.intValue += 1 },
        mention = ComposerAgentMention(mention),
        isCurrent = resolved.isCurrent,
    )
}

/** Shows named recipients and whether Send will put the caption in a separate message. */
@Composable
internal fun ComposerAgentRecipientLabel(preview: ComposerAgentRecipientPreview) {
    val names = preview.names
    if (names?.isEmpty() == true) return
    Column(Modifier.padding(horizontal = WhiteNoiseSpacing.FormField, vertical = WhiteNoiseSpacing.Related)) {
        Text(
            text =
                if (names == null) {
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
