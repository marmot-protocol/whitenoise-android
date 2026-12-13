@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ReactionDetailsState
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor

/**
 * Owns an exact-message read for a chat bubble's or group activity's details sheet, opened on [initialEmoji], clearing
 * [summaryClearance] of reactions when it opens upward and aligning horizontally with [horizontalAlignment].
 */
@Composable
internal fun CompleteReactionDetailsSheet(
    item: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onRemoveOwnReaction: ((String) -> Unit)?,
    onDismissRequest: () -> Unit,
    initialEmoji: String? = null,
    summaryClearance: Dp = ReactionDetailsSummaryClearance,
    horizontalAlignment: ReactionDetailsHorizontalAlignment =
        reactionDetailsAlignmentForMessage(controller.isMessageMine(item.record)),
) {
    val messageId = item.record.messageIdHex
    key(controller, messageId) {
        val details = remember { ReactionDetailsState() }
        var retry by remember { mutableStateOf(0) }
        // Revision changes include identity swaps that leave chip counts and bounded previews unchanged.
        val revision = controller.window.frame?.revision
        val tallies = controller.reactions[messageId]
        LaunchedEffect(revision, item.projected?.reactions, tallies, retry) {
            details.refresh { controller.loadReactionParticipants(messageId) }
        }
        val participants = details.participants?.let { controller.reactionParticipantsFor(messageId, it) }.orEmpty()
        // Keep readiness and emptiness from the same composition. A fast read can finish before an older
        // effect runs; reading live readiness there would pair it with that effect's captured empty list.
        val shouldDismiss = details.ready && participants.isEmpty()
        LaunchedEffect(shouldDismiss) {
            if (shouldDismiss) onDismissRequest()
        }
        ReactionDetailsSheet(
            participants = participants,
            appState = appState,
            readState =
                ReactionDetailsReadState(
                    loading = details.loading,
                    failed = details.failed,
                    hasSnapshot = details.participants != null,
                    onRetry = { retry++ },
                    viewerAccountId = controller.boundAccountIdHex,
                    viewerAccountRef = controller.conversationAccountRef,
                    tallyArtworkIds =
                        remember(tallies) {
                            tallies.orEmpty().associate { it.emoji to it.reactionMessageIdHex }
                        },
                ),
            onRemoveOwnReaction = onRemoveOwnReaction,
            onDismissRequest = onDismissRequest,
            initialEmoji = initialEmoji,
            summaryClearance = summaryClearance,
            horizontalAlignment = horizontalAlignment,
            allowRemoteAvatarFetch = { sender -> !controller.automaticMediaBlockedFor(sender) },
        )
    }
}
