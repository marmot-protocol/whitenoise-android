package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.findLatestGroupMemberMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the controller waits before re-reading when a deadline has already passed. */
private const val MIN_EXPIRY_WAIT_MILLIS = 1L

/** What the group-context profile shows for this member's latest local message (#4892). */
internal sealed interface ProfileGroupLastMessageUiState {
    /** The bounded history read has not answered yet. */
    data object Loading : ProfileGroupLastMessageUiState

    /** The newest eligible message, with the preview and posting time the profile row renders. */
    data class Found(
        val messageIdHex: String,
        /** Blank when the message is an attachment with nothing to quote, so the row supplies a fallback. */
        val preview: String,
        /** Unix seconds when the member posted the message, for the relative date and exact spoken timestamp. */
        val timelineAtSeconds: ULong,
    ) : ProfileGroupLastMessageUiState

    /** This account's stored history holds no eligible message for the member. */
    data object Exhausted : ProfileGroupLastMessageUiState

    /** The read failed or hit its bound, so the row can only offer a retry. */
    data object Unavailable : ProfileGroupLastMessageUiState
}

/**
 * Owns one profile's latest-message lookup (#4892). It starts at most one read at a time, replaces
 * an earlier read when the profile, account or group changes, and drops an answer from a read it
 * has replaced even when the native scan outlived the cancellation. When the shown message carries
 * a disappearing deadline, it waits that deadline out and reads again, so an open profile stops
 * offering a message the conversation has already hidden.
 *
 * [canApply] is the sheet's presentation-owner check; every write to [state] goes through it, so a
 * late answer can never land on the next profile presentation.
 */
internal class ProfileGroupLastMessageController(
    private val find: suspend (ProfileGroupContext, Long) -> ProfileGroupLastMessageResult,
    private val canApply: () -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    var state by mutableStateOf<ProfileGroupLastMessageUiState>(ProfileGroupLastMessageUiState.Loading)
        private set

    private var generation = 0L
    private var job: Job? = null
    private var scope: CoroutineScope? = null
    private var context: ProfileGroupContext? = null

    /** Starts a read for [context], replacing any earlier one and cancelling its work. */
    fun start(
        scope: CoroutineScope,
        context: ProfileGroupContext,
    ) {
        this.scope = scope
        this.context = context
        launchRead()
    }

    /** Re-attempts the last read after [ProfileGroupLastMessageUiState.Unavailable]. */
    fun retry() {
        if (scope != null && context != null) launchRead()
    }

    /**
     * Re-reads only when the shown message is among [affectedMessageIdHexes] (deleted, invalidated
     * or hidden while the sheet stayed open). [launchRead] revokes the shown row to Loading
     * synchronously before awaiting the fresh read, so a stale message is never tappable while the
     * refresh runs. A no-op in every non-Found state, so an in-flight read, Exhausted and the
     * explicit Retry on Unavailable are never disturbed.
     */
    fun refreshIfShownAffected(affectedMessageIdHexes: Set<String>) {
        val shown = (state as? ProfileGroupLastMessageUiState.Found)?.messageIdHex ?: return
        if (affectedMessageIdHexes.any { it.equals(shown, ignoreCase = true) }) launchRead()
    }

    /** Cancels the read and makes any answer still in flight inapplicable. */
    fun close() {
        generation++
        job?.cancel()
        job = null
        scope = null
        context = null
    }

    private fun launchRead() {
        val attempt = ++generation
        job?.cancel()
        state = ProfileGroupLastMessageUiState.Loading
        val scope = scope ?: return
        val context = context ?: return
        job = scope.launch { read(context, attempt) }
    }

    private suspend fun read(
        context: ProfileGroupContext,
        attempt: Long,
    ) {
        try {
            while (isCurrent(attempt)) {
                val result = find(context, nowMillis())
                if (!isCurrent(attempt)) return
                val deadline = (result as? ProfileGroupLastMessageResult.Found)?.expiresAtMillis
                // A result whose deadline passed while the scan ran is already gone from the
                // transcript: never publish it, and read again for the previous eligible message.
                // The brief wait keeps a pathological repeated rejection from spinning.
                if (deadline != null && deadline <= nowMillis()) {
                    delay(MIN_EXPIRY_WAIT_MILLIS)
                    continue
                }
                state = result.toUiState()
                if (deadline == null) return
                // Keep the row truthful while the sheet stays open: wait out the deadline, then
                // invalidate the shown result before reading again, so a slow refresh cannot
                // leave the expired message visible or tappable.
                delay((deadline - nowMillis()).coerceAtLeast(MIN_EXPIRY_WAIT_MILLIS))
                if (isCurrent(attempt)) state = ProfileGroupLastMessageUiState.Loading
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            if (isCurrent(attempt)) state = ProfileGroupLastMessageUiState.Unavailable
        }
    }

    private fun isCurrent(attempt: Long): Boolean = attempt == generation && canApply()
}

/**
 * The controller bound to one profile presentation. A presentation, account, runtime or group change
 * recomposes with another key, which forgets the old controller and cancels its read; the sheet's
 * dismissal disposes it through [DisposableEffect].
 */
@Composable
internal fun rememberProfileGroupLastMessageController(
    appState: WhiteNoiseAppState,
    context: ProfileGroupContext?,
    presentationId: Long,
    canApply: () -> Boolean,
    find: suspend (ProfileGroupContext, Long) -> ProfileGroupLastMessageResult =
        { readContext, now -> appState.findLatestGroupMemberMessage(readContext, now) },
): ProfileGroupLastMessageController {
    val currentCanApply by rememberUpdatedState(canApply)
    // The read scope must outlive the LaunchedEffect that starts it: that effect completes as soon
    // as the first read settles, so retrying into its scope would launch into a completed scope and
    // strand the row on Loading. A composition scope stays active until the sheet leaves
    // composition, and dismissal still cancels it (and closes the controller below).
    val compositionScope = rememberCoroutineScope()
    val controller =
        remember(appState, presentationId, context) {
            ProfileGroupLastMessageController(
                find = find,
                canApply = { currentCanApply() },
            )
        }
    LaunchedEffect(controller, context) {
        if (context != null) controller.start(compositionScope, context)
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    rememberProfileLastMessageRefresh(appState, controller, context)
    return controller
}

private fun ProfileGroupLastMessageResult.toUiState(): ProfileGroupLastMessageUiState =
    when (this) {
        is ProfileGroupLastMessageResult.Found ->
            ProfileGroupLastMessageUiState.Found(
                messageIdHex = messageIdHex,
                preview = preview.orEmpty(),
                timelineAtSeconds = timelineAt,
            )
        ProfileGroupLastMessageResult.Exhausted -> ProfileGroupLastMessageUiState.Exhausted
        ProfileGroupLastMessageResult.Unavailable -> ProfileGroupLastMessageUiState.Unavailable
    }
