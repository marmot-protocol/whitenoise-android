package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState

/** Rewrites the conversation's search state. */
internal typealias SearchStateUpdate = (GlobalSearchState) -> GlobalSearchState

/** The screen's own operations that the top and bottom bars call from their event handlers. */
internal interface ConversationBarActions {
    fun deleteBatch(
        attempts: List<BatchDeleteAttempt>,
        priorRetryState: BatchDeleteRetryState?,
    )

    fun stepSearchMatch(forward: Boolean)

    fun scrollAnchor(): ConversationScrollAnchor

    fun revealSent()

    fun confirmAndSend(
        caption: String,
        onResult: (Boolean) -> Unit,
        onCaptionSettled: () -> Unit,
    )

    fun hasLocationPermission(permission: String): Boolean

    fun updateSearch(transform: SearchStateUpdate)

    fun toggleReadAloud(on: Boolean?)

    fun reviewAgentItem(messageId: String)

    fun openAgentThread(taskId: String)
}

/**
 * Returns one instance for the life of the screen that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition. Passing a reference to each local function
 * instead would make the compiler memoize every one against everything it captures, all inside
 * the screen's single composable method.
 */
@Composable
internal fun rememberLatestConversationBarActions(latest: ConversationBarActions): ConversationBarActions {
    val current = rememberUpdatedState(latest)
    return remember(current) { LatestConversationBarActions(current) }
}

private class LatestConversationBarActions(
    private val current: State<ConversationBarActions>,
) : ConversationBarActions {
    override fun deleteBatch(
        attempts: List<BatchDeleteAttempt>,
        priorRetryState: BatchDeleteRetryState?,
    ) = current.value.deleteBatch(attempts, priorRetryState)

    override fun stepSearchMatch(forward: Boolean) = current.value.stepSearchMatch(forward)

    override fun scrollAnchor(): ConversationScrollAnchor = current.value.scrollAnchor()

    override fun revealSent() = current.value.revealSent()

    override fun confirmAndSend(
        caption: String,
        onResult: (Boolean) -> Unit,
        onCaptionSettled: () -> Unit,
    ) = current.value.confirmAndSend(caption, onResult, onCaptionSettled)

    override fun hasLocationPermission(permission: String): Boolean = current.value.hasLocationPermission(permission)

    override fun updateSearch(transform: SearchStateUpdate) = current.value.updateSearch(transform)

    override fun toggleReadAloud(on: Boolean?) = current.value.toggleReadAloud(on)

    override fun reviewAgentItem(messageId: String) = current.value.reviewAgentItem(messageId)

    override fun openAgentThread(taskId: String) = current.value.openAgentThread(taskId)
}
