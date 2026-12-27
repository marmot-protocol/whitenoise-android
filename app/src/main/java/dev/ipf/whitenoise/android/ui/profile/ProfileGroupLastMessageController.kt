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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.findLatestGroupMemberMessage
import dev.ipf.whitenoise.android.state.loadedLatestGroupMemberMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale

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
 * [loaded] is an answer the open conversation already holds. It shows from the first frame while the first read
 * confirms or replaces it, and is dropped at once when its message changes, is removed or reaches its deadline.
 *
 * [canApply] is the sheet's presentation-owner check; every write to [state] goes through it, so a
 * late answer can never land on the next profile presentation.
 */
@Suppress("TooManyFunctions") // Cohesive presentation-owned last-message lookup and expiry controller.
internal class ProfileGroupLastMessageController(
    private val find: suspend (ProfileGroupContext, Long) -> ProfileGroupLastMessageResult,
    private val canApply: () -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    loaded: ProfileGroupLastMessageResult.Found? = null,
    private val loadedNow: ((ProfileGroupContext) -> ProfileGroupLastMessageResult.Found?)? = null,
) {
    var state by mutableStateOf(loaded?.toUiState() ?: ProfileGroupLastMessageUiState.Loading)
        private set

    /** The loaded answer while it is shown and no read has confirmed it yet. */
    private var unconfirmed by mutableStateOf(loaded)

    private var projectionAvailable = true
    private val projectionRetries = Channel<Unit>(Channel.CONFLATED)
    private var generation = 0L
    private var job: Job? = null
    private var confirmedExpiry: Job? = null
    private var scope: CoroutineScope? = null
    private var context: ProfileGroupContext? = null
    private val affectedDuringRead = mutableSetOf<String>()
    private var newestArrivalDuringRead: ProfileLastMessagePosition? = null

    /** Starts a read for [context], replacing any earlier one and cancelling its work. */
    fun start(
        scope: CoroutineScope,
        context: ProfileGroupContext,
    ) {
        this.scope = scope
        this.context = context
        launchRead(keepShown = unconfirmed != null)
    }

    /**
     * Waits out the loaded answer's disappearing deadline and drops it if no read has replaced it. It runs from the
     * moment the answer is presented, because [start] waits for the event subscription.
     */
    suspend fun expireLoadedAnswer() {
        snapshotFlow { unconfirmed }.collectLatest { shown ->
            val deadline = shown?.expiresAtMillis ?: return@collectLatest
            delay((deadline - nowMillis()).coerceAtLeast(0L))
            if (unconfirmed === shown && canApply()) show(ProfileGroupLastMessageUiState.Loading)
        }
    }

    /**
     * Adopts a newer loaded answer without interrupting a read that may already include it. Withdrawals and edits
     * replace the read immediately, so it cannot restore invalid content. Returns true when observation can stop.
     */
    fun applyLoadedAnswer(current: ProfileGroupLastMessageResult.Found?): Boolean {
        if (!canApply()) return true
        val shown = unconfirmed ?: return true
        if (current == shown) return false
        unconfirmed = current
        state = current?.toUiState() ?: ProfileGroupLastMessageUiState.Loading
        if (current != null && current.position() > shown.position() && job?.isActive == true) {
            rememberArrival(current.position())
        } else {
            launchRead(keepShown = current != null)
        }
        return current == null
    }

    /** Hides whatever is shown and reads again, after what may be shown about this member changed. */
    fun rereadFromHidden() = launchRead()

    /** Withdraws the current preview immediately and waits for observation to be restored. */
    fun loseProjection() {
        projectionAvailable = false
        launchRead()
    }

    /** Rereads local history after resubscribing, to cover every event missed while disconnected. */
    fun restoreProjection() {
        projectionAvailable = true
        launchRead()
    }

    /** Reopens observation when it failed, or repeats a history read while observation is intact. */
    fun retry() {
        if (scope == null || context == null || !canApply()) return
        if (projectionAvailable) launchRead() else projectionRetries.trySend(Unit)
    }

    /** Lets the profile's existing subscription loop retry early without starting a second observer. */
    suspend fun awaitProjectionRetry() = projectionRetries.receive()

    /** Revokes an affected row, or retains changes until a pending read can identify its answer. */
    fun refreshIfShownAffected(affectedMessageIdHexes: Collection<String>) {
        when (val current = state) {
            is ProfileGroupLastMessageUiState.Found -> {
                if (affectedMessageIdHexes.any { it.equals(current.messageIdHex, ignoreCase = true) }) {
                    launchRead()
                } else {
                    rememberAffected(affectedMessageIdHexes)
                }
            }
            ProfileGroupLastMessageUiState.Loading -> rememberAffected(affectedMessageIdHexes)
            ProfileGroupLastMessageUiState.Exhausted, ProfileGroupLastMessageUiState.Unavailable -> Unit
        }
    }

    /** New messages can supersede an answer even when its own row did not change. */
    fun refreshForNewMessage(arrival: ProfileLastMessagePosition) {
        val current = state as? ProfileGroupLastMessageUiState.Found
        val currentPosition = current?.let { ProfileLastMessagePosition(it.timelineAtSeconds, it.messageIdHex) }
        if (currentPosition != null && arrival <= currentPosition) return
        if (job?.isActive == true) {
            rememberArrival(arrival)
        } else {
            launchRead(keepShown = current != null)
        }
    }

    /** Records the newest known arrival so a read that already includes it can settle. */
    private fun rememberArrival(arrival: ProfileLastMessagePosition) {
        newestArrivalDuringRead = newestArrivalDuringRead?.let { maxOf(it, arrival) } ?: arrival
    }

    /** Keeps changes that arrive while a read is running, so its answer can be checked against them. */
    private fun rememberAffected(messageIdHexes: Collection<String>) {
        if (job?.isActive == true) messageIdHexes.mapTo(affectedDuringRead) { it.lowercase(Locale.ROOT) }
    }

    /** Cancels the read and makes any answer still in flight inapplicable. */
    fun close() {
        generation++
        job?.cancel()
        job = null
        confirmedExpiry?.cancel()
        confirmedExpiry = null
        affectedDuringRead.clear()
        scope = null
        context = null
        newestArrivalDuringRead = null
    }

    /**
     * Replaces any pending read and discards invalidations collected for that attempt. A new arrival can leave
     * an eligible answer visible while the next read runs.
     */
    private fun launchRead(keepShown: Boolean = false) {
        val attempt = ++generation
        job?.cancel()
        affectedDuringRead.clear()
        newestArrivalDuringRead = null
        if (!projectionAvailable) {
            show(ProfileGroupLastMessageUiState.Unavailable)
            return
        }
        if (!keepShown) show(ProfileGroupLastMessageUiState.Loading)
        val readScope = scope
        val readContext = context
        if (readScope == null || readContext == null) return
        job = readScope.launch { read(readContext, attempt) }
    }

    /** Publishes an eligible answer and keeps watching it until its disappearing deadline. */
    private suspend fun read(
        context: ProfileGroupContext,
        attempt: Long,
    ) {
        try {
            while (isCurrent(attempt)) {
                val result = find(context, nowMillis())
                if (!canPublishRead(context, attempt)) return
                val found = result as? ProfileGroupLastMessageResult.Found
                if (shouldReread(found)) continue
                val deadline = found?.expiresAtMillis
                // Briefly wait before retrying an already expired answer to avoid spinning.
                if (deadline != null && deadline <= nowMillis()) {
                    delay(MIN_EXPIRY_WAIT_MILLIS)
                } else {
                    publishRead(result, deadline)
                    return
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            if (isCurrent(attempt)) show(ProfileGroupLastMessageUiState.Unavailable)
        }
    }

    /** Consumes changes reported during the read and checks whether its result already includes them. */
    private fun shouldReread(found: ProfileGroupLastMessageResult.Found?): Boolean {
        val affected = found != null && found.messageIdHex.lowercase(Locale.ROOT) in affectedDuringRead
        affectedDuringRead.clear()
        val arrival = newestArrivalDuringRead
        newestArrivalDuringRead = null
        return when {
            affected -> true
            arrival == null -> false
            found == null -> true
            else -> found.position() < arrival
        }
    }

    /** Checks the loaded answer before publishing, even if its snapshot observer has yet to run. */
    private fun canPublishRead(
        context: ProfileGroupContext,
        attempt: Long,
    ): Boolean {
        if (!isCurrent(attempt)) return false
        if (unconfirmed != null && loadedNow != null) applyLoadedAnswer(loadedNow.invoke(context))
        return isCurrent(attempt)
    }

    /** A confirmed answer still expires on time while a newer arrival is being read. */
    private fun publishRead(
        result: ProfileGroupLastMessageResult,
        deadline: Long?,
    ) {
        show(result.toUiState())
        if (deadline != null) {
            confirmedExpiry =
                scope?.launch {
                    delay((deadline - nowMillis()).coerceAtLeast(MIN_EXPIRY_WAIT_MILLIS))
                    if (canApply()) launchRead()
                }
        }
    }

    /** Shows what a read found, or that one is running, in place of any previously shown answer. */
    private fun show(next: ProfileGroupLastMessageUiState) {
        confirmedExpiry?.cancel()
        confirmedExpiry = null
        unconfirmed = null
        state = next
    }

    /** Requires both the current read generation and the original sheet owner. */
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
    loaded: (ProfileGroupContext) -> ProfileGroupLastMessageResult.Found? = appState::loadedLatestGroupMemberMessage,
): ProfileGroupLastMessageController {
    val currentCanApply by rememberUpdatedState(canApply)
    val currentLoaded by rememberUpdatedState(loaded)
    // The read scope must outlive the LaunchedEffect that starts it: that effect completes as soon
    // as the first read settles, so retrying into its scope would launch into a completed scope and
    // strand the row on Loading. A composition scope stays active until the sheet leaves
    // composition, and dismissal still cancels it (and closes the controller below).
    val compositionScope = rememberCoroutineScope()
    val controller =
        remember(appState, appState.runtimeGeneration, presentationId, context) {
            ProfileGroupLastMessageController(
                find = find,
                canApply = { currentCanApply() },
                // Read without observation, so a conversation change never recomposes the sheet's whole body.
                loaded = context?.let { Snapshot.withoutReadObservation { loaded(it) } },
                loadedNow = { currentLoaded(it) },
            )
        }
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(controller) { controller.expireLoadedAnswer() }
    LaunchedEffect(controller) {
        if (context != null) snapshotFlow { currentLoaded(context) }.first(controller::applyLoadedAnswer)
    }
    rememberProfileLastMessageRefresh(appState, controller, context) { boundContext ->
        controller.start(compositionScope, boundContext)
    }
    return controller
}

/** Orders a loaded or queried preview in the same way as the conversation timeline. */
private fun ProfileGroupLastMessageResult.Found.position() = ProfileLastMessagePosition(timelineAt, messageIdHex)

/** Leaves blank attachment previews for the row to localize. */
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
