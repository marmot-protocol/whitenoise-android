package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.NativePageBody
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.drawMeasuredPage
import dev.ipf.whitenoise.android.ui.common.drawNativePage
import dev.ipf.whitenoise.android.ui.common.measuredPageBounds
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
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

    fun retainLatestPayload() {
        val latest = targetState
        val latestKey = contentKey(latest)
        retainedStates = retainedStates.map { if (contentKey(it) == latestKey) latest else it }
        if (contentKey(settledState) == latestKey) settledState = latest
    }

    suspend fun moveTo(
        destination: T,
        suppressMotion: Boolean,
    ) {
        retainedStates = (retainedStates + destination).distinctBy(contentKey)
        val end = if (destination == null) 0f else 1f
        val remaining = abs(end - progress.value).coerceIn(0f, 1f)
        val alreadySettled =
            remaining == 0f &&
                retainedStates.size == 1 &&
                contentKey(settledState) == contentKey(destination)
        if (suppressMotion || alreadySettled) {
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
            progress.animateTo(end, tween(durationMillis = durationMillis, easing = easing))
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
    val transition = remember(ownerKey) { RetainedConversationRoute(targetState, target) { latestKey.value(it) } }
    SideEffect { transition.retainLatestPayload() }
    LaunchedEffect(transition, contentKey(targetState), suppressMotion) {
        transition.moveTo(targetState, suppressMotion)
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
    var hostBounds by remember { mutableStateOf(Rect.Zero) }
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
        ConversationRouteMotionHelpers.canMorph(transition, suppressMotion, replacingConversation, source, hostBounds)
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
                .onGloballyPositioned { hostBounds = it.motionBoundsOnScreen(view) }
                .drawWithContent {
                    if (containerMorph && conversationVisibility.value > 0f) {
                        drawMeasuredPage(
                            measuredPageBounds(checkNotNull(source), hostBounds, conversationVisibility.value)
                                .translate(-hostBounds.topLeft),
                            conversationVisibility.value,
                            background,
                        )
                    }
                    drawContent()
                }.pointerInput(transition, containerMorph) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (containerMorph && ConversationRouteMotionHelpers.isUnsettled(transition, contentKey)) {
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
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
            val isOwner = route == null || contentKey(route) == headerOwnerKey
            key(transition, contentKey(route)) {
                val nativeBody = remember { NativePageBody() }
                SideEffect { nativeBodies[contentKey(route)] = nativeBody }
                androidx.compose.runtime.DisposableEffect(nativeBody) {
                    onDispose { nativeBodies.remove(contentKey(route)) }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(if (contentKey(route) == targetKey) 2f else 1f)
                        .drawWithContent {
                            if (!nativePresentation) {
                                drawContent()
                            } else {
                                val body = nativeBody.bounds?.translate(-hostBounds.topLeft)
                                val targetBody = nativeBodies[targetKey]?.bounds?.translate(-hostBounds.topLeft)
                                val visibility = conversationVisibility.value
                                val bodyPresence =
                                    if (isOwner) nativePageBodyPresence(visibility, route != null) else 0f
                                drawNativePage(
                                    body = body,
                                    chrome = contentKey(route) == targetKey,
                                    bodyPresence = bodyPresence,
                                    bodyLimit = targetBody,
                                    header =
                                        conversationRouteHeaderMotion(
                                            header = nativeBody.header?.translate(-hostBounds.topLeft),
                                            body = body,
                                            visibility = visibility,
                                            conversationRoute = route != null,
                                            current = contentKey(route) == targetKey,
                                            owner = isOwner,
                                            direct = suppressMotion,
                                            travelPx = headerTravelPx,
                                        ),
                                )
                            }
                        }.graphicsLayer {
                            val progress = conversationVisibility.value
                            val conversationRoute = route != null
                            alpha =
                                ConversationRouteMotionHelpers.ownerAlpha(
                                    progress,
                                    conversationRoute,
                                    nativePresentation,
                                    isOwner,
                                    suppressMotion,
                                )
                            translationX =
                                (if (nativePresentation) 0f else travelPx) *
                                routeForwardDirection *
                                conversationRouteLayerTranslation(progress, conversationRoute, suppressMotion)
                        },
                ) {
                    CompositionLocalProvider(
                        LocalConversationRouteOrigin provides originOwner,
                        LocalControlHandoffEndpointCurrent provides
                            (contentKey(route) == contentKey(transition.targetState)),
                        LocalConversationBodyMotion provides
                            if (nativePresentation) {
                                ConversationBodyMotion(nativeBody)
                            } else {
                                null
                            },
                    ) {
                        content(route)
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

private object ConversationRouteMotionHelpers {
    fun <T> canMorph(
        transition: ConversationRouteTransition<T>,
        suppressMotion: Boolean,
        replacingConversation: Boolean,
        source: Rect?,
        hostBounds: Rect,
    ): Boolean {
        val activeRoute = transition.targetState != null || transition.currentState != null || transition.isRunning
        return activeRoute &&
            !suppressMotion &&
            !replacingConversation &&
            source != null &&
            !source.isEmpty &&
            !hostBounds.isEmpty &&
            source.overlaps(hostBounds)
    }

    fun <T> isUnsettled(
        transition: ConversationRouteTransition<T>,
        contentKey: (T) -> Any?,
    ): Boolean {
        val expectedVisibility = if (transition.targetState == null) 0f else 1f
        return transition.isRunning ||
            contentKey(transition.currentState) != contentKey(transition.targetState) ||
            transition.visibility.value != expectedVisibility
    }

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

internal enum class QuickAccountSwitchMotion {
    Animated,
    Reduced,
}

internal enum class QuickAccountSwitchPhase {
    AwaitingTarget,
    RevealingTarget,
    RevealComplete,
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
    val targetTitle: String,
    val targetSeed: String,
    val targetPictureUrl: String?,
    val motion: QuickAccountSwitchMotion,
    val phase: QuickAccountSwitchPhase = QuickAccountSwitchPhase.AwaitingTarget,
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

/** Shows the decorative cue only while a populated, ready target waits to reveal. */
internal fun quickAccountSwitchShouldShowCue(
    transition: QuickAccountSwitchTransition?,
    activeAccountRef: String?,
    targetLocallyReady: Boolean,
    targetHasAnyChats: Boolean,
): Boolean =
    quickAccountSwitchOwnsTargetFrame(transition, activeAccountRef, targetLocallyReady) &&
        targetHasAnyChats &&
        transition?.motion == QuickAccountSwitchMotion.Animated &&
        transition.phase == QuickAccountSwitchPhase.AwaitingTarget

/** A branded identity frame above the already-composed target account. */
@Composable
@Suppress("FunctionNaming")
internal fun QuickAccountSwitchTransitionOverlay(
    transition: QuickAccountSwitchTransition?,
    visible: Boolean,
    onFinished: (Long) -> Unit,
) {
    key(transition?.requestId) {
        val visibility = androidx.compose.runtime.remember { MutableTransitionState(visible) }
        SideEffect { visibility.targetState = visible }
        androidx.compose.animation.AnimatedVisibility(
            visibleState = visibility,
            enter = EnterTransition.None,
            exit = fadeOut(tween(QUICK_ACCOUNT_SWITCH_TRANSITION_MILLIS)),
        ) {
            val cue = transition ?: return@AnimatedVisibility
            QuickAccountSwitchCue(cue, blocksInput = visible)
        }

        LaunchedEffect(
            transition?.requestId,
            transition?.phase,
            transition?.motion,
            visibility.currentState,
            visibility.targetState,
            visibility.isIdle,
        ) {
            val request = transition ?: return@LaunchedEffect
            val fadeHidden =
                visibility.isIdle &&
                    !visibility.currentState &&
                    !visibility.targetState
            val revealFinished =
                request.motion == QuickAccountSwitchMotion.Animated &&
                    request.phase == QuickAccountSwitchPhase.RevealingTarget &&
                    fadeHidden
            if (revealFinished) {
                onFinished(request.requestId)
            }
        }
    }
}

/**
 * Draws the full-surface target identity used during the bounded reveal. While [blocksInput], the cue swallows
 * touches, so none reach the frame beneath before the target is ready. Once the reveal starts the target below is
 * already safe, and touches pass through the fading cue to it: the fade never gates input (#3496).
 */
@Composable
@Suppress("FunctionNaming")
private fun QuickAccountSwitchCue(
    cue: QuickAccountSwitchTransition,
    blocksInput: Boolean,
) {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                // Preserve the cue's internal contrast while the whole frame
                // crossfades over an AMOLED-black destination.
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .background(MaterialTheme.colorScheme.background)
                .then(if (blocksInput) Modifier.pointerInput(Unit) {} else Modifier)
                .testTag(QUICK_ACCOUNT_SWITCH_CUE_TAG),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Avatar(
                title = cue.targetTitle,
                seed = cue.targetSeed,
                pictureUrl = cue.targetPictureUrl,
                size = 72.dp,
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
            EmojiLabel(
                text = stringResource(R.string.switching_to_account, cue.targetTitle),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
        }
    }
}

// Leave three 60 Hz presentation frames inside the issue's 180 ms end-to-end
// budget: one to commit the reveal target, one to settle the fade, and one to
// dispose the cue and deliver its completion effect.
internal const val QUICK_ACCOUNT_SWITCH_TRANSITION_MILLIS = 128
internal const val QUICK_ACCOUNT_SWITCH_MAX_PRESENTATION_MILLIS = 180
internal const val QUICK_ACCOUNT_SWITCH_CUE_TAG = "quick-account-switch-cue"
internal val CONVERSATION_ROUTE_LAYER_TRAVEL = 48.dp
