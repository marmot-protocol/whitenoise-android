package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first

/** True only when the route transition has landed and its destination is ready. */
internal fun conversationRouteSettled(
    currentStateMatchesTarget: Boolean,
    transitionRunning: Boolean,
    destinationContentReady: Boolean,
): Boolean =
    conversationRouteTransitionComplete(
        currentStateMatchesTarget = currentStateMatchesTarget,
        transitionRunning = transitionRunning,
    ) &&
        destinationContentReady

internal fun conversationRouteTransitionComplete(
    currentStateMatchesTarget: Boolean,
    transitionRunning: Boolean,
): Boolean = currentStateMatchesTarget && !transitionRunning

internal fun conversationControllerReleased(
    conversationOpen: Boolean,
    exitingContentRetained: Boolean,
    controllerPresent: Boolean,
): Boolean = !conversationOpen && !exitingContentRetained && !controllerPresent

/**
 * Benchmark-only marker emitted once the route observably settles: the
 * transition reached its target state and stopped, the destination content is
 * ready, and one further frame has rendered. A nominal duration wait would
 * diverge from reality under dropped or delayed frames, so the marker never
 * assumes the tween's configured length.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationRouteSettledPerformanceMarker(
    conversationId: String?,
    routeTransition: ConversationRouteTransition<*>,
    destinationContentReady: Boolean,
) {
    InteractionRouteSettledProbe(conversationId, routeTransition, destinationContentReady)
    if (!BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) return

    val targetKey = conversationId ?: MAIN_SHELL_ROUTE_KEY
    var settledKey by remember { mutableStateOf<String?>(targetKey) }
    LaunchedEffect(targetKey, destinationContentReady) {
        if (settledKey == targetKey) return@LaunchedEffect
        settledKey = null
        if (!destinationContentReady) return@LaunchedEffect
        snapshotFlow {
            conversationRouteSettled(
                currentStateMatchesTarget = routeTransition.currentState == routeTransition.targetState,
                transitionRunning = routeTransition.isRunning,
                destinationContentReady = true,
            )
        }.filter { it }.first()
        withFrameNanos { }
        settledKey = targetKey
    }
    if (settledKey == targetKey) {
        Box(
            Modifier
                .size(1.dp)
                .performanceTestTag(
                    if (conversationId == null) {
                        PerformanceTestTags.MAIN_SHELL_ROUTE_SETTLED
                    } else {
                        PerformanceTestTags.CONVERSATION_ROUTE_SETTLED
                    },
                ),
        )
    }
}

/** Marks an open chat_open or back_to_list interaction settled at the first frame after the route settles. */
@Composable
@Suppress("FunctionNaming")
private fun InteractionRouteSettledProbe(
    conversationId: String?,
    routeTransition: ConversationRouteTransition<*>,
    destinationContentReady: Boolean,
) {
    if (!BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) return
    LaunchedEffect(conversationId, destinationContentReady) {
        if (!destinationContentReady || !InteractionPerformance.awaitsRouteSettle()) return@LaunchedEffect
        snapshotFlow { routeTransition.currentState == routeTransition.targetState && !routeTransition.isRunning }
            .filter { it }
            .first()
        val frame = withFrameNanos { it }
        val kind = if (conversationId == null) PerformanceInteraction.BACK_TO_LIST else PerformanceInteraction.CHAT_OPEN
        InteractionPerformance.settled(kind, frame)
    }
}

/** Benchmark-only proof that a warm reopen cannot reuse the outgoing controller. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationControllerReleasedPerformanceMarker(controllerReleased: Boolean) {
    if (!BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS || !controllerReleased) return
    Box(
        Modifier
            .size(1.dp)
            .performanceTestTag(PerformanceTestTags.CONVERSATION_CONTROLLER_RELEASED),
    )
}

internal const val CONVERSATION_ROUTE_TRANSITION_MILLIS = APP_MOTION_OPEN_MILLIS
internal const val MAIN_SHELL_ROUTE_KEY = "main-shell"
