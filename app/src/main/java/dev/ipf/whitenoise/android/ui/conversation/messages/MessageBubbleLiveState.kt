package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * One message's share of the chat-wide deletions, edits and reactions.
 *
 * Compose tracks a map or set read as a read of the whole collection, a snapshot map included, so a bubble that looks
 * itself up directly is redrawn whenever any message changes. Each value here is derived for [messageIdHex] alone and
 * reaches the bubble only when that value is different.
 */
internal class MessageBubbleLiveState(
    controller: ConversationController,
    messageIdHex: String,
) {
    /** This account removed the message, or a deletion it asked for is still under way. */
    val deletedHere by derivedStateOf { MessageProjector.isDeleted(messageIdHex, controller.deletedMessageIds) }

    /** The latest edit of the message, or null while it has none. */
    val edit by derivedStateOf { controller.editsByTarget[messageIdHex] }

    /** The reaction chips of the message, including this account's own pending ones. */
    val reactions by derivedStateOf { controller.reactions[messageIdHex].orEmpty() }
}

/** Keeps the live state of one message for as long as the bubble shows that message. */
@Composable
internal fun rememberMessageBubbleLiveState(
    controller: ConversationController,
    messageIdHex: String,
): MessageBubbleLiveState = remember(controller, messageIdHex) { MessageBubbleLiveState(controller, messageIdHex) }
