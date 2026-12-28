package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.enqueueVisibleReadUpTo
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.state.reportVisibleMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Submits settled anchors only from a resumed, unlocked screen that owns the visible account and group.
 * Visibility reentry and native manual-reminder changes retry reads without scrolling.
 * Lets the next visible read start while native writes and window-anchor reports are still settling.
 */
@Composable
internal fun observeConversationVisibleReads(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    lifecycleOwner: LifecycleOwner?,
    readAnchor: () -> String?,
) {
    val resumed =
        lifecycleOwner
            ?.lifecycle
            ?.currentStateFlow
            ?.collectAsState()
            ?.value == Lifecycle.State.RESUMED
    val currentResumed by rememberUpdatedState(resumed)
    val currentReadAnchor by rememberUpdatedState(readAnchor)
    LaunchedEffect(controller, lifecycleOwner) {
        val windowAnchors = Channel<VisibleRead>(Channel.CONFLATED)
        launch { controller.reportVisibleReads(windowAnchors) }
        // Whether the row is still the newest travels with a read but never starts another. Nulls stay in the
        // comparison so hiding and showing the conversation still retries the same read. Conflate after comparing
        // so snapshot observation can retain the latest read while the visit-start cursor is being initialized.
        snapshotFlow {
            val visible =
                appState.isConversationReadVisible(controller.boundAccountRef.orEmpty(), controller.group.groupIdHex)
            if (currentResumed && visible) {
                currentReadAnchor()?.let {
                    val manuallyUnread = controller.latestChatListRow?.manuallyMarkedUnread
                    VisibleRead(
                        key = Triple(it, manuallyUnread, controller.window.readySubscription),
                        newest = it == controller.newestRetainedMessageId(),
                    )
                }
            } else {
                null
            }
        }.distinctUntilChanged { old, new -> old?.key == new?.key }
            .conflate()
            .filterNotNull()
            .collect { read ->
                val messageId = read.key.first
                if (messageId.isNotBlank()) {
                    controller.enqueueVisibleReadUpTo(messageId)
                    windowAnchors.trySend(read)
                }
            }
    }
}

/** Reports each changed anchor once per ready subscription, even if a manual reminder caused another read. */
private suspend fun ConversationController.reportVisibleReads(windowAnchors: ReceiveChannel<VisibleRead>) {
    var lastReportedMessageId: String? = null
    var lastReportedSubscription: ConversationTimelineSubscriptionHandle? = null
    for (read in windowAnchors) {
        val (messageId, _, subscription) = read.key
        if (
            (messageId != lastReportedMessageId || subscription !== lastReportedSubscription) &&
            reportVisibleMessage(messageId, subscription, newestWhenSeen = read.newest)
        ) {
            lastReportedMessageId = messageId
            lastReportedSubscription = subscription
        }
    }
}

/** One settled read: its dedupe [key] and whether its message was the newest retained row when the reader saw it. */
private data class VisibleRead(
    val key: Triple<String, Boolean?, ConversationTimelineSubscriptionHandle?>,
    val newest: Boolean,
)

/**
 * The newest row the transcript shows that MDK issued: rows it never shows, such as edits, and optimistic rows whose
 * local ids MDK never reports are skipped, matching the rows the read anchor is chosen from.
 */
private fun ConversationController.newestRetainedMessageId(): String? {
    val hidden = unpublishedLocalHideIds()
    return timeline
        .lastOrNull {
            val id = it.record.messageIdHex
            id !in hidden && conversationTimelineRowVisible(it) && retainsTimelineRecord(id)
        }?.record
        ?.messageIdHex
}
