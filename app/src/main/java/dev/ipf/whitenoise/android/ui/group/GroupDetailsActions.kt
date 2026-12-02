package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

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
}

/**
 * Returns one instance for the life of the screen that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition, so each call reaches the newest local functions.
 */
@Composable
internal fun rememberLatestGroupDetailsActions(latest: GroupDetailsActions): GroupDetailsActions {
    val current = rememberUpdatedState(latest)
    return remember(current) { LatestGroupDetailsActions(current) }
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
}
