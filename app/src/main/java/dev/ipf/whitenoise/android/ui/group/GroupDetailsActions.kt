package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.ConversationController

/** The details screen's own operations that its sheets and dialogs call from their event handlers. */
internal interface GroupDetailsActions {
    /** Runs a group mutation under the shared lock, recording the action and target for the row status. */
    fun runMutation(
        action: GroupMutationAction,
        mutation: suspend () -> Boolean,
        target: String? = null,
        onSuccess: () -> Unit = {},
        onAccepted: () -> Unit = {},
    )

    /** Opens the abandonment review for this exact conversation under the current account. */
    fun reviewAbandonment()

    /** Routes Leave to the confirm dialog that fits the account's role in the group. */
    fun requestLeave(displayName: String)

    /** Writes the conversation transcript to a file and opens the share sheet for it. */
    fun exportTranscript()
}

/**
 * Returns one instance per [controller] that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition, so each call reaches the newest local functions.
 * A callback kept from before a controller change keeps the old forwarder, which stops following
 * [latest] and still reaches the operations built for that controller.
 */
@Composable
internal fun rememberLatestGroupDetailsActions(
    controller: ConversationController,
    latest: GroupDetailsActions,
): GroupDetailsActions =
    key(controller) {
        val current = rememberUpdatedState(latest)
        remember(current) { LatestGroupDetailsActions(current) }
    }

private class LatestGroupDetailsActions(
    private val current: State<GroupDetailsActions>,
) : GroupDetailsActions {
    override fun runMutation(
        action: GroupMutationAction,
        mutation: suspend () -> Boolean,
        target: String?,
        onSuccess: () -> Unit,
        onAccepted: () -> Unit,
    ) = current.value.runMutation(action, mutation, target, onSuccess, onAccepted)

    override fun reviewAbandonment() = current.value.reviewAbandonment()

    override fun requestLeave(displayName: String) = current.value.requestLeave(displayName)

    override fun exportTranscript() = current.value.exportTranscript()
}
