@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMotionEnabled
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MAX_REGISTERED_MEDIA_THUMBNAILS = 128
private const val MEDIA_OPEN_MILLIS = APP_MOTION_OPEN_MILLIS
internal const val MEDIA_CLOSE_MILLIS = APP_MOTION_CLOSE_MILLIS

// Spread the large change in photo size across the flight. Both directions start and land at rest.
private val MediaViewerTravelEasing = CubicBezierEasing(0.25f, 0f, 0.6f, 1f)

/** Reversing an opening still covers only the distance already travelled. */
internal fun mediaViewerTravelTween(
    closing: Boolean,
    remaining: Float,
): TweenSpec<Float> {
    val baseMillis = if (closing) MEDIA_CLOSE_MILLIS else MEDIA_OPEN_MILLIS
    return tween((baseMillis * remaining).roundToInt(), easing = MediaViewerTravelEasing)
}

/** Visible, already drawn pixels only. No media reads, decodes or saved state. */
internal class MediaViewerThumbnailRegistry {
    internal class Thumbnail(
        val layer: GraphicsLayer,
        val sourceEpoch: ULong,
        private val geometry: (() -> Pair<Rect, MediaThumbnailCorners>?)? = null,
    ) {
        val token = Any()
        private var measuredBounds = Rect.Zero
        private var measuredCorners = MediaThumbnailCorners()
        var bounds: Rect
            get() = if (geometry == null) measuredBounds else geometry.invoke()?.first ?: Rect.Zero
            set(value) {
                measuredBounds = value
            }
        var ready = false

        /** One fresh measurement shared by eligibility, bounds and corners for this lookup only. */
        fun readGeometry(): Pair<Rect, MediaThumbnailCorners>? {
            if (!ready) return null
            val current = if (geometry == null) measuredBounds to measuredCorners else geometry.invoke()
            return current?.takeIf { (bounds, _) -> bounds.width > 0f && bounds.height > 0f }
        }

        var corners: MediaThumbnailCorners
            get() = if (geometry == null) measuredCorners else geometry.invoke()?.second ?: MediaThumbnailCorners()
            set(value) {
                measuredCorners = value
            }
    }

    private val thumbnails =
        androidx.compose.runtime.mutableStateMapOf<ConversationMediaViewerAttachmentId, List<Thumbnail>>()

    private var overflowed by mutableStateOf(false)
    private var activeTravelId: ConversationMediaViewerAttachmentId? = null
    private var activeTravelPredicate: (() -> Boolean)? = null
    private val travelSignals = HashMap<ConversationMediaViewerAttachmentId, MutableState<(() -> Boolean)?>>()

    /** Publishes the active travel id and live predicate without invalidating unrelated thumbnails. */
    internal fun bindActiveTravel(
        id: ConversationMediaViewerAttachmentId?,
        active: (() -> Boolean)?,
    ) {
        val previousId = activeTravelId
        if (previousId != null && previousId != id) travelSignals[previousId]?.value = null
        val predicate = if (id != null) active else null
        activeTravelId = if (predicate != null) id else null
        activeTravelPredicate = predicate
        if (id != null) travelSignals[id]?.value = predicate
    }

    /** Clears the active travel binding only when [active] is still the live owner. */
    internal fun clearActiveTravel(active: () -> Boolean) {
        if (activeTravelPredicate !== active) return
        val previousId = activeTravelId
        activeTravelId = null
        activeTravelPredicate = null
        if (previousId != null) travelSignals[previousId]?.value = null
    }

    /** True during draw when the viewer owns [id]'s pixels so the underlying tile does not ghost behind the scrim. */
    internal fun isTraveling(id: ConversationMediaViewerAttachmentId): Boolean {
        val predicate =
            travelSignals[id]?.value ?: activeTravelPredicate.takeIf { activeTravelId == id }
        return predicate?.invoke() == true
    }

    /**
     * Adds a drawn thumbnail for [id], keeping duplicates so resolution can refuse ambiguous origins. Reaching the
     * cap clears and permanently disables this registry, so its owner falls back to the direct presentation.
     */
    internal fun register(
        id: ConversationMediaViewerAttachmentId,
        thumbnail: Thumbnail,
    ) {
        if (overflowed) return
        if (thumbnails.values.sumOf { it.size } >= MAX_REGISTERED_MEDIA_THUMBNAILS) {
            // Prefer the direct presentation for this owner over retaining unbounded draw layers or
            // mistaking an untracked duplicate for a unique source. A new owner creates a fresh registry.
            overflowed = true
            thumbnails.clear()
            travelSignals.values.forEach { it.value = null }
            travelSignals.clear()
            return
        }
        val signal = travelSignals.getOrPut(id) { mutableStateOf(null) }
        if (activeTravelId == id) signal.value = activeTravelPredicate
        thumbnails[id] = thumbnails[id].orEmpty() + thumbnail
    }

    /** Unregisters exactly this [thumbnail] instance, dropping the key once none remain. */
    internal fun remove(
        id: ConversationMediaViewerAttachmentId,
        thumbnail: Thumbnail,
    ) {
        val remaining = thumbnails[id].orEmpty().filterNot { it === thumbnail }
        if (remaining.isEmpty()) {
            thumbnails.remove(id)
            travelSignals.remove(id)?.value = null
        } else {
            thumbnails[id] = remaining
        }
    }

    /** Resolves current visibility once; no geometry is cached across frames or source mutations. */
    internal fun resolve(id: ConversationMediaViewerAttachmentId): ResolvedThumbnail? {
        var found: ResolvedThumbnail? = null
        for (thumbnail in thumbnails[id].orEmpty()) {
            val (bounds, corners) = thumbnail.readGeometry() ?: continue
            // A quoted/duplicated visible rendering must never become an arbitrary origin.
            if (found != null) return null
            found = ResolvedThumbnail(thumbnail, bounds, corners)
        }
        return found
    }

    /** Supplies the current unique registration to callers that do not consume a draw snapshot. */
    internal fun find(id: ConversationMediaViewerAttachmentId): Thumbnail? = resolve(id)?.thumbnail

    /** Ephemeral draw input; retaining this value must never replace a subsequent visibility lookup. */
    internal data class ResolvedThumbnail(
        val thumbnail: Thumbnail,
        val bounds: Rect,
        val corners: MediaThumbnailCorners,
    )
}

private val LocalMediaThumbnailCanvas = staticCompositionLocalOf<(() -> LayoutCoordinates?)?> { null }

/** Marks a masonry album's outer clip so grid tiles can tell which of their corners are rounded. */
@Composable
internal fun MediaThumbnailCanvas(content: @Composable () -> Unit) {
    val canvas = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val readCanvas = remember(canvas) { { canvas[0] } }
    CompositionLocalProvider(LocalMediaThumbnailCanvas provides readCanvas) {
        Box(Modifier.onGloballyPositioned { canvas[0] = it }) { content() }
    }
}

private val LocalMediaReadingViewport = staticCompositionLocalOf<(() -> Rect?)?> { null }

/** The current motion-eligible thumbnail host also scopes its controls' press feedback. */
internal val LocalMediaViewerThumbnails = staticCompositionLocalOf<MediaViewerThumbnailRegistry?> { null }

/** Travel progress (`0f..1f`) shared with the viewer frame so background and chrome fade in sync with the thumbnail. */
internal val LocalMediaViewerTravelProgress = staticCompositionLocalOf<() -> Float> { { 1f } }

/**
 * Publishes [registry] to thumbnails below only while [enabled] and conversation motion is on, so disabled motion
 * registers nothing. A [readingViewport] further limits sources to those drawn entirely inside it.
 */
@Composable
internal fun MediaViewerThumbnailHost(
    registry: MediaViewerThumbnailRegistry,
    enabled: Boolean = true,
    readingViewport: (() -> Rect?)? = null,
    content: @Composable () -> Unit,
) {
    val visibleRegistry = registry.takeIf { enabled && rememberConversationMotionEnabled() }
    CompositionLocalProvider(
        LocalMediaViewerThumbnails provides visibleRegistry,
        LocalMediaReadingViewport provides readingViewport,
        content = content,
    )
}

/** Records the image's existing draw commands, not a bitmap or another media pipeline. */
@Composable
internal fun Modifier.mediaViewerThumbnail(
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
    gridTile: Boolean = false,
): Modifier {
    val registry = LocalMediaViewerThumbnails.current ?: return this
    val id =
        remember(messageIdHex, attachmentIndex) {
            ConversationMediaViewerAttachmentId(messageIdHex, attachmentIndex)
        }
    val radius = with(LocalDensity.current) { ConversationMessageMetrics.MediaTileCornerRadius.toPx() }
    val canvas = LocalMediaThumbnailCanvas.current
    val readingViewport = LocalMediaReadingViewport.current
    val currentReadingViewport by androidx.compose.runtime.rememberUpdatedState(readingViewport)
    val coordinates = remember(registry, id, sourceEpoch) { arrayOfNulls<LayoutCoordinates>(1) }
    val layer = rememberGraphicsLayer()
    val thumbnail =
        remember(registry, id, sourceEpoch, layer, gridTile, radius, canvas) {
            MediaViewerThumbnailRegistry.Thumbnail(layer, sourceEpoch) {
                coordinates[0]?.takeIf { it.isAttached }?.let { measured ->
                    val full = measured.boundsInWindow(clipBounds = false)
                    val readViewport = currentReadingViewport
                    val viewport = readViewport?.invoke()
                    val visible =
                        measured.boundsInWindow() == full &&
                            (
                                readViewport == null ||
                                    viewport != null &&
                                    full.left >= viewport.left &&
                                    full.top >= viewport.top &&
                                    full.right <= viewport.right &&
                                    full.bottom <= viewport.bottom
                            )
                    val corners = mediaThumbnailCorners(full, gridTile, radius, canvas?.invoke())
                    if (visible && corners != null) Rect(measured.positionOnScreen(), full.size) to corners else null
                }
            }
        }
    DisposableEffect(registry, id, thumbnail) {
        registry.register(id, thumbnail)
        onDispose { registry.remove(id, thumbnail) }
    }
    return this
        .onGloballyPositioned { coordinates[0] = it }
        .graphicsLayer {}
        .drawWithContent {
            layer.record { this@drawWithContent.drawContent() }
            if (!thumbnail.ready) thumbnail.ready = true
            if (!registry.isTraveling(id)) drawLayer(layer)
        }
}

/** Keeps the real viewer, playback and controls mounted throughout; only a non-interactive visual travels. */
@Composable
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod") // Viewer inputs and one draw-layer transition.
internal fun MediaViewerMotion(
    registry: MediaViewerThumbnailRegistry?,
    opening: ConversationMediaViewerAttachmentId,
    selected: ConversationMediaViewerAttachmentId,
    closing: Boolean,
    allowMotion: Boolean = true,
    onClosed: () -> Unit,
    selectedSourceEpoch: ULong? = null,
    attachmentAspectRatio: Float? = null,
    fallbackCloseAllowed: Boolean = false,
    hasVideoSurface: Boolean = false,
    content: @Composable (Modifier) -> Unit,
) {
    val motionEnabled = rememberConversationMotionEnabled()
    val fallbackProgress = remember { Animatable(1f) }
    val knownAspect = attachmentAspectRatio?.takeIf { it.isFinite() && it > 0f }
    val enabled = motionEnabled && allowMotion && knownAspect != null
    val openingToken =
        remember(registry, opening) {
            // The animation monitor and draw/layer phases observe live geometry. Initial admission
            // must not subscribe the whole viewer composition to the timeline's layout publication.
            Snapshot.withoutReadObservation { registry?.resolve(opening)?.thumbnail?.token }
        }
    val initialAvailable = openingToken != null
    val awaitEntryFrame =
        rememberMediaViewerEntryFrame(
            enabled = enabled,
            sourceAvailable = initialAvailable,
            ownsExitMotion = closing && (enabled || (motionEnabled && fallbackCloseAllowed)),
        )
    val progress = remember { Animatable(if (enabled && initialAvailable) 0f else 1f) }
    var entrySettled by remember { mutableStateOf(!enabled || !initialAvailable) }
    var entryAdmitted by remember { mutableStateOf(!enabled || !initialAvailable) }
    val readThumbnail =
        remember(registry, opening, selected, closing, selectedSourceEpoch, openingToken) {
            { registry?.motionThumbnail(opening, selected, closing, selectedSourceEpoch, openingToken) }
        }
    val latestEnabled by rememberUpdatedState(enabled)
    val latestReadThumbnail by rememberUpdatedState(readThumbnail)
    val latestMotionEnabled by rememberUpdatedState(motionEnabled)
    val latestFallbackCloseAllowed by rememberUpdatedState(fallbackCloseAllowed)
    val latestClosed by rememberUpdatedState(onClosed)
    LaunchedEffect(closing, enabled, readThumbnail, awaitEntryFrame) {
        if (closing) return@LaunchedEffect
        if (fallbackProgress.value < 1f) fallbackProgress.snapTo(1f)
        if (!enabled || readThumbnail() == null) {
            entrySettled = true
            progress.snapTo(1f)
        } else if (!entrySettled) {
            animateMediaViewerMotion(
                progress,
                closing = false,
                sourceAvailable = { readThumbnail() != null },
                awaitEntryFrame = {
                    awaitEntryFrame()
                    entryAdmitted = true
                },
                onSettled = {
                    entryAdmitted = true
                    entrySettled = true
                },
            )
        }
    }
    LaunchedEffect(closing) {
        if (!closing) return@LaunchedEffect
        if (!latestEnabled || latestReadThumbnail() == null) {
            entrySettled = true
            closeWithoutTravel(fallbackProgress, latestMotionEnabled, latestFallbackCloseAllowed, latestClosed)
        } else {
            val sourceLost =
                animateMediaViewerMotion(
                    progress,
                    closing = true,
                    sourceAvailable = { latestEnabled && latestReadThumbnail() != null },
                    awaitEntryFrame = awaitEntryFrame,
                    onSettled = { entrySettled = true },
                )
            closeWithoutTravel(
                fallbackProgress,
                sourceLost && latestMotionEnabled,
                latestFallbackCloseAllowed,
                latestClosed,
            )
        }
    }
    val motionDraw = remember(hasVideoSurface) { MediaViewerMotionDraw(hasVideoSurface) }
    val travelProgress = remember(enabled, closing, progress) { { if (enabled || closing) progress.value else 1f } }
    val travelCandidateId = (if (closing) selected else opening).takeIf { enabled }
    val travelInFlight = remember(progress) { derivedStateOf { progress.value < 1f } }
    val isTravelActive =
        remember(enabled, closing, travelInFlight, readThumbnail) {
            {
                val active = enabled && (closing || entryAdmitted)
                active && travelInFlight.value && readThumbnail() != null
            }
        }
    DisposableEffect(registry, travelCandidateId, isTravelActive) {
        registry?.bindActiveTravel(travelCandidateId, isTravelActive)
        onDispose { registry?.clearActiveTravel(isTravelActive) }
    }
    val bodyModifier =
        remember(motionDraw, enabled, readThumbnail) {
            val hasSource = { readThumbnail() != null || motionDraw.hasRetainedCloseFrame }
            motionDraw.body(Modifier) { mediaViewerContentAlpha(enabled, progress.value, hasSource) }
        }
    Box(
        motionDraw.travel(
            Modifier.fillMaxSize().mediaViewerFallbackClose { fallbackProgress.value },
            knownAspect,
            readThumbnail,
            travelProgress,
            retainLastOnClose = { closing },
        ),
    ) {
        CompositionLocalProvider(
            LocalMediaViewerPressFeedback provides enabled,
            LocalMediaViewerTravelProgress provides travelProgress,
        ) {
            content(bodyModifier)
        }
    }
}

/**
 * Monitors source eligibility during window admission and travel, cancelling either before direct fallback.
 * Returns whether the source was lost; opening snaps to full size, while closing stays at its current progress
 * so fallback close can fade out cleanly without flashing back to fullscreen.
 */
internal suspend fun animateMediaViewerMotion(
    progress: Animatable<Float, androidx.compose.animation.core.AnimationVector1D>,
    closing: Boolean,
    sourceAvailable: () -> Boolean,
    awaitEntryFrame: suspend () -> Unit,
    onSettled: () -> Unit,
): Boolean {
    var sourceLost = false
    coroutineScope {
        val animation =
            launch {
                if (!closing) awaitEntryFrame()
                if (sourceAvailable()) {
                    val target = if (closing) 0f else 1f
                    val remaining = abs(target - progress.value).coerceIn(0f, 1f)
                    progress.animateTo(target, mediaViewerTravelTween(closing, remaining))
                } else {
                    sourceLost = true
                }
            }
        val monitor =
            launch {
                while (animation.isActive && sourceAvailable()) {
                    withFrameNanos { }
                }
                if (animation.isActive && !sourceAvailable()) {
                    sourceLost = true
                    animation.cancel()
                }
            }
        try {
            animation.join()
        } finally {
            monitor.cancel()
        }
    }
    if (sourceLost && !closing) progress.snapTo(1f)
    onSettled()
    return sourceLost
}

/** Fences each fresh lookup by the opening registration or the selected return page's source epoch. */
private fun MediaViewerThumbnailRegistry.motionThumbnail(
    opening: ConversationMediaViewerAttachmentId,
    selected: ConversationMediaViewerAttachmentId,
    closing: Boolean,
    selectedSourceEpoch: ULong?,
    openingToken: Any?,
): MediaViewerThumbnailRegistry.ResolvedThumbnail? =
    if (closing) {
        resolve(selected)?.takeIf { selectedSourceEpoch == null || it.thumbnail.sourceEpoch == selectedSourceEpoch }
    } else {
        resolve(opening)?.takeIf {
            it.thumbnail.token === openingToken &&
                (selectedSourceEpoch == null || it.thumbnail.sourceEpoch == selectedSourceEpoch)
        }
    }

/** SurfaceView fractional opacity is unavailable before Android14; keep that playback presentation direct. */
internal fun mediaViewerPlatformMotionAllowed(
    isVideo: Boolean,
    sdk: Int,
): Boolean = !isVideo || sdk >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/** Physical corners of the actual source tile, before it leaves the album's rounded surface. */
internal data class MediaThumbnailCorners(
    val topLeft: Float = 0f,
    val topRight: Float = 0f,
    val bottomRight: Float = 0f,
    val bottomLeft: Float = 0f,
)

/** Derives physical outer album corners from the bounds already measured for this source. */
private fun mediaThumbnailCorners(
    tile: Rect,
    grid: Boolean,
    radius: Float,
    canvas: LayoutCoordinates?,
): MediaThumbnailCorners? {
    if (!grid) return MediaThumbnailCorners(radius, radius, radius, radius)
    // The explicit masonry host owns the outer clip; nested rows/columns are not clip bounds.
    return canvas?.takeIf { it.isAttached }?.let { outerCanvas ->
        val outer = outerCanvas.boundsInWindow(clipBounds = false)
        val left = tile.left <= outer.left + CORNER_EDGE_TOLERANCE_PX
        val right = tile.right >= outer.right - CORNER_EDGE_TOLERANCE_PX
        val top = tile.top <= outer.top + CORNER_EDGE_TOLERANCE_PX
        val bottom = tile.bottom >= outer.bottom - CORNER_EDGE_TOLERANCE_PX
        MediaThumbnailCorners(
            if (left && top) radius else 0f,
            if (right && top) radius else 0f,
            if (right && bottom) radius else 0f,
            if (left && bottom) radius else 0f,
        )
    }
}

private const val CORNER_EDGE_TOLERANCE_PX = 0.5f
