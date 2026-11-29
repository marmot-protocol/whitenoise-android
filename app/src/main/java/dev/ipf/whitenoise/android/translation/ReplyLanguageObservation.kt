package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.flow.distinctUntilChanged

/** A message body's translation identity: the native record epoch and its latest accepted edit. */
internal fun translationSourceRevision(
    record: AppMessageRecordFfi,
    edit: EditState?,
): String = listOf(record.sourceEpoch, edit?.count, edit?.versions?.lastOrNull()?.messageIdHex).joinToString(":")

/** The conversation's view of a message: its current revision, removal, or nothing once outside the loaded window. */
internal sealed interface ObservedMessage {
    data class Present(
        val revision: String,
    ) : ObservedMessage

    data object Removed : ObservedMessage
}

/** How the conversation sees [messageId]: at a revision, removed or expired, or null outside the loaded window. */
internal fun ConversationController.observedMessage(messageId: String): ObservedMessage? {
    val item = timeline.firstOrNull { it.record.messageIdHex == messageId }
    // An expired disappearing row leaves the timeline without an engine removal; the retained row still knows.
    val removed =
        messageId in pendingTimelineRemovedMessageIds ||
            MessageProjector.isDeleted(messageId, deletedMessageIds) ||
            item?.projected?.deleted == true ||
            isRetainedRowGone(messageId)
    return when {
        removed -> ObservedMessage.Removed
        item == null -> null
        else -> ObservedMessage.Present(translationSourceRevision(item.record, editsByTarget[messageId]))
    }
}

/**
 * Retires a selected reply's retained language when the conversation sees that message edited or deleted, including
 * while its bubble is not composed. Scrolling and window changes leave the evidence alone.
 */
internal fun ReplyLanguageEvidence.observe(
    messageId: String,
    observed: ObservedMessage?,
) {
    when (observed) {
        is ObservedMessage.Present -> revisionObserved(messageId, observed.revision)
        ObservedMessage.Removed -> revisionObserved(messageId, null)
        null -> Unit
    }
}

/**
 * Follows the selected reply's observed revision for as long as the conversation route runs it. It selects the same
 * reply as the composer does, so an observation that lands before the composer's selection is not dropped.
 */
internal suspend fun ConversationTranslationSession.observeReplyLanguage(controller: ConversationController) {
    snapshotFlow { controller.replyingTo?.messageIdHex?.let { it to controller.observedMessage(it) } }
        .distinctUntilChanged()
        .collect { observation ->
            observation?.let { (id, seen) ->
                replyLanguage.select(id)
                replyLanguage.observe(id, seen)
            }
        }
}

/** Runs [observeReplyLanguage] for the conversation route while [session] and [controller] stay the same. */
@Composable
@Suppress("FunctionNaming")
internal fun ReplyLanguageObservationEffect(
    session: ConversationTranslationSession,
    controller: ConversationController,
) {
    LaunchedEffect(session, controller) { session.observeReplyLanguage(controller) }
}
