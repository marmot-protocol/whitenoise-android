package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ControlMorphSurface
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.common.NativePageBody
import dev.ipf.whitenoise.android.ui.common.controlMorphSurface
import dev.ipf.whitenoise.android.ui.common.drawControlMorphPen
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlHandoff
import kotlin.math.ceil

/** The shell connects only these two real controls; no composer or draft state is shared. */
internal enum class ComposerFabEndpoint { Composer, NewMessage }

internal val LocalComposerFabHandoff = staticCompositionLocalOf<MeasuredControlHandoff?> { null }

/** Remembers the shell's FAB-to-composer handoff with phase-separated pen and composer content fades. */
@Composable
internal fun rememberComposerFabHandoff(
    owner: Any?,
    destination: ComposerFabEndpoint?,
): MeasuredControlHandoff =
    rememberMeasuredControlHandoff(
        owner = owner,
        destination = destination,
        morphSurface = true,
        followMovingTarget = true,
        closeDestination = ComposerFabEndpoint.NewMessage,
        separateContentFade = true,
    )

/** The live editor keeps its owner; the pen's decorative glyph travels with the measured container. */
@Composable
internal fun Modifier.composerFabSurface(
    endpoint: ComposerFabEndpoint,
    fill: Color,
    border: Color?,
    radiusDp: Float,
    morphing: Boolean,
): Modifier {
    if (!LocalControlHandoffEndpointCurrent.current) return clearAndSetSemantics { }.drawWithContent { }
    val density = LocalDensity.current
    return controlMorphSurface(
        LocalComposerFabHandoff.current,
        endpoint,
        ControlMorphSurface(
            fill,
            border,
            with(density) { radiusDp.dp.toPx() },
            with(density) { ceil(1.dp.toPx()) },
            decorationAlpha = if (endpoint == ComposerFabEndpoint.NewMessage) 1f else 0f,
        ),
        nativeChromeSettled = !morphing,
    )
}

/**
 * Keeps editor and sibling actions on the container clock without animating their input owner.
 * While the rendered content alpha is 0 the content is invisible, so a press settles the morph
 * (the intended tap-during-motion behaviour) but its whole gesture is consumed before it reaches
 * hidden controls, and the content is hidden from accessibility. Controls that read consumed
 * presses (hold-to-record) must also ask [MeasuredControlHandoff.settlePress].
 */
@Composable
internal fun Modifier.composerFabContent(): Modifier {
    val state = LocalComposerFabHandoff.current
    val current = LocalControlHandoffEndpointCurrent.current
    // Recomposes only when visibility flips, so the semantics flag never goes stale mid-morph.
    val hiddenFromAccessibility by remember(state, current) {
        derivedStateOf { current && (state?.renderedContentAlpha ?: 1f) <= 0f }
    }
    return graphicsLayer { alpha = if (current) state?.renderedContentAlpha ?: 1f else 0f }
        .semantics { if (hiddenFromAccessibility) hideFromAccessibility() }
        .pointerInput(state, current) {
            if (!current || state == null) return@pointerInput
            awaitPointerEventScope {
                // Decided once at the down, even if an outer surface already settled the morph for it.
                var swallowing = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val down = event.changes.firstOrNull { it.changedToDownIgnoreConsumed() }
                    if (down != null) {
                        swallowing = state.settlePress(down.uptimeMillis)
                    } else {
                        event.changes.firstOrNull { it.pressed }?.let { state.settlePress(it.uptimeMillis) }
                    }
                    if (swallowing) event.changes.forEach { it.consume() }
                    if (event.changes.none { it.pressed }) swallowing = false
                }
            }
        }
}

/** Whether the content of the composer is drawn in full: not fading in, and not on a page that is on its way out. */
@Composable
internal fun composerFabContentShown(): State<Boolean> {
    val state = LocalComposerFabHandoff.current
    val current = LocalControlHandoffEndpointCurrent.current
    return remember(state, current) { derivedStateOf { current && (state?.renderedContentAlpha ?: 1f) >= 1f } }
}

/**
 * For gestures that accept consumed presses: true when the press at an uptime landed on content the
 * handoff still hid, so it may only settle the morph and must not start recording or dictation.
 */
@Composable
internal fun rememberComposerFabHiddenPress(): (Long) -> Boolean {
    val state by rememberUpdatedState(LocalComposerFabHandoff.current)
    val current by rememberUpdatedState(LocalControlHandoffEndpointCurrent.current)
    return remember { { uptimeMillis -> current && state?.settlePress(uptimeMillis) == true } }
}

/** The painted grip follows the moving top border without moving its gesture or semantics owner. */
@Composable
internal fun Modifier.composerFabGrip(): Modifier {
    val state = LocalComposerFabHandoff.current
    val current = LocalControlHandoffEndpointCurrent.current
    return graphicsLayer {
        alpha = if (current) state?.renderedContentAlpha ?: 1f else 0f
        val moving = state?.renderedBounds
        val target = state?.targetBounds
        translationX = if (moving != null && target != null) moving.center.x - target.center.x else 0f
        translationY = if (moving != null && target != null) moving.top - target.top else 0f
    }
}

/** Paints one noninteractive pen above the host's chrome, outside each endpoint's local clip. */
@Composable
internal fun Modifier.composerFabPenDecoration(state: MeasuredControlHandoff): Modifier {
    val painter = painterResource(R.drawable.ic_edit)
    val tint = MaterialTheme.colorScheme.onSurface
    var origin by remember(state) { mutableStateOf(Offset.Zero) }
    return onPlaced { origin = it.positionInWindow() }
        .drawWithContent {
            drawContent()
            if (state.presentationActive) {
                val alpha = state.presentationDecorationAlpha
                state.presentationBounds?.takeIf { alpha > 0f }?.let { bounds ->
                    drawControlMorphPen(bounds.translate(-origin), painter, tint, alpha)
                }
            }
        }
}

/** The retained route owns body geometry; live bottom controls remain outside that native paint region. */
internal data class ConversationBodyMotion(
    val nativeBody: NativePageBody,
)

internal val LocalConversationBodyMotion = staticCompositionLocalOf<ConversationBodyMotion?> { null }

/** Reports the real list/transcript boundary without moving its text or the live editor. */
@Composable
internal fun Modifier.conversationRouteBodyMotion(): Modifier {
    val motion = LocalConversationBodyMotion.current ?: return this
    val view = LocalView.current
    return onGloballyPositioned { motion.nativeBody.bounds = it.motionBoundsOnScreen(view) }
}
