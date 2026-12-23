@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.EDIT_HANDOFF_SCRIM_ALPHA
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion

internal val ActionMenuBackdropBlurRadius = 24.dp
internal val LocalFocusedMessageBackdrop = compositionLocalOf<FocusedMessageBackdrop?> { null }

/** Measured height in pixels of the conversation scaffold's top bar so tall bottom bars never overlap it. */
internal val LocalConversationTopBarHeightPx = compositionLocalOf { 0 }

/** The active menu supplies presence to the chat's drawing layer. */
@Stable
internal class FocusedMessageBackdrop {
    var owner by mutableStateOf<State<Float>?>(null)

    /** A static popup owns its dim layer while the activity supplies the blur. */
    var popupScrimOwner by mutableStateOf<State<Float>?>(null)
    val presence: Float get() = owner?.value ?: 0f
}

/** Progress is read in the layer block so animation frames do not recompose the conversation. */
internal fun Modifier.actionMenuBackdropBlur(backdrop: FocusedMessageBackdrop): Modifier =
    graphicsLayer {
        val radiusPx = ActionMenuBackdropBlurRadius.toPx() * backdrop.presence
        renderEffect = if (radiusPx > 0f) BlurEffect(radiusPx, radiusPx, TileMode.Clamp) else null
        shape = RectangleShape
        clip = true
    }

/** Gives this conversation one backdrop, shared by the scaffold and its focused-message overlay. */
@Composable
@Suppress("LongParameterList")
internal fun FocusedMessageScaffold(
    modifier: Modifier,
    contentWindowInsets: WindowInsets,
    topNoticeSlot: Boolean,
    topBar: @Composable () -> Unit,
    bottomBar: @Composable () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    val backdrop = LocalFocusedMessageBackdrop.current ?: remember { FocusedMessageBackdrop() }
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    CompositionLocalProvider(
        LocalFocusedMessageBackdrop provides backdrop,
        LocalConversationTopBarHeightPx provides topBarHeightPx,
    ) {
        WhiteNoiseScaffold(
            modifier = Modifier.actionMenuBackdropBlur(backdrop).then(modifier),
            contentWindowInsets = contentWindowInsets,
            topNoticeSlot = topNoticeSlot,
            topBar = {
                Box(Modifier.onSizeChanged { topBarHeightPx = it.height }) {
                    topBar()
                }
            },
            bottomBar = bottomBar,
            content = content,
        )
    }
}

/** The blur starts with the lifted drawing and ends at the landing frame. */
@Composable
internal fun FocusedMessageBackdropLease(
    lift: FocusedMessageLift,
    progress: State<Float>,
) {
    val backdrop = LocalFocusedMessageBackdrop.current ?: return
    val presence =
        remember(lift, progress) {
            derivedStateOf { if (lift.backdropReady) maxOf(progress.value, lift.returnBackdropPresence) else 0f }
        }
    DisposableEffect(backdrop, presence) {
        backdrop.owner = presence
        if (!lift.motionEnabled) backdrop.popupScrimOwner = presence
        onDispose {
            if (backdrop.owner === presence) backdrop.owner = null
            if (backdrop.popupScrimOwner === presence) backdrop.popupScrimOwner = null
        }
    }
}

/** One dim layer covers the chat even while the menu and edit overlay are both visible. */
@Composable
internal fun ConversationScrim(
    backdrop: FocusedMessageBackdrop,
    editMotion: ComposerEditMotion,
) {
    if (backdrop.owner == null || backdrop.owner === backdrop.popupScrimOwner) return
    val fallback = MaterialTheme.colorScheme.surfaceContainerLowest
    Canvas(Modifier.fillMaxSize()) {
        val color = editMotion.flight?.scrimColor?.takeIf { it.alpha > 0f } ?: fallback
        drawRect(color, alpha = backdrop.presence * EDIT_HANDOFF_SCRIM_ALPHA)
    }
}

/** An animated popup outside a composer host uses the separate dim layer. */
@Composable
internal fun focusedMessageScrim(lift: FocusedMessageLift): Modifier {
    if (!lift.motionEnabled || LocalComposerEditMotion.current != null) return Modifier
    val color = MaterialTheme.colorScheme.surfaceContainerLowest
    return Modifier.drawBehind {
        // The scrim window already follows the popup animation's presence.
        if (lift.ready && !lift.handedOff) drawRect(color, alpha = EDIT_HANDOFF_SCRIM_ALPHA)
    }
}

/** Draw the static dim layer in the controls' window so the two appear and disappear in the same frame. */
@Composable
internal fun focusedMessageFrame(
    lift: FocusedMessageLift,
    presence: State<Float>,
): Modifier {
    val frame = Modifier.fillMaxSize()
    if (lift.motionEnabled || !lift.ready) return frame
    val color = MaterialTheme.colorScheme.surfaceContainerLowest
    return frame.drawBehind {
        if (!lift.handedOff && presence.value > 0f) drawRect(color, alpha = EDIT_HANDOFF_SCRIM_ALPHA)
    }
}
