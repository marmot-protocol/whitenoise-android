@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.layer.drawLayer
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
        if (isValidScreenRect(origin, size)) {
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
        if (isValidScreenRect(origin, size)) {
            capture.textBoundsOnScreen = Rect(origin, size)
        }
    }
}

private fun isValidScreenRect(
    origin: Offset,
    size: Size,
): Boolean {
    val positiveSize = size.width > 0f && size.height > 0f
    val finiteOrigin = origin.x.isFinite() && origin.y.isFinite()
    return positiveSize && finiteOrigin
}

/** Records reaction rail or action menu into host-owned layers so popup teardown never interrupts edit motion. */
@Composable
internal fun Modifier.captureFocusedEditChrome(
    isReaction: Boolean,
    active: Boolean,
): Modifier {
    val editMotion = LocalComposerEditMotion.current
    val layer = editMotion?.let { if (isReaction) it.reactionChromeLayer else it.menuChromeLayer }
    if (editMotion == null || layer == null) return this
    return onGloballyPositioned { coords ->
        if (!active) return@onGloballyPositioned
        val origin = coords.positionOnScreen()
        val size = coords.size.toSize()
        if (isValidScreenRect(origin, size)) {
            val rect = Rect(origin, size)
            if (isReaction) editMotion.reactionChromeBounds = rect else editMotion.menuChromeBounds = rect
        }
    }.drawWithContent {
        if (!active || layer.isReleased || size.width <= 0f || size.height <= 0f) {
            drawContent()
        } else {
            layer.alpha = 1f
            layer.scaleX = 1f
            layer.scaleY = 1f
            layer.record { this@drawWithContent.drawContent() }
            drawLayer(layer)
        }
    }
}

/**
 * Returns the edit handoff callback for [FocusedMessageActions]: transfers the lifted bubble,
 * backdrop scrim, and recorded chrome layers to [LocalComposerEditMotion] and unmounts the popup
 * window immediately so WindowManager teardown finishes well before Gboard rises.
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
        if (editMotion != null) {
            editMotion.attachHandoffScrim(scrimColor)
            onDismiss()
        } else {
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
            if (editMotion == null || source == null || messageActions.isEditingThisMessage) {
                false
            } else if (editMotion.start(source) && messageActions.beginEdit(closeMenu = false)) {
                true
            } else {
                editMotion.clear()
                false
            }
        }
    }
}

/**
 * Drives reaction rail and action menu visibility during an edit handoff from the same shared 0..1
 * flight clock as the rising keyboard, blur, and gliding bubble so every movement starts together.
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
