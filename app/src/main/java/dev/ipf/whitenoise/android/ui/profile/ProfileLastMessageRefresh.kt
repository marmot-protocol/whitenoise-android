package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroup
import dev.ipf.whitenoise.android.ui.chats.observeLibraryChanges
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

/**
 * Whether a projection update removes the shown message for [accountRef]/[groupIdHex]: an MDK
 * removal, or an upsert reporting it deleted or invalidated on a losing branch (#4892). Live edits
 * and reactions to the shown message do not affect it — its id and eligibility are unchanged.
 */
internal fun profileLastMessageInvalidated(
    event: MarmotEventFfi,
    accountRef: String,
    groupIdHex: String,
    shownMessageIdHex: String,
): Boolean {
    val update = (event as? MarmotEventFfi.ProjectionUpdated)?.update
    return update != null &&
        update.accountLabel == accountRef &&
        update.update.groupIdHex == groupIdHex &&
        update.update.changes.any { change ->
            when (change) {
                is TimelineMessageChangeFfi.Remove ->
                    change.messageIdHex.equals(shownMessageIdHex, ignoreCase = true)
                is TimelineMessageChangeFfi.Upsert ->
                    change.message.messageIdHex.equals(shownMessageIdHex, ignoreCase = true) &&
                        (change.message.deleted || change.message.invalidationStatus != null)
            }
        }
}

/**
 * Keeps an open profile's last-message row truthful (#4892): a locally hidden shown message or a
 * remotely deleted/invalidated one revokes the row and re-reads at once. Both signals are read
 * from app state/runtime, so the sheet works opened from the roster with no conversation attached.
 * Triggers are narrowed to the shown message and coalesced, so a refresh costs at most one extra
 * bounded lookup and never fires for unrelated group activity.
 */
@Composable
internal fun rememberProfileLastMessageRefresh(
    appState: WhiteNoiseAppState,
    controller: ProfileGroupLastMessageController,
    context: ProfileGroupContext?,
) {
    // Hidden-for-me: the first emission is the set the initial read already used, so skip it.
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        snapshotFlow { appState.hiddenMessageIdsInGroup(context.accountRef, context.groupIdHex) }
            .drop(1)
            .distinctUntilChanged()
            .collect { hidden -> controller.refreshIfShownAffected(hidden) }
    }
    val runtime = appState.marmotOrNull()
    val wakeups = remember(controller) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(controller) {
        for (ignored in wakeups) {
            val shown = (controller.state as? ProfileGroupLastMessageUiState.Found)?.messageIdHex
            if (shown != null) controller.refreshIfShownAffected(setOf(shown))
        }
    }
    LaunchedEffect(controller, context, runtime) {
        if (context == null || runtime == null) return@LaunchedEffect
        observeLibraryChanges(
            runtime = runtime,
            account = context.accountRef,
            wakeups = wakeups,
            touched = { event ->
                val shown = (controller.state as? ProfileGroupLastMessageUiState.Found)?.messageIdHex
                shown != null &&
                    profileLastMessageInvalidated(event, context.accountRef, context.groupIdHex, shown)
            },
            wakeOnOpen = { false },
        )
    }
}
