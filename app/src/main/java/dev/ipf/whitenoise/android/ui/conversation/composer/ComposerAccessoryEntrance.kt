@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.AppMotionCloseEasing
import kotlin.math.roundToInt

internal const val COMPOSER_ACCESSORY_ENTRANCE_MILLIS = 180
internal const val COMPOSER_ACCESSORY_EXIT_MILLIS = 150
private const val COMPOSER_ACCESSORY_START_SCALE = 0.96f
private val ComposerAccessoryRiseDistance = 8.dp

/** Bottom-centre origin so the accessory rises out of the composer edge. */
private val ComposerAccessoryOrigin = TransformOrigin(0.5f, 1f)

/**
 * Remembers whether the composer has already been drawn. A reply restored with the draft is part of
 * the first frame and appears without motion; only a reply chosen while the composer is open animates.
 */
internal class ComposerAccessoryEntranceGate {
    var armed: Boolean = false
}

@Composable
internal fun rememberComposerAccessoryEntranceGate(): ComposerAccessoryEntranceGate {
    val gate = remember { ComposerAccessoryEntranceGate() }
    SideEffect { gate.armed = true }
    return gate
}

/**
 * Entrance progress for one accessory [key]. Only the drawn layer moves, so the composer height and
 * the timeline anchor that follows it change once, exactly as before.
 */
@Composable
internal fun rememberComposerAccessoryEntrance(
    key: Any?,
    gate: ComposerAccessoryEntranceGate,
    motionEnabled: Boolean,
    exit: ComposerAccessoryExit? = null,
): () -> Float {
    val progress = remember(key) { Animatable(if (motionEnabled && gate.armed) 0f else 1f) }
    val reader = remember(progress) { { progress.value } }
    exit?.entranceProgress = reader
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(COMPOSER_ACCESSORY_ENTRANCE_MILLIS, easing = FastOutSlowInEasing))
    }
    return reader
}

/** Fades the accessory in while it rises 8dp and grows from its bottom edge into place. */
internal fun Modifier.composerAccessoryEntrance(progress: () -> Float): Modifier =
    graphicsLayer {
        val value = progress().coerceIn(0f, 1f)
        alpha = value
        val scale = COMPOSER_ACCESSORY_START_SCALE + (1f - COMPOSER_ACCESSORY_START_SCALE) * value
        scaleX = scale
        scaleY = scale
        translationY = (1f - value) * ComposerAccessoryRiseDistance.toPx()
        transformOrigin = ComposerAccessoryOrigin
    }

/** One reply-exit animation token so an interrupted exit cannot clear a replacement reply. */
internal class ComposerAccessoryExitSession(
    val startProgress: Float,
) {
    val progress = Animatable(startProgress)
    var done by mutableStateOf(false)
}

/**
 * Keeps the last drawn frame of an accessory (the reply preview) so it can leave the way it came in.
 * The live accessory is removed at once, so its click targets, semantics and state are gone; only
 * this inert layer plays the mirrored exit while the slot keeps its height, and the composer then
 * shrinks once, exactly as it grew once on entrance.
 */
@Stable
internal class ComposerAccessoryExit(
    internal val layer: GraphicsLayer,
) {
    internal var captured: Boolean = false
    internal var widthPx: Int = 0
    internal var heightPx: Int = 0
    internal var entranceProgress: () -> Float = { 1f }
    internal var lastPresent: Boolean = false
    internal var session: ComposerAccessoryExitSession? = null

    val exiting: Boolean
        get() = session?.let { !it.done } == true

    internal val canReplayExit: Boolean
        get() = lastPresent && captured && heightPx > 0

    internal val progressValue: Float
        get() = session?.progress?.value ?: 1f

    internal fun clearIfCurrent(expected: ComposerAccessoryExitSession) {
        if (session !== expected) return
        expected.done = true
        captured = false
        widthPx = 0
        heightPx = 0
        entranceProgress = { 1f }
    }

    internal fun clear() {
        session?.done = true
        session = null
        captured = false
        widthPx = 0
        heightPx = 0
        entranceProgress = { 1f }
    }
}

@Composable
internal fun rememberComposerAccessoryExit(
    present: Boolean,
    motionEnabled: Boolean,
): ComposerAccessoryExit {
    val layer = rememberGraphicsLayer()
    val exit = remember(layer) { ComposerAccessoryExit(layer) }
    val previousSession = exit.session
    val session =
        remember(exit, present, motionEnabled) {
            if (!present && motionEnabled && exit.canReplayExit) {
                val start = Snapshot.withoutReadObservation { exit.entranceProgress() }.coerceIn(0f, 1f)
                ComposerAccessoryExitSession(startProgress = start)
            } else {
                null
            }
        }
    exit.session = session
    SideEffect {
        if (previousSession !== session) previousSession?.done = true
        exit.lastPresent = present
        if (!present && session == null) exit.clear()
    }
    LaunchedEffect(exit, session) {
        if (session == null) return@LaunchedEffect
        val duration = (COMPOSER_ACCESSORY_EXIT_MILLIS * session.startProgress).roundToInt().coerceAtLeast(1)
        try {
            session.progress.animateTo(0f, tween(duration, easing = AppMotionCloseEasing))
        } finally {
            exit.clearIfCurrent(session)
        }
    }
    return exit
}

/** Records the accessory's latest frame into [exit] once per draw while drawing it normally. */
internal fun Modifier.composerAccessoryExitSource(exit: ComposerAccessoryExit): Modifier =
    drawWithContent {
        val width = size.width.toInt()
        val height = size.height.toInt()
        if (width > 0 && height > 0) {
            exit.layer.record(size = IntSize(width, height)) {
                this@drawWithContent.drawContent()
            }
            exit.captured = true
            exit.widthPx = width
            exit.heightPx = height
            drawLayer(exit.layer)
        } else {
            drawContent()
        }
    }

/** Draws the exiting accessory layer: the entrance in reverse (fade, shrink, sink 8dp). */
internal fun Modifier.composerAccessoryExitGhost(exit: ComposerAccessoryExit): Modifier =
    composerAccessoryEntrance { exit.progressValue }
        .drawBehind {
            if (exit.captured) drawLayer(exit.layer)
        }
