package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroupOrNull
import dev.ipf.whitenoise.android.state.openRuntimeEventStream
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Finds projected changes that can replace the preview or remove its source message (#4892). */
internal fun profileLastMessageAffectedIds(
    event: MarmotEventFfi,
    accountRef: String,
    groupIdHex: String,
): List<String> {
    val projection = (event as? MarmotEventFfi.ProjectionUpdated)?.update
    val timeline =
        projection
            ?.takeIf { it.accountLabel == accountRef }
            ?.update
            ?.takeIf { it.groupIdHex == groupIdHex } ?: return emptyList()
    return timeline.changes.mapNotNull { change ->
        when (change) {
            is TimelineMessageChangeFfi.Remove -> change.messageIdHex
            is TimelineMessageChangeFfi.Upsert ->
                change.message.messageIdHex.takeIf {
                    change.message.deleted ||
                        change.message.invalidationStatus != null ||
                        change.trigger == TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED ||
                        change.trigger == TimelineUpdateTriggerFfi.SNAPSHOT_REFRESH
                }
        }
    }
}

/** Subscribes before the first read so changes during it can invalidate the selected answer. */
@Composable
internal fun rememberProfileLastMessageRefresh(
    appState: WhiteNoiseAppState,
    controller: ProfileGroupLastMessageController,
    context: ProfileGroupContext?,
    start: (ProfileGroupContext) -> Unit,
) {
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        // An unreadable "Delete for me" list answers null, and the first readable answer retries the lookup (#5909).
        snapshotFlow { appState.hiddenMessageIdsInGroupOrNull(context.accountRef, context.groupIdHex) }
            .collect { hidden ->
                if (hidden == null) return@collect
                if (controller.state == ProfileGroupLastMessageUiState.Unavailable) controller.retry()
                controller.refreshIfShownAffected(hidden)
            }
    }
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        val stream =
            appState.marmotOrNull()?.let {
                runCatchingCancellable { appState.openRuntimeEventStream() }.getOrNull()
            }
        start(context)
        if (stream == null) return@LaunchedEffect
        try {
            runCatchingCancellable {
                while (true) {
                    val event = withContext(Dispatchers.IO) { stream.next() } ?: break
                    controller.refreshIfShownAffected(
                        profileLastMessageAffectedIds(event, context.accountRef, context.groupIdHex),
                    )
                }
            }
        } finally {
            withContext(NonCancellable) { runCatching { stream.destroy() } }
        }
    }
}
