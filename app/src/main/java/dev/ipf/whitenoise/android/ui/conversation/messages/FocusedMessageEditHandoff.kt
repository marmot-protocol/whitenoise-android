@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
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
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditPreviewCapture
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditSource
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditPreviewCapture
import dev.ipf.whitenoise.android.ui.conversation.resolveEditParagraphDirection
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

private val FallbackBubbleCornerRadius = 16.dp
private val FallbackBubbleHorizontalInset = 12.dp
private val FallbackBubbleVerticalInset = 8.dp

/** Remembers one non-reactive capture holder for the open focused action menu. */
@Composable
internal fun rememberComposerEditPreviewCapture(): ComposerEditPreviewCapture =
    remember { ComposerEditPreviewCapture() }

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
        if (size.width > 0f && size.height > 0f && origin.x.isFinite() && origin.y.isFinite()) {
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
        if (size.width > 0f && size.height > 0f && origin.x.isFinite() && origin.y.isFinite()) {
            capture.textBoundsOnScreen = Rect(origin, size)
        }
    }
}

/**
 * Returns the edit handoff callback for [FocusedMessageActions]: hides the lifted popup copy,
 * moves the fading backdrop scrim behind the flying bubble, and lets the menu fade out smoothly.
 */
@Composable
internal fun rememberFocusedEditHandoff(
    lift: FocusedMessageLift,
    popupMotion: PopupSurfaceMotion,
    onDismiss: () -> Unit,
): () -> Unit {
    val editMotion = LocalComposerEditMotion.current
    val scrimColor = MaterialTheme.colorScheme.surfaceContainerLowest
    return {
        lift.handoffToOverlay()
        editMotion?.attachHandoffScrim(scrimColor, popupMotion.presence)
        popupMotion.close(onDismiss)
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
        { liftTarget ->
            val source =
                buildComposerEditSource(
                    capture = capture,
                    liftTarget = liftTarget,
                    messageIdHex = messageIdHex,
                    displayedBody = displayedBody,
                    fallbackHorizontalPx = fallbackHorizontalPx,
                    fallbackVerticalPx = fallbackVerticalPx,
                )
            if (editMotion == null || source == null) {
                false
            } else if (editMotion.start(source) && messageActions.beginEditHandoff()) {
                true
            } else {
                editMotion.clear()
                false
            }
        }
    }
}

@Suppress("LongParameterList")
private fun buildComposerEditSource(
    capture: ComposerEditPreviewCapture,
    liftTarget: Rect?,
    messageIdHex: String,
    displayedBody: String,
    fallbackHorizontalPx: Float,
    fallbackVerticalPx: Float,
): ComposerEditSource? {
    val layout = capture.textLayout ?: return null
    val frame = capture.frameBoundsOnScreen ?: liftTarget ?: return null
    if (displayedBody.isBlank()) return null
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
