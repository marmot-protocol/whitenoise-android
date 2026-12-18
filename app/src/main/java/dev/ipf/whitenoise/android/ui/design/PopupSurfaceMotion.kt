package dev.ipf.whitenoise.android.ui.design

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.updateTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

private const val POPUP_INITIAL_SCALE = 0.88f
private const val POPUP_SCALE_GROWTH = 0.12f
private const val POPUP_PIVOT_CENTER = 0.5f

/** Half grown (about 55 ms into the open curve) the surface is under the finger, so its controls take taps. */
private const val POPUP_INPUT_PRESENCE = 0.5f

/** A consumed request stays closed even if its callback leaves the owner mounted. */
private class PopupCloseRequest(
    val action: () -> Unit,
) {
    var consumed = false

    fun complete() {
        if (!consumed) {
            consumed = true
            action()
        }
    }
}

/** One visibility lifetime and growth curve for popup windows and dialog surfaces. */
internal class PopupSurfaceMotion(
    val visible: Boolean,
    private val inputAllowed: () -> Boolean,
    val presence: State<Float>,
    val dismiss: () -> Unit,
    private val requestClose: (() -> Unit) -> Boolean,
    private val cancelClose: () -> Unit,
    private val restoreAfterSourceInvalidation: () -> Unit,
) {
    val acceptsInput: Boolean get() = inputAllowed()

    /** The first terminal action wins synchronously and runs only after the last exit frame. */
    fun close(afterExit: () -> Unit) {
        requestClose(afterExit)
    }

    /**
     * The first terminal action wins synchronously and runs now, while the exit animates. Use it where the owner keeps
     * the surface composed until its exit ends, as a dropdown's `expanded` flag does.
     */
    fun closeNow(action: () -> Unit) {
        if (requestClose {}) action()
    }

    /** Forced owner navigation must not later execute an accepted button action. */
    fun cancelCompletion() = cancelClose()

    /** Geometry loss keeps this owner mounted in its usable native fallback. */
    fun invalidateSource() = restoreAfterSourceInvalidation()

    /** Keep the modal window inert during exit without disposing its native focus or IME host. */
    fun inputModifier(): Modifier =
        Modifier
            .then(if (acceptsInput) Modifier else Modifier.clearAndSetSemantics {})
            .onPreviewKeyEvent { !acceptsInput }
            .pointerInput(inputAllowed, acceptsInput) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!acceptsInput) event.changes.forEach { it.consume() }
                    }
                }
            }

    fun modifier(bottomAnchored: Boolean = false): Modifier =
        Modifier.graphicsLayer {
            alpha = presence.value
            scaleX = POPUP_INITIAL_SCALE + POPUP_SCALE_GROWTH * presence.value
            scaleY = scaleX
            transformOrigin = TransformOrigin(POPUP_PIVOT_CENTER, if (bottomAnchored) 1f else POPUP_PIVOT_CENTER)
        }
}

/**
 * Delay a user dismissal until its last frame, even when the caller conditionally owns the window. A dialog's caller
 * removes it in the same callback that acts, so its terminal action waits for the exit; a menu stays composed through
 * its exit and acts at once through [PopupSurfaceMotion.closeNow]. [onCloseStart] receives the current presence
 * of the surface once a close has been accepted, including an interrupted entry. [awaitExitFrame] may keep
 * the window mounted on the last frame while an underlying destination is being drawn. A new [closeKey] cancels
 * a pending action while keeping the same window and reversing its exit from the current presence.
 */
@Composable
@Suppress("LongParameterList", "CyclomaticComplexMethod", "LongMethod")
// Visibility, input gating, and accepted completion share the same remembered popup lifetime.
internal fun rememberPopupSurfaceMotion(
    expanded: Boolean,
    onDismiss: () -> Unit,
    ownerKey: Any? = Unit,
    animate: Boolean = true,
    dismissEnabled: () -> Boolean = { true },
    onDismissStart: () -> Unit = {},
    presentationReady: Boolean = true,
    inputDuringEntry: Boolean = false,
    closeKey: Any? = Unit,
    onCloseStart: (Float) -> Unit = {},
    awaitExitFrame: (suspend () -> Unit)? = null,
): PopupSurfaceMotion {
    val motion = rememberSystemAnimationsEnabled() && animate
    var completion by remember(ownerKey, expanded, closeKey) { mutableStateOf<PopupCloseRequest?>(null) }
    val visibility = remember(ownerKey) { MutableTransitionState(if (motion) false else expanded) }
    visibility.targetState = expanded && completion == null && (!motion || presentationReady)
    val transition = updateTransition(visibility, label = "popup visibility")
    val presence =
        transition.animateFloat(
            transitionSpec = {
                if (!motion) {
                    snap()
                } else if (targetState) {
                    SurfaceMotion.Open.spec()
                } else {
                    SurfaceMotion.Close.spec()
                }
            },
            label = "popup presence",
        ) { if (it) 1f else 0f }
    val ready = rememberUpdatedState(presentationReady)
    // A surface that opts in grows in place and hit-tests through its scale, so taps reach the control drawn under
    // the finger once it is half grown. Other surfaces, such as a measured morph, wait for settlement.
    val entryInput = rememberUpdatedState(inputDuringEntry)
    val grown = remember(presence) { derivedStateOf { presence.value >= POPUP_INPUT_PRESENCE } }
    val inputAllowed =
        remember(ownerKey, expanded, motion, closeKey) {
            {
                val presented = if (entryInput.value) grown.value else visibility.isIdle && visibility.currentState
                expanded && completion == null && (!motion || (ready.value && visibility.targetState && presented))
            }
        }
    val exitFinished = !motion || (visibility.isIdle && !visibility.currentState)
    val awaitingExit = rememberPopupExitHandoff(ownerKey, completion, exitFinished, awaitExitFrame)
    val close: (() -> Unit) -> Boolean = { action ->
        val accepted = expanded && completion == null
        if (accepted) {
            onCloseStart(if (motion) presence.value else 1f)
            completion = PopupCloseRequest(action)
        }
        accepted
    }
    return PopupSurfaceMotion(
        visible =
            awaitingExit ||
                if (motion) {
                    (expanded && completion == null) ||
                        visibility.targetState ||
                        !visibility.isIdle ||
                        visibility.currentState
                } else {
                    expanded &&
                        completion == null
                },
        inputAllowed = inputAllowed,
        presence = if (motion) presence else rememberUpdatedState(if (expanded && completion == null) 1f else 0f),
        dismiss = {
            if (dismissEnabled() && close(onDismiss)) onDismissStart()
        },
        requestClose = close,
        cancelClose = { completion?.consumed = true },
        // Source geometry loss during an active close must never drop the accepted action or reopen the surface.
        restoreAfterSourceInvalidation = {},
    )
}

/** A replacement or external removal cancels the pending visual handoff with its accepted close. */
@Composable
private fun rememberPopupExitHandoff(
    ownerKey: Any?,
    completion: PopupCloseRequest?,
    exitFinished: Boolean,
    awaitExitFrame: (suspend () -> Unit)?,
): Boolean {
    var handedOff by remember(ownerKey) { mutableStateOf<PopupCloseRequest?>(null) }
    val currentAwait by rememberUpdatedState(awaitExitFrame)
    LaunchedEffect(ownerKey, completion, exitFinished) {
        if (exitFinished && completion != null) {
            currentAwait?.invoke()
            handedOff = completion
            completion.complete()
        }
    }
    return awaitExitFrame != null && completion != null && handedOff !== completion
}
