@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.common.withTransitionClock
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditPreviewCapture
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditSource
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditPreviewCapture
import dev.ipf.whitenoise.android.ui.conversation.resolveEditParagraphDirection
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val EDIT_CONTROLS_EXIT_MILLIS = 96
private val FallbackBubbleCornerRadius = 16.dp
private val FallbackBubbleHorizontalInset = 12.dp
private val FallbackBubbleVerticalInset = 8.dp

/** Returns a modifier recording the composer's pre-scroll editor viewport bounds for landing clip. */
@Composable
internal fun rememberEditEditorViewportModifier(): Modifier {
    val editMotion = LocalComposerEditMotion.current ?: return Modifier
    return Modifier.onGloballyPositioned { editMotion.editorViewport = it }
}

/** Remembers one non-reactive capture holder for the open focused action menu. */
@Composable
internal fun rememberComposerEditPreviewCapture() = remember { ComposerEditPreviewCapture() }

/** Supplies a non-reactive preview capture holder for the open focused action menu. */
@Composable
internal fun ProvideComposerEditPreviewCapture(
    capture: ComposerEditPreviewCapture,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalComposerEditPreviewCapture provides capture, content = content)
}

/** Records the focused bubble frame geometry and visual styling in screen coordinates for edit handoff. */
@Composable
internal fun Modifier.captureFocusedEditFrame(
    presentation: BubblePresentation,
    mine: Boolean,
    mentionedSelf: Boolean,
): Modifier {
    val capture = LocalComposerEditPreviewCapture.current ?: return this
    val amoled = isAmoledSurfaceTheme()
    val border =
        messageBubbleBorder(
            highlighted = false,
            mine = mine,
            persistedFailure = presentation.suppressBorder,
            customBorderArgb = presentation.borderOverrideArgb,
            mentionAccentArgb = presentation.mentionAccentArgb.takeIf { mentionedSelf && amoled },
        )
    val density = LocalDensity.current
    val shape = MaterialTheme.shapes.large
    val fill = colorFromArgb(presentation.backgroundArgb)
    val contentColor = colorFromArgb(presentation.contentArgb)
    val borderColor = (border?.brush as? SolidColor)?.value ?: Color.Transparent
    val strokeWidthPx = with(density) { border?.width?.toPx() ?: 0f }
    val fallbackRadiusPx = with(density) { FallbackBubbleCornerRadius.toPx() }
    SideEffect {
        capture.fill = fill
        capture.contentColor = contentColor
        capture.borderColor = borderColor
        capture.strokeWidthPx = strokeWidthPx
    }
    return onGloballyPositioned { coords ->
        val origin = coords.positionOnScreen()
        val size = coords.size.toSize()
        if (!size.isEmpty() && origin.x.isFinite() && origin.y.isFinite()) {
            capture.frameBoundsOnScreen = Rect(origin, size)
            capture.cornerRadiusPx =
                (shape as? CornerBasedShape)?.topStart?.toPx(size, density) ?: fallbackRadiusPx
        }
    }
}

/** Records the focused preview excerpt screen bounds and latest text layout for edit handoff. */
@Composable
internal fun Modifier.captureFocusedEditText(layout: TextLayoutResult?): Modifier {
    val capture = LocalComposerEditPreviewCapture.current ?: return this
    SideEffect {
        if (layout != null) capture.textLayout = layout
    }
    return onGloballyPositioned { coords ->
        val origin = coords.positionOnScreen()
        val size = coords.size.toSize()
        if (!size.isEmpty() && origin.x.isFinite() && origin.y.isFinite()) {
            capture.textBoundsOnScreen = Rect(origin, size)
        }
    }
}

/**
 * Keep drawing the popup until the host has actually submitted the replacement bubble.
 * The waiting job belongs to this popup and cannot dismiss a replacement after disposal.
 */
@Composable
internal fun rememberFocusedEditHandoff(
    lift: FocusedMessageLift,
    popupMotion: PopupSurfaceMotion,
    onDismiss: () -> Unit,
): () -> Unit {
    val editMotion = LocalComposerEditMotion.current
    val scrimColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val scope = rememberCoroutineScope()
    val dismiss = rememberUpdatedState(onDismiss)
    return {
        val flight = editMotion?.flight
        if (editMotion != null && flight != null) {
            flight.fromPopup = true
            lift.handoffStarted = true
            editMotion.attachHandoffScrim(scrimColor)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // A slow first editor layout can otherwise consume the entire fade between two popup draws.
                withTransitionClock {
                    lift.editControlsAlpha.animateTo(0f, tween(EDIT_CONTROLS_EXIT_MILLIS, easing = LinearEasing))
                }
            }
            scope.launch {
                flight.preview.awaitRelease()
                lift.handoffToOverlay()
                // Retire this window as soon as both the picture and its commands have cleared.
                snapshotFlow {
                    editMotion.flight !== flight ||
                        lift.editControlsAlpha.value <= 0f ||
                        editMotion.popupChromeAlpha() <= 0f
                }.first { it }
                dismiss.value()
            }
        } else {
            lift.handoffToOverlay()
            popupMotion.close(onDismiss)
        }
    }
}

/**
 * Builds the `onEditHandoff` callback for a message bubble's action menu. When edit motion is
 * enabled and the focused preview captured valid text geometry, launches the bubble-to-composer
 * flight and begins edit mode immediately so the menu fade, composer expansion, keyboard rise,
 * and bubble flight run as one unified animation.
 */
@Composable
internal fun rememberMessageEditHandoff(
    capture: ComposerEditPreviewCapture,
    messageIdHex: String,
    displayedBody: String,
    messageActions: MessageBubbleActions,
): (Rect?) -> Boolean {
    val editMotion = LocalComposerEditMotion.current
    val density = LocalDensity.current
    val fallbackHorizontalPx = with(density) { FallbackBubbleHorizontalInset.toPx() }
    val fallbackVerticalPx = with(density) { FallbackBubbleVerticalInset.toPx() }
    return remember(
        editMotion,
        capture,
        messageIdHex,
        displayedBody,
        messageActions,
        fallbackHorizontalPx,
        fallbackVerticalPx,
    ) {
        { _ ->
            val source =
                buildComposerEditSource(
                    capture = capture,
                    messageIdHex = messageIdHex,
                    displayedBody = displayedBody,
                    fallbackHorizontalPx = fallbackHorizontalPx,
                    fallbackVerticalPx = fallbackVerticalPx,
                )
            if (editMotion == null || messageActions.isEditingThisMessage) {
                false
            } else if (!editMotion.enabled && editMotion.onEditStarted != null) {
                // Commit the selected draft and Edit controls together, before the popup uncovers them.
                messageActions.beginEdit(closeMenu = false).also { accepted ->
                    if (accepted) editMotion.onEditStarted?.invoke()
                }
            } else if (source != null && editMotion.start(source) && messageActions.beginEdit(closeMenu = false)) {
                editMotion.onEditStarted?.invoke()
                true
            } else {
                editMotion.clear()
                false
            }
        }
    }
}

/**
 * Computes reaction-rail and action-menu opacity as a fallback bound during edit handoff so chrome
 * finishes clearing well before the gliding bubble reaches the composer even on fast flights.
 */
internal fun editChromeAlpha(
    presence: Float,
    handedOff: Boolean,
    handoffProgress: Float = 1f,
): Float =
    if (handedOff) {
        (1f - handoffProgress / EDIT_CHROME_EXIT_END).coerceIn(0f, 1f)
    } else {
        presence
    }

internal const val EDIT_CHROME_EXIT_END = 0.48f

/** The commands leave with the message, even when the keyboard takes longer to start. */
internal fun ComposerEditMotion.popupChromeAlpha(): Float = editChromeAlpha(1f, true, handoffProgress)

/** Resolves optional origin-aware click handlers for message actions without inflating [MessageActionMenu]. */
internal fun messageActionClickAt(
    kind: MessageActionKind?,
    onInfoAt: ((Rect?) -> Unit)?,
    onForwardAt: ((Rect?) -> Unit)?,
): ((Rect?) -> Unit)? =
    when (kind) {
        MessageActionKind.Info -> onInfoAt
        MessageActionKind.Forward -> onForwardAt
        else -> null
    }

@Suppress("LongParameterList")
private fun buildComposerEditSource(
    capture: ComposerEditPreviewCapture,
    messageIdHex: String,
    displayedBody: String,
    fallbackHorizontalPx: Float,
    fallbackVerticalPx: Float,
): ComposerEditSource? {
    val layout = capture.textLayout
    val frame = capture.frameBoundsOnScreen
    if (layout == null || frame == null || displayedBody.isBlank()) return null
    val textBounds =
        capture.textBoundsOnScreen ?: Rect(
            left = frame.left + fallbackHorizontalPx,
            top = frame.top + fallbackVerticalPx,
            right = (frame.right - fallbackHorizontalPx).coerceAtLeast(frame.left + fallbackHorizontalPx),
            bottom = (frame.bottom - fallbackVerticalPx).coerceAtLeast(frame.top + fallbackVerticalPx),
        )
    return ComposerEditSource(
        messageIdHex = messageIdHex,
        text = displayedBody,
        layout = layout,
        frameBoundsOnScreen = frame,
        textBoundsOnScreen = textBounds,
        fill = capture.fill,
        contentColor = capture.contentColor,
        borderColor = capture.borderColor,
        strokeWidthPx = capture.strokeWidthPx,
        cornerRadiusPx = capture.cornerRadiusPx,
        paragraphDirection = resolveEditParagraphDirection(layout),
    )
}
