package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.markNotificationMessageRead
import java.util.concurrent.atomic.AtomicBoolean

internal data class NotificationReadThroughTarget(
    val accountRef: String,
    val groupIdHex: String,
    val messageIdHex: String,
)

/**
 * Commits a notification tap's durable read cursor exactly once, regardless of
 * whether the screen captures its unread boundary, backs out, or is replaced.
 */
internal class NotificationReadThroughCommitter(
    private val target: NotificationReadThroughTarget?,
) {
    private val committed = AtomicBoolean(false)

    fun commit(onCommit: (NotificationReadThroughTarget) -> Unit) {
        val resolved = target ?: return
        if (committed.compareAndSet(false, true)) onCommit(resolved)
    }
}

/** Makes app backgrounding and route disposal durability fallbacks for a pending notification read. */
@Composable
@Suppress("FunctionNaming")
internal fun NotificationReadThroughCommitOnDispose(
    committer: NotificationReadThroughCommitter,
    onCommit: (NotificationReadThroughTarget) -> Unit,
    lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
) {
    val currentOnCommit by rememberUpdatedState(onCommit)
    DisposableEffect(committer, lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) committer.commit(currentOnCommit)
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            committer.commit(currentOnCommit)
        }
    }
}

/** Creates the read-through action for this exact conversation opening. */
@Composable
internal fun rememberNotificationReadThrough(
    appState: WhiteNoiseAppState,
    content: ConversationTransitionContent,
): () -> Unit {
    val committer =
        remember(
            content.controller,
            content.openContext.notificationOpenRequestId,
            content.openContext.notificationRouteTraceRequestId,
            content.openContext.notificationReadThroughMessageId,
        ) {
            val messageId = content.openContext.notificationReadThroughMessageId?.takeIf { it.isNotBlank() }
            NotificationReadThroughCommitter(
                messageId?.let {
                    NotificationReadThroughTarget(content.accountRef, content.chat.group.groupIdHex, it)
                },
            )
        }
    val onCommit: (NotificationReadThroughTarget) -> Unit = { target ->
        appState.launchMutation {
            appState.markNotificationMessageRead(
                accountRef = target.accountRef,
                groupIdHex = target.groupIdHex,
                messageIdHex = target.messageIdHex,
            )
        }
    }
    NotificationReadThroughCommitOnDispose(committer, onCommit)
    return { committer.commit(onCommit) }
}
