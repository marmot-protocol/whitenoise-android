package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.NativePageBody
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.drawMeasuredPage
import dev.ipf.whitenoise.android.ui.common.drawNativePage
import dev.ipf.whitenoise.android.ui.common.measuredPageBounds
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.withTransitionClock
import kotlin.math.abs
import kotlin.math.roundToInt

/** One visibility clock owns both drawing and outgoing-slot disposal. */
internal interface ConversationRouteTransition<T> {
    val currentState: T
    val targetState: T
    val isRunning: Boolean
    val visibility: State<Float>
    val retainedStates: List<T>
}

private class RetainedConversationRoute<T>(
    initialState: T,
    private val target: State<T>,
    private val contentKey: (T) -> Any?,
) : ConversationRouteTransition<T> {
    private var settledState by mutableStateOf(initialState)
    val progress = Animatable(if (initialState == null) 0f else 1f)
    override val visibility: State<Float> = progress.asState()
    override var retainedStates by mutableStateOf(listOf(initialState))
        private set
    override val targetState get() = target.value
    override val currentState get() =
        if (contentKey(settledState) == contentKey(targetState)) targetState else settledState
    private val running by derivedStateOf {
        progress.isRunning ||
            contentKey(settledState) != contentKey(targetState) ||
            progress.value != if (targetState == null) 0f else 1f
    }
    override val isRunning get() = running

    /** Replaces matching retained payloads only when the payload actually changed. */
    fun retainLatestPayload() {
        val latest = targetState
        val latestKey = contentKey(latest)
        if (retainedStates.any { contentKey(it) == latestKey && it != latest }) {
            retainedStates = retainedStates.map { if (contentKey(it) == latestKey) latest else it }
        }
        if (contentKey(settledState) == latestKey && settledState != latest) settledState = latest
    }

    suspend fun moveTo(
        destination: T,
        suppressMotion: Boolean,
    ) {
        retainedStates = (retainedStates + destination).distinctBy(contentKey)
        val end = if (destination == null) 0f else 1f
        val remaining = abs(end - progress.value).coerceIn(0f, 1f)
        if (suppressMotion) {
            progress.snapTo(end)
        } else {
            val scaledFraction = if (remaining > 0f) remaining else 1f
            val baseDuration =
                if (destination == null) {
                    SurfaceMotion.Close.durationMillis
                } else {
                    CONVERSATION_ROUTE_TRANSITION_MILLIS
                }
            val easing =
                if (destination == null) {
                    SurfaceMotion.Close.easing
                } else {
                    ConversationRouteEasing
                }
            val durationMillis = (baseDuration * scaledFraction).roundToInt().coerceAtLeast(1)
            withTransitionClock {
                progress.animateTo(end, tween(durationMillis = durationMillis, easing = easing))
            }
        }
        // Cancellation never reaches this point: an interrupted route keeps its live slots.
        val latest = targetState
        settledState = latest
        retainedStates = listOf(latest)
    }
}

@Composable
internal fun <T> rememberConversationRouteTransition(
    targetState: T,
    suppressMotion: Boolean,
    ownerKey: Any? = Unit,
    contentKey: (T) -> Any? = { it },
): ConversationRouteTransition<T> {
    val target = rememberUpdatedState(targetState)
    val latestKey = rememberUpdatedState(contentKey)
    val effectiveSuppress = suppressMotion || !rememberSystemAnimationsEnabled()
    val transition = remember(ownerKey) { RetainedConversationRoute(targetState, target) { latestKey.value(it) } }
    SideEffect { transition.retainLatestPayload() }
    LaunchedEffect(transition, contentKey(targetState), effectiveSuppress) {
        transition.moveTo(targetState, effectiveSuppress)
    }
    return transition
}

/** Retains live route owners; headers and bodies fade through on one clock while other chrome stays fixed. */
@Composable
// Keep one retained-slot owner and one reversible clock; activation is optional route metadata.
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun <T> ConversationRouteAnimatedContent(
    transition: ConversationRouteTransition<T>,
    routeForwardDirection: Int,
    suppressMotion: Boolean,
    contentKey: (T) -> Any?,
    activatingBounds: (T) -> Rect? = { null },
    originOwner: ConversationRouteOrigin? = null,
    content: @Composable (T) -> Unit,
) {
    val view = LocalView.current
    val background = MaterialTheme.colorScheme.background
    val hostBounds = remember { mutableStateOf(Rect.Zero) }
    val replacingConversation =
        transition.currentState != null &&
            transition.targetState != null &&
            contentKey(transition.currentState) != contentKey(transition.targetState)
    var retainedOrigin by remember(originOwner, transition) { mutableStateOf<Rect?>(null) }
    val directOrigin = activatingBounds(transition.targetState ?: transition.currentState)
    val source = if (transition.targetState != null) directOrigin else directOrigin ?: retainedOrigin
    SideEffect {
        if (transition.targetState != null) {
            retainedOrigin = directOrigin
        } else if (!transition.isRunning && transition.currentState == null) {
            retainedOrigin = null
        }
    }
    val containerMorph =
        ConversationRouteMotionHelpers.canMorph(
            transition,
            suppressMotion,
            replacingConversation,
            source,
            hostBounds::value,
            contentKey,
        )
    val nativeBodies = remember(transition) { androidx.compose.runtime.mutableStateMapOf<Any?, NativePageBody>() }
    val separatedChrome = LocalComposerFabHandoff.current?.morphSurface == true
    val nativePresentation = separatedChrome || containerMorph
    val travelPx = with(LocalDensity.current) { CONVERSATION_ROUTE_LAYER_TRAVEL.toPx() }
    val headerTravelPx = with(LocalDensity.current) { CONVERSATION_ROUTE_HEADER_TRAVEL.toPx() }
    // One intrinsic progress value (list = 0, conversation = 1) is stable under
    // interruption. A Back during enter reverses from the exact rendered float
    // instead of creating a new target-relative 0 -> 1 animation that jumps.
    val conversationVisibility = transition.visibility
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { hostBounds.value = it.motionBoundsOnScreen(view) }
                .drawWithContent {
                    if (containerMorph && conversationVisibility.value > 0f) {
                        drawMeasuredPage(
                            measuredPageBounds(checkNotNull(source), hostBounds.value, conversationVisibility.value)
                                .translate(-hostBounds.value.topLeft),
                            conversationVisibility.value,
                            background,
                        )
                    }
                    drawContent()
                },
        contentAlignment = Alignment.TopStart,
    ) {
        // Keep each composition key stable, resolve the requested key to its latest payload,
        // and put the requested chat above outgoing chats even for A -> B -> A.
        val targetKey = contentKey(transition.targetState)
        // Exactly one chat owns the conversation header, including on Back after a chat replaced another.
        var lastConversationKey by remember(transition) { mutableStateOf<Any?>(null) }
        val headerOwnerKey = if (transition.targetState != null) targetKey else lastConversationKey
        SideEffect { if (transition.targetState != null) lastConversationKey = targetKey }
        val routes =
            if (suppressMotion) {
                listOf(transition.targetState)
            } else {
                (transition.retainedStates + transition.currentState + transition.targetState)
                    .distinctBy(contentKey)
            }
        routes.forEach { retained ->
            val route = if (contentKey(retained) == targetKey) transition.targetState else retained
            val isTarget = contentKey(route) == targetKey
            val isOwner = route == null || contentKey(route) == headerOwnerKey
            key(transition, contentKey(route)) {
                val nativeBody = remember { NativePageBody() }
                val bodyMotion =
                    remember(nativeBody, suppressMotion) {
                        if (suppressMotion) null else ConversationBodyMotion(nativeBody)
                    }
                val slotConfig =
                    RouteSlotConfig(
                        nativeBody = nativeBody,
                        hostBounds = hostBounds,
                        visibility = conversationVisibility,
                        conversationRoute = route != null,
                        isTarget = isTarget,
                        isOwner = isOwner,
                        nativePresentation = nativePresentation,
                        suppressMotion = suppressMotion,
                        travelPx = travelPx,
                        headerTravelPx = headerTravelPx,
                        routeForwardDirection = routeForwardDirection,
                    )
                val isDeparting = rememberUpdatedState(!isTarget)
                val isHiddenAt = rememberUpdatedState<(Offset) -> Boolean> { slotConfig.isHiddenAt(it) }
                SideEffect { nativeBodies[contentKey(route)] = nativeBody }
                androidx.compose.runtime.DisposableEffect(nativeBody) {
                    onDispose { nativeBodies.remove(contentKey(route)) }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(if (isTarget) 2f else 1f)
                        .routeSlotPresentation(
                            isDeparting = isDeparting,
                            isHiddenAt = isHiddenAt,
                            config = slotConfig,
                            targetBody = { nativeBodies[targetKey]?.bounds?.translate(-hostBounds.value.topLeft) },
                        ),
                ) {
                    CompositionLocalProvider(
                        LocalConversationRouteOrigin provides originOwner,
                        LocalControlHandoffEndpointCurrent provides isTarget,
                        LocalConversationBodyMotion provides bodyMotion,
                    ) {
                        content(route)
                    }
                }
            }
        }
    }
}

/** Shared inputs for one retained route slot's native draw, fallback layer, and hidden-pointer gate. */
private class RouteSlotConfig(
    val nativeBody: NativePageBody,
    val hostBounds: State<Rect>,
    val visibility: State<Float>,
    val conversationRoute: Boolean,
    val isTarget: Boolean,
    val isOwner: Boolean,
    val nativePresentation: Boolean,
    val suppressMotion: Boolean,
    val travelPx: Float,
    val headerTravelPx: Float,
    val routeForwardDirection: Int,
) {
    /** Computes the native body and header geometry/visibility shared by drawing and pointer gating. */
    fun drawFrame(currentVisibility: Float): RouteSlotDrawFrame {
        val body = nativeBody.bounds?.translate(-hostBounds.value.topLeft)
        val bodyPresence = if (isOwner) nativePageBodyPresence(currentVisibility, conversationRoute) else 0f
        val header =
            conversationRouteHeaderMotion(
                header = nativeBody.header?.translate(-hostBounds.value.topLeft),
                body = body,
                visibility = currentVisibility,
                conversationRoute = conversationRoute,
                current = isTarget,
                owner = isOwner,
                direct = suppressMotion,
                travelPx = headerTravelPx,
            )
        return RouteSlotDrawFrame(body, bodyPresence, header)
    }

    /** Evaluates whether [position] lands on an undrawn region using the exact draw frame and alpha rules. */
    fun isHiddenAt(position: Offset): Boolean {
        val current = visibility.value
        val frame = drawFrame(current)
        val alpha =
            ConversationRouteMotionHelpers.ownerAlpha(
                current,
                conversationRoute,
                nativePresentation,
                isOwner,
                suppressMotion,
            )
        return ConversationRouteMotionHelpers.routeSlotPointIsHidden(
            position,
            nativePresentation,
            alpha,
            frame.body,
            frame.bodyPresence,
            frame.header?.bounds,
            frame.header?.presence ?: 1f,
        )
    }
}

/** Snapshot of one native route slot's draw bounds and opacities at a single visibility value. */
private class RouteSlotDrawFrame(
    val body: Rect?,
    val bodyPresence: Float,
    val header: dev.ipf.whitenoise.android.ui.common.NativePageHeaderMotion?,
)

/**
 * Applies input gating, native-page drawing, and fallback layer motion for one route slot so drawing and pointer
 * visibility always read the exact same bounds and opacities.
 */
private fun Modifier.routeSlotPresentation(
    isDeparting: State<Boolean>,
    isHiddenAt: State<(Offset) -> Boolean>,
    config: RouteSlotConfig,
    targetBody: () -> Rect?,
): Modifier =
    routeSlotInputGuard(isDeparting, isHiddenAt)
        .drawWithContent {
            if (!config.nativePresentation) {
                drawContent()
            } else {
                val frame = config.drawFrame(config.visibility.value)
                drawNativePage(frame.body, config.isTarget, frame.bodyPresence, targetBody(), frame.header)
            }
        }.graphicsLayer {
            val progress = config.visibility.value
            alpha =
                ConversationRouteMotionHelpers.ownerAlpha(
                    progress,
                    config.conversationRoute,
                    config.nativePresentation,
                    config.isOwner,
                    config.suppressMotion,
                )
            translationX =
                (if (config.nativePresentation) 0f else config.travelPx) *
                config.routeForwardDirection *
                conversationRouteLayerTranslation(progress, config.conversationRoute, config.suppressMotion)
        }

/**
 * Consumes pointer events on departing route slots and on target-route regions that are still transparent
 * (matching [drawNativePage] / [ConversationRouteMotionHelpers.ownerAlpha]), so visible chrome and rows accept taps
 * immediately while hidden incoming rows cannot be tapped through a still-visible departing screen.
 */
private fun Modifier.routeSlotInputGuard(
    isDeparting: State<Boolean>,
    isHiddenAt: State<(Offset) -> Boolean>,
): Modifier =
    pointerInput(Unit) {
        val blockedPointers = mutableSetOf<PointerId>()
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val departing = isDeparting.value
                for (change in event.changes) {
                    if (departing) {
                        change.consume()
                        blockedPointers.remove(change.id)
                    } else {
                        val hidden = isHiddenAt.value(change.position)
                        if (change.pressed && !change.previousPressed && hidden) {
                            blockedPointers += change.id
                        }
                        if (change.id in blockedPointers || hidden) {
                            change.consume()
                        }
                        if (!change.pressed) {
                            blockedPointers.remove(change.id)
                        }
                    }
                }
            }
        }
    }

/**
 * Routes arrive on the shared opening curve. The visibility owner applies the shared closing
 * curve on Back; both directions continue from the exact rendered value when interrupted.
 */
internal val ConversationRouteEasing = AppMotionOpenEasing

internal object ConversationRouteMotionHelpers {
    /**
     * Returns whether [position] inside a target route slot lands on a region whose drawn opacity is still zero,
     * gating touches on the exact bounds and visibility used to draw that route.
     */
    @Suppress("LongParameterList")
    fun routeSlotPointIsHidden(
        position: Offset,
        nativePresentation: Boolean,
        ownerAlpha: Float,
        bodyBounds: Rect?,
        bodyPresence: Float,
        headerBounds: Rect?,
        headerPresence: Float,
    ): Boolean =
        when {
            !nativePresentation -> ownerAlpha <= 0f
            bodyBounds != null && !bodyBounds.isEmpty && bodyPresence <= 0f && bodyBounds.contains(position) -> true
            headerBounds != null && !headerBounds.isEmpty && headerPresence <= 0f && headerBounds.contains(position) ->
                true
            else -> false
        }

    /**
     * Returns whether the measured route container morph should draw for the current transition.
     * Settled routes return false so open conversations incur zero full-screen clip or background overdraw. They do
     * not read [hostBounds] either, so moving the pane that holds a settled route does not recompose it.
     */
    fun <T> canMorph(
        transition: ConversationRouteTransition<T>,
        suppressMotion: Boolean,
        replacingConversation: Boolean,
        source: Rect?,
        hostBounds: () -> Rect,
        contentKey: (T) -> Any? = { it },
    ): Boolean {
        val activeTransition =
            transition.isRunning || contentKey(transition.currentState) != contentKey(transition.targetState)
        return activeTransition &&
            !suppressMotion &&
            !replacingConversation &&
            source != null &&
            !source.isEmpty &&
            hostBounds().let { !it.isEmpty && source.overlaps(it) }
    }

    /** Returns whether [transition] has not yet settled on its target route and visibility. */
    fun <T> isUnsettled(
        transition: ConversationRouteTransition<T>,
        contentKey: (T) -> Any?,
    ): Boolean {
        val expectedVisibility = if (transition.targetState == null) 0f else 1f
        return transition.isRunning ||
            contentKey(transition.currentState) != contentKey(transition.targetState) ||
            transition.visibility.value != expectedVisibility
    }

    /** Resolves one route slot's alpha, delegating to native presentation when active. */
    fun ownerAlpha(
        progress: Float,
        conversationRoute: Boolean,
        nativePresentation: Boolean,
        isOwner: Boolean,
        suppressMotion: Boolean,
    ): Float =
        when {
            nativePresentation -> 1f
            !isOwner -> 0f
            else -> conversationRouteLayerAlpha(progress, conversationRoute, suppressMotion)
        }
}

/** Resolves one route layer's alpha from the shared intrinsic conversation visibility. */
internal fun conversationRouteLayerAlpha(
    conversationVisibility: Float,
    conversationRoute: Boolean,
    suppressMotion: Boolean,
): Float {
    if (suppressMotion) return 1f
    val boundedProgress = conversationVisibility.coerceIn(0f, 1f)
    return if (conversationRoute) boundedProgress else 1f - boundedProgress
}

/** Resolves one route layer's bounded travel fraction from shared visibility. */
internal fun conversationRouteLayerTranslation(
    conversationVisibility: Float,
    conversationRoute: Boolean,
    suppressMotion: Boolean,
): Float {
    if (suppressMotion) return 0f
    val boundedProgress = conversationVisibility.coerceIn(0f, 1f)
    return if (conversationRoute) 1f - boundedProgress else -boundedProgress
}

internal enum class QuickAccountSwitchRequestDisposition {
    Start,
    CancelPendingToCurrent,
    Ignore,
}

internal data class QuickAccountSwitchTransition(
    val requestId: Long,
    val sourceAccountRef: String,
    val targetAccountRef: String,
)

/** Returns whether an activation callback still belongs to the latest quick-switch request. */
internal fun quickAccountSwitchRequestIsCurrent(
    transition: QuickAccountSwitchTransition?,
    requestId: Long,
    targetAccountRef: String,
): Boolean =
    transition?.requestId == requestId &&
        transition.targetAccountRef == targetAccountRef

/** Classifies a quick-switch tap against the active account and pending request. */
internal fun quickAccountSwitchRequestDisposition(
    activeAccountRef: String?,
    pending: QuickAccountSwitchTransition?,
    targetAccountRef: String,
): QuickAccountSwitchRequestDisposition =
    when {
        pending?.targetAccountRef == targetAccountRef -> QuickAccountSwitchRequestDisposition.Ignore
        activeAccountRef == targetAccountRef && pending != null ->
            QuickAccountSwitchRequestDisposition.CancelPendingToCurrent
        activeAccountRef == targetAccountRef -> QuickAccountSwitchRequestDisposition.Ignore
        else -> QuickAccountSwitchRequestDisposition.Start
    }

/** Requires both target-account ownership and a completed local projection. */
internal fun quickAccountSwitchOwnsTargetFrame(
    transition: QuickAccountSwitchTransition?,
    activeAccountRef: String?,
    targetLocallyReady: Boolean,
): Boolean =
    transition != null &&
        transition.targetAccountRef == activeAccountRef &&
        targetLocallyReady

/** Treats authoritative empty and populated local snapshots as equally ready. */
internal fun quickAccountSwitchTargetLocallyReady(
    controllerAccountRef: String?,
    activeAccountRef: String?,
    hasLoadedLocalSnapshot: Boolean,
): Boolean =
    controllerAccountRef == activeAccountRef &&
        hasLoadedLocalSnapshot

internal val CONVERSATION_ROUTE_LAYER_TRAVEL = 48.dp
