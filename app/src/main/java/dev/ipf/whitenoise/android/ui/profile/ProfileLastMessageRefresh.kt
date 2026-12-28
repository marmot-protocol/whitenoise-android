package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.RuntimeEventStream
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hasLeftProfileGroup
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroupOrNull
import dev.ipf.whitenoise.android.state.isEligibleGroupMemberMessage
import dev.ipf.whitenoise.android.state.openRuntimeEventStream
import dev.ipf.whitenoise.android.state.rememberHiddenMessageStoreRecoveryRevision
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Finds projected changes that can replace the preview or remove its source message (#4892). */
internal fun profileLastMessageAffectedIds(
    event: MarmotEventFfi,
    accountRef: String,
    groupIdHex: String,
): List<String> =
    event.profileTimelineChanges(accountRef, groupIdHex).mapNotNull { change ->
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

/** The local history order, including a stable message-ID tie break within the same second. */
internal data class ProfileLastMessagePosition(
    val timelineAt: ULong,
    val messageIdHex: String,
) : Comparable<ProfileLastMessagePosition> {
    override fun compareTo(other: ProfileLastMessagePosition): Int {
        val timeOrder = timelineAt.compareTo(other.timelineAt)
        return if (timeOrder == 0) messageIdHex.compareTo(other.messageIdHex) else timeOrder
    }
}

/** Refreshes a settled preview for a new eligible message and withdraws a changed or removed source. */
internal fun ProfileGroupLastMessageController.onProjectionEvent(
    event: MarmotEventFfi,
    context: ProfileGroupContext,
    nowMillis: Long = System.currentTimeMillis(),
) {
    val affected = profileLastMessageAffectedIds(event, context.accountRef, context.groupIdHex)
    if (affected.isNotEmpty()) refreshIfShownAffected(affected)
    event
        .profileTimelineChanges(context.accountRef, context.groupIdHex)
        .asSequence()
        .filterIsInstance<TimelineMessageChangeFfi.Upsert>()
        .filter {
            it.trigger == TimelineUpdateTriggerFfi.NEW_MESSAGE &&
                it.message.isEligibleGroupMemberMessage(context.memberIdHex, emptySet(), nowMillis)
        }.map { ProfileLastMessagePosition(it.message.timelineAt, it.message.messageIdHex) }
        .maxOrNull()
        ?.let { refreshForNewMessage(it) }
}

/** Only consume the projected changes of this profile's account and conversation. */
private fun MarmotEventFfi.profileTimelineChanges(
    accountRef: String,
    groupIdHex: String,
): List<TimelineMessageChangeFfi> =
    (this as? MarmotEventFfi.ProjectionUpdated)
        ?.update
        ?.takeIf { it.accountLabel == accountRef }
        ?.update
        ?.takeIf { it.groupIdHex == groupIdHex }
        ?.changes
        .orEmpty()

/** Subscribes before the first read so changes during it can invalidate the selected answer. */
@Composable
internal fun rememberProfileLastMessageRefresh(
    appState: WhiteNoiseAppState,
    controller: ProfileGroupLastMessageController,
    context: ProfileGroupContext?,
    start: (ProfileGroupContext) -> Unit,
) {
    // A shown profile counts as a recovery reader, so an unreadable "Delete for me" list keeps being reread (#5909).
    rememberHiddenMessageStoreRecoveryRevision(appState)
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        // An unreadable list answers null. Once it reads again, a lookup that came back Unavailable is retried,
        // after waiting for a lookup in flight, which may have read the list while it was still unreadable.
        var sawUnreadable = false
        // A cache miss reads the secure store, which a hide in progress can hold, so it stays off Main.
        snapshotFlow { appState.hiddenMessageIdsInGroupOrNull(context.accountRef, context.groupIdHex) }
            .flowOn(Dispatchers.IO)
            .collect { hidden ->
                if (hidden == null) {
                    sawUnreadable = true
                    return@collect
                }
                if (sawUnreadable) {
                    sawUnreadable = false
                    val settled =
                        snapshotFlow { controller.state }.first { it != ProfileGroupLastMessageUiState.Loading }
                    if (settled == ProfileGroupLastMessageUiState.Unavailable) controller.retry()
                }
                controller.refreshIfShownAffected(hidden)
            }
    }
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        observeProfileRemovalRollback(appState, controller, context)
    }
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        // A block, unblock, newly loaded block list or departure changes what may be shown, including during a read.
        var held: Pair<AutomaticAttachmentHold?, Boolean> = null to false
        snapshotFlow {
            appState.runtimeMirrors.blocks.automaticHoldFor(context.accountRef, context.memberIdHex) to
                appState.hasLeftProfileGroup(context)
        }.collect { next ->
            if (next != held) {
                held = next
                controller.rereadFromHidden()
            }
        }
    }
    LaunchedEffect(controller, context) {
        if (context == null) return@LaunchedEffect
        observeProfileProjection(
            open = { appState.openRuntimeEventStream() },
            hasRuntime = { appState.marmotOrNull() != null },
            start = { start(context) },
            lose = controller::loseProjection,
            recover = controller::restoreProjection,
            awaitRetry = controller::awaitProjectionRetry,
            onEvent = { controller.onProjectionEvent(it, context) },
        )
    }
}

/** Delay between attempts to reopen a profile's projection subscription after a missed interval. */
private const val PROFILE_PROJECTION_RETRY_MILLIS = 5_000L

/** Subscribes before reading, withdraws answers on stream loss and rereads on reconnection. */
internal suspend fun observeProfileProjection(
    open: suspend () -> RuntimeEventStream,
    hasRuntime: () -> Boolean,
    start: () -> Unit,
    lose: () -> Unit,
    recover: () -> Unit,
    awaitRetry: suspend () -> Unit,
    onEvent: (MarmotEventFfi) -> Unit,
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    var started = false
    do {
        val runtime = hasRuntime()
        val stream = if (runtime) runCatchingCancellable { open() }.getOrNull() else null
        try {
            if (!started) {
                if (runtime && stream == null) lose()
                start()
                started = true
            } else if (stream != null) {
                recover()
            }
            if (stream != null) {
                runCatchingCancellable {
                    while (true) onEvent(withContext(io) { stream.next() } ?: break)
                }
                lose()
            }
        } finally {
            if (stream != null) withContext(NonCancellable) { stream.destroyOn(io) }
        }
        if (hasRuntime()) withTimeoutOrNull(PROFILE_PROJECTION_RETRY_MILLIS) { awaitRetry() }
    } while (hasRuntime())
}

/** Releases the native subscription off the caller's dispatcher, even when it has already ended. */
private suspend fun RuntimeEventStream.destroyOn(io: CoroutineDispatcher) {
    withContext(io) { runCatching { destroy() } }
}

/** A failed delete or hide can make a newer answer eligible again without changing stored history. */
private suspend fun observeProfileRemovalRollback(
    appState: WhiteNoiseAppState,
    controller: ProfileGroupLastMessageController,
    context: ProfileGroupContext,
) {
    snapshotFlow {
        appState.conversationControllers
            .newestMatching(context.accountRef, context.groupIdHex)
            ?.batchDeletePresentation
            ?.takeUnless { it.retired }
            ?.removalRollbackRevision ?: 0L
    }.drop(1).collect { revision ->
        if (revision != 0L) controller.rereadFromHidden()
    }
}
