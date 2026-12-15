package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.conversation.messages.forwardBlockedReasonLabel
import kotlin.math.roundToInt

internal const val MEDIA_VIEWER_TOP_CHROME_TAG = "conversation.media.viewer.topChrome"
internal const val MEDIA_VIEWER_BOTTOM_CHROME_TAG = "conversation.media.viewer.bottomChrome"
internal const val MEDIA_VIEWER_PAGE_GESTURE_TAG = "conversation.media.viewer.pageGesture"
internal const val MEDIA_VIEWER_CONTENT_TAG = "conversation.media.viewer.content"

/** Arbitrates image single-tap chrome toggles against double-tap zoom with its viewport position. */
internal fun Modifier.viewerTapGestureModifier(
    gestureKey: Any?,
    onSingleTap: () -> Unit,
    onDoubleTap: (Offset) -> Unit,
): Modifier =
    pointerInput(gestureKey) {
        detectTapGestures(
            onTap = { onSingleTap() },
            onDoubleTap = onDoubleTap,
        )
    }

/**
 * Keeps an image-session choice across images while ensuring video controls cannot be stranded. A video page
 * always opens with its chrome, then its playback controls and the chrome reveal and hide together.
 */
internal fun mediaViewerChromeVisibilityAfterPageChange(
    currentlyVisible: Boolean,
    pageIsVideo: Boolean,
): Boolean = currentlyVisible || pageIsVideo

/** Safe-area sides the media body always pads itself away from, whether or not the chrome shows (#3801). */
internal val MEDIA_VIEWER_CONTENT_INSET_SIDES = WindowInsetsSides.Horizontal + WindowInsetsSides.Vertical

/** One short fade for the chrome and the video controls, so a toggle never flickers. */
internal const val MEDIA_VIEWER_CHROME_FADE_MILLIS = 200

/** Fixed action row height above the bottom inset, including when a download is required. */
internal val MEDIA_VIEWER_BOTTOM_ACTIONS_HEIGHT = 64.dp

/**
 * How far the bottom actions overlap the bottom of the media body when they show. Video controls pad themselves by
 * this much so the seek bar sits just above the actions instead of under them.
 */
internal val LocalMediaViewerBottomActionsClearance = staticCompositionLocalOf { 0.dp }

/** Bottom controls for the current page, shared by conversation and gallery viewers. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MediaViewerBottomActions(
    onShare: (() -> Unit)?,
    onForwardMessage: (() -> Unit)?,
    forwardBlockedReason: ForwardBlockedReason?,
    snackbarHostState: SnackbarHostState,
    actionsEnabled: Boolean,
    icons: MediaViewerChromeIcons,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(MEDIA_VIEWER_BOTTOM_ACTIONS_HEIGHT)
                .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onShare != null) {
            IconButton(
                onClick = onShare,
                enabled = actionsEnabled,
                modifier = Modifier.size(48.dp).testTag("conversation.media.viewer.share"),
            ) {
                Icon(icons.share, contentDescription = stringResource(R.string.share))
            }
        }
        if (onForwardMessage != null || forwardBlockedReason != null) {
            // Retire both the pending tap and its feedback when the file becomes available.
            key(forwardBlockedReason, actionsEnabled) {
                val reason = forwardBlockedReason?.let { forwardBlockedReasonLabel(it) }
                var explaining by remember { mutableStateOf(false) }
                if (reason != null && explaining) {
                    LaunchedEffect(reason, snackbarHostState) {
                        snackbarHostState.showSnackbar(
                            ToastSnackbarVisuals(message = reason, kind = TransientNoticeKind.Information),
                        )
                        explaining = false
                    }
                }
                IconButton(
                    onClick = { if (reason != null) explaining = true else onForwardMessage?.invoke() },
                    enabled = actionsEnabled,
                    modifier =
                        Modifier
                            .size(48.dp)
                            .testTag("conversation.media.viewer.forward")
                            .semantics { if (reason != null) stateDescription = reason },
                ) {
                    Icon(
                        icons.forward,
                        contentDescription = stringResource(R.string.media_viewer_forward_message),
                        tint =
                            if (reason == null) {
                                LocalContentColor.current
                            } else {
                                IconButtonDefaults.iconButtonColors().disabledContentColor
                            },
                    )
                }
            }
        }
    }
}

/** Draws the viewer backdrop with opacity synchronized to the thumbnail travel fraction. */
internal fun Modifier.mediaViewerBackdrop(
    color: Color,
    travelProgress: () -> Float,
): Modifier =
    drawBehind {
        val alpha = travelProgress()
        if (alpha > 0f) drawRect(color.copy(alpha = color.alpha * alpha))
    }

/**
 * Animates the viewer snackbar's top offset between the unconsumed status-bar inset and the measured top chrome
 * height in sync with the chrome fade, returning a [State] read only in the layout phase so header measurement
 * and chrome animation never recompose the viewer frame.
 */
@Composable
internal fun rememberMediaViewerSnackbarTopInset(
    chromeShown: Boolean,
    topChromeHeight: () -> Int,
    contentWindowInsets: WindowInsets,
    consumedInsets: () -> WindowInsets,
): State<Int> {
    val density = LocalDensity.current
    val fraction =
        animateFloatAsState(
            targetValue = if (chromeShown) 1f else 0f,
            animationSpec = tween(MEDIA_VIEWER_CHROME_FADE_MILLIS),
            label = "mediaViewerSnackbarInset",
        )
    return remember(density, contentWindowInsets, topChromeHeight, consumedInsets, fraction) {
        derivedStateOf {
            val topSystemInset = contentWindowInsets.exclude(consumedInsets()).getTop(density)
            val target = maxOf(topChromeHeight(), topSystemInset)
            (topSystemInset + (target - topSystemInset) * fraction.value).roundToInt()
        }
    }
}
