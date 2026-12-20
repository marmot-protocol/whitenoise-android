package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.notifications.NotificationRouteFirstFrameGate
import dev.ipf.whitenoise.android.ui.common.mainShellReportDrawnReady
import kotlinx.coroutines.delay

/**
 * Longest a notification route may defer the chat-list bind waiting for its first conversation frame.
 *
 * A route that reaches its first frame, fails, is superseded or is backed out releases long before this, and
 * the warm budget is one second. The bound only guards against a route that stalls with every release path
 * silent, since a bind deferred forever would leave the app on its loading surface (#586).
 */
internal const val NOTIFICATION_FIRST_FRAME_MAX_HOLD_MS = 6_000L

/**
 * Process-owned first-frame priority for one notification-routed conversation (#586), and the claim of
 * the route that currently owns the pending notification request (#3309).
 *
 * The gate used to live in the shell's composition, so unmounting the shell released it and its
 * state vanished with it. Here it survives that unmount and ends only for a reason the route owns:
 * its first frame, a newer request, a failed or never-landing activation, Back, or the runtime
 * generation it was issued under going away. A release is idempotent and fenced by request, so a
 * stale request can never release its successor's gate.
 *
 * The route claim is what a process-scoped switch compares instead of the request reader its shell
 * froze when it left composition. Arming a request and launching a switch each take a fresh claim,
 * so a shell remounted after App Lock or Activity recreation, or a newer tap armed after the route's
 * shell was disposed, retires the switch even where request identity alone could not.
 */
internal class NotificationFirstFramePriority(
    private val onReleased: (Long?) -> Unit = {},
    private val activeRequestId: () -> Long? = { null },
    private val runtimeGeneration: () -> Int,
) {
    private var held by mutableStateOf<HeldGate?>(null)
    private var committedFrameRequestId by mutableStateOf<Long?>(null)
    private var latestRouteClaim = 0L
    internal var earlyOpenRouteGeneration by mutableIntStateOf(-1)
    internal var earlyOpenRouteRequestId by mutableLongStateOf(0L)

    /** Request id whose early-opened conversation still awaits account activation in [generation], or 0L. */
    fun earlyOpenRequestId(generation: Int = runtimeGeneration()): Long =
        if (earlyOpenRouteGeneration == generation) {
            earlyOpenRouteRequestId
        } else {
            0L
        }

    /**
     * The live gate, or null once it was released or its runtime generation is gone. A gate that
     * outlived its runtime is released here, so work still waiting on it can finish.
     */
    val gate: NotificationRouteFirstFrameGate?
        get() {
            val current = held ?: return null
            if (current.runtimeGeneration == runtimeGeneration()) return current.gate
            current.gate.release()
            onReleased(current.gate.requestId)
            return null
        }

    /**
     * Request id of the gate now held, or null once it was released or its runtime generation is gone. It reads
     * through [gate], so a gate that outlived its runtime is released here as well and the watchdog never has to
     * time it. Read in composition so the watchdog restarts for each request.
     */
    val heldRequestId: Long?
        get() = gate?.requestId

    /**
     * The live gate while it belongs to [requestId], or null. Work that may outlive its pass captures this as it
     * starts and later releases it with [releaseOwned], so it never ends a successor that reuses the request id.
     */
    fun gateFor(requestId: Long): NotificationRouteFirstFrameGate? = gate?.takeIf { it.requestId == requestId }

    /** Holds [gate] for the current runtime, releasing any predecessor that a newer request replaced. */
    fun begin(gate: NotificationRouteFirstFrameGate) {
        val previous = held
        if (committedFrameRequestId == gate.requestId) committedFrameRequestId = null
        held = HeldGate(gate, runtimeGeneration())
        if (previous != null && previous.gate !== gate) previous.gate.release()
    }

    /**
     * Records that the notification destination for [requestId] committed its first readable frame, ignoring stale
     * requests that no longer match the held gate or the shell's active notification request.
     */
    fun markFirstFrameCommitted(requestId: Long? = null) {
        val active = held?.gate?.requestId ?: activeRequestId()
        if (requestId != null && requestId == active) {
            committedFrameRequestId = requestId
        }
        release(requestId)
    }

    /** Whether [requestId] has already committed its first readable conversation frame. */
    fun hasCommittedFirstFrame(requestId: Long?): Boolean = requestId != null && committedFrameRequestId == requestId

    /** Whether the shell has cleared any pending notification preload or first-frame wait for [openContext]. */
    fun isReportDrawnReady(
        inboundRoutePending: Boolean,
        notificationRouteOwnsShell: Boolean,
        openContext: ConversationOpenContext,
        visibleShareRequest: Boolean,
    ): Boolean =
        mainShellReportDrawnReady(
            inboundRoutePending = inboundRoutePending,
            notificationRouteOwnsShell = notificationRouteOwnsShell,
            notificationDestinationCommitted = hasCommittedFirstFrame(openContext.notificationRouteTraceRequestId),
            notificationFirstFramePending = gate != null,
            visibleShareRequest = visibleShareRequest,
        )

    /**
     * Releases the held gate. With a [requestId] only that request's gate is released, so a stale
     * callback cannot end the window a newer tap now owns.
     */
    fun release(requestId: Long? = null) {
        onReleased(requestId)
        if (requestId == null) {
            committedFrameRequestId = null
            earlyOpenRouteGeneration = -1
            earlyOpenRouteRequestId = 0L
        }
        val current = held ?: return
        if (requestId != null && current.gate.requestId != requestId) return
        current.gate.release()
        held = null
    }

    /**
     * Releases [gate], the one a process-scoped route began itself, and ends the window only while that same
     * gate is still held. Request ids restart with a new task and repeat when a remounted shell re-runs a
     * request, so a route that outlived its pass names its gate by identity and can never end a successor's.
     */
    fun releaseOwned(gate: NotificationRouteFirstFrameGate) {
        gate.release()
        onReleased(gate.requestId)
        if (held?.gate === gate) held = null
    }

    /**
     * Claims the pending request for the caller and retires every earlier claim. The routing pass claims as
     * it arms a request, and each process-scoped switch claims again as it is created, so the claim changes
     * whenever another route takes the request over, whether under a newer request id or, after a shell
     * remount, under the same one. It is independent of the window: a route without a gate is covered too.
     */
    fun claimRoute(): Long = ++latestRouteClaim

    /** True while [claim] is the latest route claim, so its holder still owns the pending request. */
    fun routeClaimIsCurrent(claim: Long): Boolean = latestRouteClaim == claim

    /**
     * Whether a notification-owned retained conversation must keep the shell composed. It does while that
     * conversation is selected and the chat list's local projection is not yet loaded: without the shell the
     * root falls back to a loading surface, and the conversation, which only the shell can build, waits behind
     * that bind (#586). The same holds for a tap on the already-active account, whose list may still be binding.
     * Never under app lock, which composes no shell and leaves the staged tap unconsumed.
     */
    fun ownsShell(route: RetainedNotificationRouteState): Boolean {
        if (route.appLockScreenVisible || route.localProjectionAvailable || route.activeAccountRef == null) return false
        return route.conversationSelected && route.openContext.notificationRouteTraceRequestId != null
    }

    private data class HeldGate(
        val gate: NotificationRouteFirstFrameGate,
        val runtimeGeneration: Int,
    )
}

/** Retains the early-open request id across Activity recreation for [generation]. */
internal fun NotificationFirstFramePriority.setEarlyOpenRequestId(
    generation: Int,
    requestId: Long,
) {
    earlyOpenRouteGeneration = generation
    earlyOpenRouteRequestId = requestId
}

/** What the shell route currently is, passed in so the ownership decision stays pure and testable. */
internal data class RetainedNotificationRouteState(
    val conversationSelected: Boolean,
    val openContext: ConversationOpenContext,
    val activeAccountRef: String?,
    val localProjectionAvailable: Boolean,
    val appLockScreenVisible: Boolean,
)

/**
 * Releases a held first-frame priority window that no route event ended within [maxHoldMs].
 *
 * It lives in the root composition, which no shell unmount removes, restarts its timer for every request and
 * is cancelled by any earlier release, so a normal route never reaches it.
 */
@Composable
@Suppress("FunctionNaming")
internal fun NotificationFirstFrameWatchdog(
    priority: NotificationFirstFramePriority,
    maxHoldMs: Long = NOTIFICATION_FIRST_FRAME_MAX_HOLD_MS,
) {
    val requestId = priority.heldRequestId
    LaunchedEffect(requestId) {
        if (requestId == null) return@LaunchedEffect
        delay(maxHoldMs)
        priority.release(requestId)
    }
}
