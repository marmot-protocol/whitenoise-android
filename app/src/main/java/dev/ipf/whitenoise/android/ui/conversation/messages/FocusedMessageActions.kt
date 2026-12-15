@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.Typography
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The lifted stack's vertical travel: where it sits now, and whether a gesture has claimed it. */
@Stable
private class FocusedStackTravel {
    val offset: Animatable<Float, AnimationVector1D> = Animatable(0f)

    /** Once a gesture moves the stack, re-measuring must not drag it back to where it started. */
    var moved by mutableStateOf(false)

    /** False until the stack has a measured height and an offset to match it. */
    var placed by mutableStateOf(false)
}

/**
 * Tracks the stack's travel, keeping its bounds and its untouched resting place in step with layout.
 *
 * Measurement arrives a frame late and changes again with the font scale, a reaction being added or
 * the frame itself resizing, so bounds are recomputed each time; the resting snap is skipped once a
 * gesture has moved the stack, which would otherwise undo the move on the next measurement.
 */
@Composable
private fun rememberFocusedStackTravel(
    frameHeightPx: Int,
    stackHeightPx: Int,
    anchorCenterPx: Int?,
    topInsetPx: Int,
    previewCenterInStackPx: Int?,
): FocusedStackTravel {
    val travel = remember { FocusedStackTravel() }
    LaunchedEffect(frameHeightPx, stackHeightPx, anchorCenterPx, topInsetPx, previewCenterInStackPx) {
        // A popup re-shown after an app switch reports a zero height on its first frame. Placing
        // the stack on that would put it at the frame's top and then jump it to where it belongs.
        if (stackHeightPx <= 0) return@LaunchedEffect
        val range = focusedStackTravelRange(frameHeightPx, stackHeightPx)
        travel.offset.updateBounds(range.start, range.endInclusive)
        if (!travel.moved) {
            travel.offset.snapTo(
                focusedStackRestingOffset(
                    frameHeightPx = frameHeightPx,
                    stackHeightPx = stackHeightPx,
                    anchorCenterPx = anchorCenterPx,
                    topInsetPx = topInsetPx,
                    previewCenterInStackPx = previewCenterInStackPx ?: (stackHeightPx / 2),
                ),
            )
        }
        travel.placed = true
    }
    return travel
}

/**
 * The drag that carries the stack, hung on the lifted message so the gesture starts on the message.
 *
 * A drag only wins after touch slop, so the tap that dismisses from the same message survives it.
 * The fling decays into the travel bounds and stops there, and the whole thing is scoped to the
 * overlay's composition, so dismissal, Back, navigation or a stopped lifecycle end motion with it
 * rather than leaving it to land on an overlay that is no longer there.
 */
@Composable
private fun Modifier.focusedStackDrag(
    travel: FocusedStackTravel,
    initiatingHoldActive: Boolean,
): Modifier {
    // The initiating hold still owns the pointer until its release.
    if (initiatingHoldActive) return this
    val scope = rememberCoroutineScope()
    val decay = rememberSplineBasedDecay<Float>()
    return draggable(
        orientation = Orientation.Vertical,
        state =
            rememberDraggableState { delta ->
                travel.moved = true
                scope.launch { travel.offset.snapTo(travel.offset.value + delta) }
            },
        onDragStopped = { velocity -> travel.offset.animateDecay(velocity, decay) },
    )
}

internal val FocusedStackMaximumWidth = 560.dp
private val FocusedOverlayShadowSafeInset = 8.dp

// Two rows of 48dp targets: the rail height the overlay's 200dp preview budget was sized around.
private val FocusedReactionRailBudget = 108.dp

// A frame shorter than this, such as one the keyboard has shortened, keeps the 100% rail.
private val FocusedReactionGrowthFrameHeight = 480.dp
internal const val FOCUSED_ACTION_MENU_SCROLL_TEST_TAG = "focused-action-menu-scroll"

/** Reaction rail, inert message preview and commands in the full-height frame after the host hides IME. */
@Composable
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun FocusedMessageActions(
    initiatingHoldActive: Boolean = false,
    sourceBounds: IntRect?,
    touchY: Float?,
    touchX: Float? = null,
    mine: Boolean,
    actions: List<FocusedMessageAction>,
    quickReactions: List<String>,
    canReact: Boolean,
    selectedReactions: Set<String>,
    previewDescription: String,
    previewReady: Boolean,
    preview: (@Composable () -> Unit)?,
    onReact: (String) -> Unit,
    onReactDismiss: (() -> Unit)? = null,
    onReactionOrigin: ((String, androidx.compose.ui.geometry.Rect) -> Unit)? = null,
    onMoreReactions: () -> Unit,
    onDismiss: () -> Unit,
    liftSource: FocusedMessageSource? = null,
    liftContainerStyle: FocusedLiftContainerStyle? = null,
) {
    val title = stringResource(R.string.message_actions)
    val close = stringResource(R.string.close)
    // Saveable so a popup window re-shown after an app switch does not hide content it already
    // revealed; the value lives in the host composition, not in the popup's own.
    var measured by rememberSaveable { mutableStateOf(false) }
    // Back from the full action set returns to the first level instead of closing the menu (#4077).
    val showingAllActions = rememberSaveable { mutableStateOf(false) }
    val lift = rememberFocusedMessageLift(liftSource, liftContainerStyle)
    val popupMotion = rememberFocusedMessagePopupMotion(lift, onDismiss)
    FocusedMessageBackdropLease(lift, popupMotion.presence)
    KeyboardSafePopup(
        expanded = true,
        onDismissRequest = onDismiss,
        consumeBack = showingAllActions::collapseFullActionSet,
        ownsBack = !lift.handoffPending && !lift.handedOff,
        popupPositionProvider = FocusedMessageOverlayFrameProvider,
        animateWindowContent = false,
        scrimModifier = focusedMessageScrim(lift),
        surfaceMotion = popupMotion,
        guardContentInput = false,
    ) {
        val currentOnDismiss by rememberUpdatedState(popupMotion.dismiss)
        val currentInitiatingHold by rememberUpdatedState(initiatingHoldActive)
        val editHandoff = rememberFocusedEditHandoff(lift, popupMotion, onDismiss)
        val terminalActions = actions.map { it.withTerminalCallbacks(popupMotion::close, { lift.target }, editHandoff) }
        val frameInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        BoxWithConstraints(
            modifier =
                Modifier
                    .fillMaxSize()
                    // The overlay owns the whole window now, so the travel range is the part of it
                    // the stack may actually occupy rather than the part the system bars cover.
                    .windowInsetsPadding(frameInsets)
                    // A tap reaching the frame landed beside the stack, on nothing, and dismisses
                    // exactly as the scrim underneath it would have before the frame covered it.
                    .focusedDismissOnTap(
                        initiatingHoldActive = { currentInitiatingHold },
                        onDismiss = { currentOnDismiss() },
                    ).testTag(FOCUSED_OVERLAY_FRAME_TEST_TAG),
        ) {
            // The lifted bubble reports a window coordinate; the frame below starts under the top
            // inset. The stack would rest a status bar too low without converting between them.
            val density = LocalDensity.current
            val topInsetPx = frameInsets.getTop(density)
            val actionTouchX = frameInsets.actionTouchXInPaddedFrame(touchX, density, LocalLayoutDirection.current)
            val columnWidth = minOf(maxWidth, FocusedStackMaximumWidth) - FocusedStackHorizontalPadding * 2
            val actionPanelMaximumWidth = maxWidth - FocusedStackHorizontalPadding * 2
            val budget = rememberFocusedOverlayBudget(canReact, quickReactions.size + 1, columnWidth, maxHeight)
            var stackHeightPx by remember { mutableIntStateOf(0) }
            var previewCenterInStackPx by remember { mutableStateOf<Int?>(null) }
            val sourceWidthPx = remember(liftSource) { liftSource?.naturalWidthPx ?: 0 }
            val lockWidth = liftSource?.isMedia != true && liftContainerStyle?.lockSourceWidth != false
            val previewMaxWidth = focusedPreviewMaxWidth(liftSource, sourceWidthPx, lockWidth, density, columnWidth)
            val anchorCenterPx = sourceBounds?.center?.y ?: touchY?.roundToInt()
            val travel =
                rememberFocusedStackTravel(
                    frameHeightPx = constraints.maxHeight,
                    stackHeightPx = stackHeightPx,
                    anchorCenterPx = anchorCenterPx,
                    topInsetPx = topInsetPx,
                    previewCenterInStackPx = previewCenterInStackPx,
                )
            val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            focusedMessageImeDismissEffect(imeVisible, onDismiss)
            val stackVisible = measured && previewReady && travel.placed && !imeVisible
            PrepareFocusedLift(lift, stackVisible, hasPreview = preview != null)
            val stackDrawable = focusedStackDrawable(stackVisible, lift)
            val controlsVisible = stackDrawable && popupMotion.acceptsInput && !lift.handedOff && !lift.handoffPending
            Column(
                modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .heightIn(max = maxHeight)
                        .focusedStackPosition(
                            frameHeightPx = constraints.maxHeight,
                            travel = travel,
                            anchorCenterPx = anchorCenterPx,
                            topInsetPx = topInsetPx,
                            previewCenterInStackPx = previewCenterInStackPx,
                        ).onSizeChanged {
                            measured = it.width > 0 && it.height > 0
                            stackHeightPx = it.height
                        }.focusedStackAlpha(stackDrawable, lift)
                        // Children consume their own taps first, so a tap that reaches the column
                        // landed on empty stack space or its padding and dismisses like the scrim.
                        .focusedDismissOnTap(
                            initiatingHoldActive = { currentInitiatingHold },
                            onDismiss = { currentOnDismiss() },
                        ).padding(horizontal = budget.stackPadding, vertical = FocusedOverlayShadowSafeInset)
                        .focusedStackInputGuard(controlsVisible)
                        .semantics {
                            if (controlsVisible) {
                                paneTitle = title
                                customActions =
                                    listOf(
                                        CustomAccessibilityAction(close) {
                                            currentOnDismiss()
                                            true
                                        },
                                    )
                            }
                        }.testTag(MESSAGE_ACTION_MENU_TEST_TAG),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            ) {
                // The rail and the lifted message keep the centred 560dp column they were designed in;
                // only the action panel below may widen into the rest of the window.
                if (canReact) {
                    FocusedMenuReactions(
                        modifier = Modifier.focusedColumnSlot(budget.railWidth, budget.railWidth, mine),
                        lift = lift,
                        motion = popupMotion,
                        mine = mine,
                        quickReactions = quickReactions,
                        sizing = budget.reactionSizing,
                        selectedReactions = selectedReactions,
                        onReact = onReact,
                        onReactDismiss = onReactDismiss,
                        onReactionOrigin = onReactionOrigin,
                        onMoreReactions = onMoreReactions,
                    )
                }
                if (preview != null) {
                    FocusedLiftedMessage(
                        modifier = budget.column.zIndex(1f).focusedColumnSlot(columnWidth, previewMaxWidth, mine),
                        lift = lift,
                        presence = popupMotion.presence,
                        heightLimit = budget.previewHeightLimit,
                        drag = Modifier.focusedStackDrag(travel, initiatingHoldActive),
                        description = previewDescription,
                        dismissLabel = close,
                        holdActive = { currentInitiatingHold },
                        onDismiss = { currentOnDismiss() },
                        onCenterMeasured = { previewCenterInStackPx = it },
                        preview = preview,
                    )
                }
                FocusedActionMenuSlot(
                    modifier =
                        budget.column
                            .weight(1f, fill = false)
                            .focusedColumnSlot(columnWidth, actionPanelMaximumWidth, mine, actionTouchX),
                    lift = lift,
                    presence = popupMotion.presence,
                    mine = mine,
                    actions = terminalActions,
                    showingAll = showingAllActions.value,
                    onShowingAllChange = { showingAllActions.value = it },
                    scrollState = rememberScrollState(),
                )
            }
        }
    }
}

/** Hosts the scrolling action panel while keeping its outline and shadow intact in short frames (#4100). */
@Composable
@Suppress("LongParameterList")
private fun FocusedActionMenuSlot(
    modifier: Modifier,
    lift: FocusedMessageLift,
    presence: State<Float>,
    mine: Boolean,
    actions: List<FocusedMessageAction>,
    showingAll: Boolean,
    onShowingAllChange: (Boolean) -> Unit,
    scrollState: androidx.compose.foundation.ScrollState,
) {
    val editMotion = LocalComposerEditMotion.current
    Box(
        modifier =
            modifier
                .focusedChromeMotion(
                    lift = lift,
                    presence = presence,
                    mine = mine,
                    aboveBubble = false,
                    layoutDirection = LocalLayoutDirection.current,
                    editHandoffProgress = { editMotion?.handoffProgress ?: 1f },
                ).captureFocusedEditChrome(isReaction = false, active = lift.ready && !lift.handedOff)
                .testTag(FOCUSED_ACTION_MENU_SCROLL_TEST_TAG),
    ) {
        FocusedActionMenu(
            actions = actions,
            showingAll = showingAll,
            onShowingAllChange = onShowingAllChange,
            scrollState = scrollState,
        )
    }
}

/** Reveals the reaction rail locked to the travelling bubble. */
@Composable
@Suppress("LongParameterList")
private fun FocusedMenuReactions(
    modifier: Modifier,
    lift: FocusedMessageLift,
    motion: PopupSurfaceMotion,
    mine: Boolean,
    quickReactions: List<String>,
    sizing: FocusedReactionSizing,
    selectedReactions: Set<String>,
    onReact: (String) -> Unit,
    onReactDismiss: (() -> Unit)?,
    onReactionOrigin: ((String, androidx.compose.ui.geometry.Rect) -> Unit)?,
    onMoreReactions: () -> Unit,
) {
    val editMotion = LocalComposerEditMotion.current
    Box(
        modifier
            .focusedChromeMotion(
                lift = lift,
                presence = motion.presence,
                mine = mine,
                aboveBubble = true,
                layoutDirection = LocalLayoutDirection.current,
                editHandoffProgress = { editMotion?.handoffProgress ?: 1f },
            ).captureFocusedEditChrome(isReaction = true, active = lift.ready && !lift.handedOff),
    ) {
        FocusedReactionRail(
            quickReactions = quickReactions,
            sizing = sizing,
            selectedReactions = selectedReactions,
            onReact = { emoji ->
                if (motion.acceptsInput) {
                    // Dispatch reaction flight immediately while smoothly returning the focused overlay.
                    motion.close(onReactDismiss ?: {})
                    onReact(emoji)
                }
            },
            onReactionOrigin = { emoji, bounds ->
                if (motion.acceptsInput) onReactionOrigin?.invoke(emoji, bounds)
            },
            onMoreReactions = { motion.close(onMoreReactions) },
        )
    }
}

/** Only the reaction buttons may use spare gutter space. Keep the message and action panel anchored. */
private class FocusedOverlayBudget(
    val reactionSizing: FocusedReactionSizing,
    val previewHeightLimit: Dp,
    val railWidth: Dp,
    columnWidth: Dp,
) {
    private val extra = (railWidth - columnWidth) / 2
    val stackPadding = FocusedStackHorizontalPadding - extra
    val column = Modifier.padding(horizontal = extra)
}

/** Computes the reaction rail sizing and remaining preview height budget for the overlay frame (#3279). */
@Composable
private fun rememberFocusedOverlayBudget(
    canReact: Boolean,
    reactionCount: Int,
    columnWidth: Dp,
    maxHeight: Dp,
): FocusedOverlayBudget {
    val textScale = MaterialTheme.typography.bodyLarge.fontSize.value / Typography.bodyLarge.fontSize.value
    val emojiSize = with(LocalDensity.current) { (FocusedReactionEmojiSize.value * textScale).sp.toDp() }
    val railWidth =
        if (canReact) {
            focusedReactionRailWidth(reactionCount, columnWidth, FocusedReactionSizing.forEmoji(emojiSize).target)
        } else {
            columnWidth
        }
    val railAllowance = FocusedReactionRailBudget + (maxHeight - FocusedReactionGrowthFrameHeight).coerceAtLeast(0.dp)
    val sizing =
        remember(emojiSize, reactionCount, railWidth, railAllowance) {
            FocusedReactionSizing.fitting(emojiSize, reactionCount, railWidth, railAllowance)
        }
    val railGrowth = if (canReact) sizing.railHeight(reactionCount, railWidth) - FocusedReactionRailBudget else 0.dp
    val previewHeightLimit = (maxHeight - 200.dp - railGrowth.coerceAtLeast(0.dp)).coerceAtLeast(48.dp)
    return FocusedOverlayBudget(sizing, previewHeightLimit, railWidth, columnWidth)
}

/** Positions the focused stack synchronously during layout so height changes clamp without a 1-frame jump. */
private fun Modifier.focusedStackPosition(
    frameHeightPx: Int,
    travel: FocusedStackTravel,
    anchorCenterPx: Int?,
    topInsetPx: Int,
    previewCenterInStackPx: Int?,
): Modifier =
    layout { measurable, incoming ->
        val placeable = measurable.measure(incoming)
        val measuredHeight = placeable.height
        val y =
            if (!travel.moved && measuredHeight > 0) {
                focusedStackRestingOffset(
                    frameHeightPx = frameHeightPx,
                    stackHeightPx = measuredHeight,
                    anchorCenterPx = anchorCenterPx,
                    topInsetPx = topInsetPx,
                    previewCenterInStackPx = previewCenterInStackPx ?: (measuredHeight / 2),
                )
            } else {
                val range = focusedStackTravelRange(frameHeightPx, measuredHeight)
                travel.offset.value.coerceIn(range.start, range.endInclusive)
            }
        layout(placeable.width, measuredHeight) {
            placeable.placeRelative(0, y.roundToInt())
        }
    }

/** Measures the preview for placement and makes the resting bubble a draggable, dismissible picture. */
@Composable
@Suppress("LongParameterList")
private fun FocusedLiftedMessage(
    modifier: Modifier,
    lift: FocusedMessageLift,
    presence: State<Float>,
    heightLimit: Dp,
    drag: Modifier,
    description: String,
    dismissLabel: String,
    holdActive: () -> Boolean,
    onDismiss: () -> Unit,
    onCenterMeasured: (Int) -> Unit,
    preview: @Composable () -> Unit,
) {
    Box(
        modifier =
            modifier
                .testTag("message-actions-preview")
                // Preserve a tappable action viewport even when the excerpt could be very tall.
                .heightIn(max = heightLimit)
                .onPlaced { onCenterMeasured(it.positionInParent().y.roundToInt() + it.size.height / 2) }
                .focusedLiftPreview(lift, presence)
                .then(drag)
                .clearAndSetSemantics {
                    contentDescription = description
                    onClick(dismissLabel) {
                        onDismiss()
                        true
                    }
                }.focusedDismissOnTap(
                    initiatingHoldActive = holdActive,
                    onDismiss = onDismiss,
                    awaitRelease = true,
                ),
    ) { Box(Modifier.clipToBounds(), content = { preview() }) }
}

/** Releases the transcript's draw ownership if the menu closes or the row leaves the composition. */
@Composable
private fun rememberFocusedMessageLift(
    source: FocusedMessageSource?,
    containerStyle: FocusedLiftContainerStyle? = null,
): FocusedMessageLift {
    val motion = rememberSystemAnimationsEnabled()
    val lift = remember(source, motion) { FocusedMessageLift(source, motion, containerStyle) }
    lift.containerStyle = containerStyle
    DisposableEffect(lift) { onDispose { source?.routeDrawingToOverlay(false) } }
    return lift
}

/** Waits for the real content bounds and frame-0 popup draw before starting a lift. */
@Composable
internal fun PrepareFocusedLift(
    lift: FocusedMessageLift,
    stackVisible: Boolean,
    hasPreview: Boolean,
) {
    val canPresent = stackVisible && (!hasPreview || lift.source == null || lift.target != null)
    val view = LocalView.current
    LaunchedEffect(lift, canPresent, view) {
        if (!canPresent) return@LaunchedEffect
        lift.present()
        lift.startMotionAfterFirstDraw(view.isHardwareAccelerated)
    }
}

/** Uses the same transition for the backdrop, preview and controls, starting once the preview can draw. */
@Composable
internal fun rememberFocusedMessagePopupMotion(
    lift: FocusedMessageLift,
    onDismiss: () -> Unit,
): PopupSurfaceMotion =
    rememberPopupSurfaceMotion(
        expanded = true,
        onDismiss = {
            lift.source?.routeDrawingToOverlay(false)
            onDismiss()
        },
        presentationReady = lift.motionStarted,
        dismissEnabled = { !lift.handoffPending },
        onCloseStart = lift::dismiss,
        awaitExitFrame = lift::awaitTranscriptDraw,
    )
