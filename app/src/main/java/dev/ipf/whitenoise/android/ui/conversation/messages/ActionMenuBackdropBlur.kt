@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold

private const val FOCUSED_BACKDROP_ALPHA = 0.88f
internal val ActionMenuBackdropBlurRadius = 24.dp
internal val LocalFocusedMessageBackdrop = compositionLocalOf<FocusedMessageBackdrop?> { null }

/** The active menu supplies presence to the chat's drawing layer. */
@Stable
internal class FocusedMessageBackdrop {
    var owner by mutableStateOf<State<Float>?>(null)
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
    CompositionLocalProvider(LocalFocusedMessageBackdrop provides backdrop) {
        WhiteNoiseScaffold(
            modifier = Modifier.actionMenuBackdropBlur(backdrop).then(modifier),
            contentWindowInsets = contentWindowInsets,
            topNoticeSlot = topNoticeSlot,
            topBar = topBar,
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
    val presence = remember(lift, progress) { derivedStateOf { if (lift.ready) progress.value else 0f } }
    DisposableEffect(backdrop, presence) {
        backdrop.owner = presence
        onDispose { if (backdrop.owner === presence) backdrop.owner = null }
    }
}

/** Keeps the popup's existing scrim window transparent until its source drawing can take over. */
@Composable
internal fun focusedMessageScrim(lift: FocusedMessageLift): Modifier {
    val color = MaterialTheme.colorScheme.surfaceContainerLowest
    return Modifier.drawBehind {
        if (lift.ready && !lift.handedOff) drawRect(color, alpha = FOCUSED_BACKDROP_ALPHA)
    }
}
