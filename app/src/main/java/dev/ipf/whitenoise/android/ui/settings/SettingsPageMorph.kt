package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import dev.ipf.whitenoise.android.ui.common.AppMotionCloseEasing
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphCard
import dev.ipf.whitenoise.android.ui.common.visibleIn

/** One route clock owns continuous opaque chrome and the separately permitted content picture. */
@Suppress("TooManyFunctions")
internal class SettingsPageMorph {
    var pendingOrigin: Rect? = null
    var pendingEndpoint: SettingsRouteEndpoint? = null
    internal val destinations = mutableMapOf<Any, SettingsRouteEndpoint>()
    internal val rows = mutableMapOf<Any, MutableMap<Any, SettingsRouteEndpoint>>()
    internal val viewports = mutableMapOf<Any, Rect>()

    private val returnTargets = mutableMapOf<Any?, ReturnTarget>()
    internal val routeGroupKeys = mutableMapOf<Any?, MutableMap<Any, Int>>()
    internal var nextGroupKey = 1

    // Anchor-only routes retain their native identity independently from destination group identity.
    private val anchorGroupKeys = mutableMapOf<Any?, Int>()
    private var correspondenceKey: Int? = null
    private var targetAnchorKey: Int? = null
    internal var sourceContours: List<SettingsContour> = emptyList()
    internal var targetContours: List<SettingsContour>? = null
        private set
    private var correspondence: List<SettingsContourPair>? = null
    private var externalSource: SettingsContour? = null
    private var externalPairs: List<SettingsContourPair>? = null
    private var bodyMask = Path()
    private var bodyCoverage = Path()
    private var unoutlinedBodyMask = Path()
    private val headerMaskCache = SettingsPageHeaderMaskCache()
    private var bodyReports: NativeFrame? = null
    private var rebaseTime = 0f
    private var transitionHost = Rect.Zero
    internal var target: Any? = null
    private var outgoingTarget: Any? = null
    private var origin: Rect? = null

    /** The live outline of the control an anchor-only route, such as a chat, opens from. */
    internal var anchorContour: (() -> SettingsContour?)? = null
    private var closingOrigin: Rect? = null
    private var exitStart = 1f
    private var entryStart = 0f
    private var entryOnly = false
    internal var captureInputs: (() -> Any?)? by mutableStateOf(null)
    internal var restingCaptureInputs: Any? by mutableStateOf(NoRestingCaptureInputs, neverEqualPolicy())
    internal var childContours: (() -> List<SettingsContour>?)? = null
    internal var childBodyTop: (() -> Float)? = null

    /** The cards the mounted child route measured, which a top-level bubble may land on. */
    internal var childCards: (() -> List<SurfaceMorphCard>)? by mutableStateOf(null)
    private val bubbleCache = SettingsBubbleCardCache()

    internal fun bubbleCards(): List<SurfaceMorphCard> {
        val measuredCards = childCards?.invoke()
        return measuredCards?.takeIf { it.isNotEmpty() } ?: bubbleCache.cards(destinations.values)
    }

    internal val bodyTop: Float
        get() =
            childBodyTop?.invoke()
                ?: (viewports.values.minOfOrNull { it.top } ?: destinations.values.minOfOrNull { it.bounds.top } ?: 0f)

    private var nativeFrame: NativeFrame? = null
    internal val settledCapture = SettingsPageSettledCapture()
    internal var leaving: PresentedFrame? = null
    private var maskFrame: List<SettingsContour>? = null
    private var maskHost: Rect = Rect.Zero
    private var mask: Path = Path()
    private var leavingMask: Path? = null
    var opening = true
        private set
    val active: Boolean get() = origin != null
    val keptPictures: Int get() = if (leaving != null) 1 else 0
    internal val hasSettledPicture: Boolean get() = settledCapture.settled != null

    private fun invalidateNativeFrame() {
        nativeFrame = null
        settledCapture.bumpNativeFrameVersion()
    }

    fun reportDestination(
        token: Any,
        endpoint: SettingsRouteEndpoint,
    ) {
        if (destinations[token] == endpoint) return
        destinations[token] = endpoint
        bubbleCache.invalidate()
        invalidateNativeFrame()
    }

    fun removeDestination(token: Any) {
        val destination = destinations.remove(token)
        if (destination != null) bubbleCache.invalidate()
        val groupRows = rows.remove(token)
        if (destination != null || groupRows != null) invalidateNativeFrame()
    }

    fun reportRow(
        group: Any,
        token: Any,
        endpoint: SettingsRouteEndpoint,
    ) {
        val groupRows = rows.getOrPut(group) { mutableMapOf() }
        if (groupRows[token] == endpoint) return
        groupRows[token] = endpoint
        invalidateNativeFrame()
    }

    fun removeRow(
        group: Any,
        token: Any,
    ) {
        if (rows[group]?.remove(token) != null) invalidateNativeFrame()
    }

    fun reportViewport(
        token: Any,
        bounds: Rect,
    ) {
        if (viewports[token] == bounds) return
        viewports[token] = bounds
        invalidateNativeFrame()
    }

    fun removeViewport(token: Any) {
        if (viewports.remove(token) != null) invalidateNativeFrame()
    }

    // Null native layouts cancel; absent and empty destination frames have separate admission gates.
    @Suppress("ReturnCount")
    fun admitDestination(): Boolean {
        if (!active) return false
        val native = nativeContours(transitionHost)
        if (native == null) {
            cancel()
            return false
        }
        targetContours = closingTarget(native)
        updateCorrespondence()
        return true
    }

    /** Closing to a route without groups folds into the outline it opened from, when that is on screen. */
    private fun closingTarget(native: List<SettingsContour>?): List<SettingsContour>? =
        if (opening || native?.isEmpty() != true) {
            native
        } else {
            val key = targetAnchorKey ?: correspondenceKey ?: 0
            val anchor = anchorContour?.invoke()?.takeIf { it.bounds.validIn(transitionHost) }
            val measured = closingOrigin?.takeIf { it.validIn(transitionHost) }
            val contour =
                anchor?.copy(key = key, viewport = transitionHost)
                    ?: measured?.let { settingsOriginContour(it, transitionHost, key) }
            contour?.let(::listOf) ?: native
        }

    /** The activating control's bounds for [next], as [begin] will resolve it; null without a measured click. */
    internal fun pendingOriginFor(next: Any?): Rect? =
        if (pendingEndpoint != null) pendingEndpoint?.takeIf { it.destination == next }?.bounds else pendingOrigin

    internal fun outgoingPresence(time: Float): Float {
        val hasOutgoingFrame = active && !entryOnly && exitStart > 0f
        return if (hasOutgoingFrame && geometryFraction(time) < CONTENT_HANDOFF_FRACTION) 1f else 0f
    }

    internal fun incomingPresence(time: Float): Float {
        if (!active || entryOnly || entryStart > 0f) return 1f
        return if (geometryFraction(time) >= CONTENT_HANDOFF_FRACTION) 1f else 0f
    }

    /** Returns whether the incoming page body is currently drawn with non-zero alpha. */
    internal fun incomingBodyVisible(time: Float): Boolean =
        !active ||
            time >= 1f ||
            entryOnly ||
            entryStart > 0f ||
            (leaving == null && targetContours?.isEmpty() == true) ||
            (incomingPresence(time) > 0f && settingsPageHandoffAlpha(opening, time, true) > 0f)

    private fun geometryFraction(time: Float): Float {
        val easing = if (opening) AppMotionOpenEasing else AppMotionCloseEasing
        return easing.transform(time.coerceIn(0f, 1f))
    }

    private fun updateCorrespondence() {
        correspondence =
            targetContours?.let {
                matchSettingsContours(
                    sourceContours,
                    it,
                    correspondenceKey,
                    if (opening) target else null,
                    origin?.center ?: transitionHost.center,
                    transitionHost,
                    targetAnchorKey,
                )
            }
        if (opening) {
            val saved = returnTargets[target]
            val child = correspondence?.firstOrNull { it.source.key == correspondenceKey }?.target?.key
            if (saved != null && child != null) returnTargets[target] = saved.copy(childGroupKey = child)
        }
    }

    /** Freeze exactly what was drawn before replacement; native target movement rebases this same clock. */
    internal fun renderedContours(time: Float): List<SettingsContour> {
        val end = targetContours ?: return sourceContours
        val easing = if (opening) AppMotionOpenEasing else AppMotionCloseEasing
        val eased = easing.transform(time.coerceIn(0f, 1f))
        val easedRebase = easing.transform(rebaseTime)
        val fraction = if (easedRebase >= 1f) 1f else ((eased - easedRebase) / (1f - easedRebase)).coerceIn(0f, 1f)
        val paintFraction = if (rebaseTime >= 1f) 1f else ((time - rebaseTime) / (1f - rebaseTime)).coerceIn(0f, 1f)
        return interpolateSettingsContours(
            sourceContours,
            end,
            fraction,
            origin?.center ?: transitionHost.center,
            transitionHost,
            correspondenceKey,
            paintFraction,
            correspondence,
        )
    }

    /** Starts a route change from the presented frame; changed capture inputs drop it for native geometry. */
    @Suppress("LongParameterList", "CyclomaticComplexMethod", "LongMethod")
    fun begin(
        next: Any?,
        forward: Boolean,
        animate: Boolean,
        host: Rect,
        currentTime: Float = 1f,
    ): Boolean {
        val changedHost = transitionHost != Rect.Zero && transitionHost != host
        if (changedHost || !animate) returnTargets.clear()
        if (changedHost || isStalePicture(peekCaptureInputs(), host)) clearPictures()
        val oldExit = outgoingPresence(currentTime)
        val oldEntry = incomingPresence(currentTime)
        val interrupted = active && currentTime < 1f && host == transitionHost
        // A cached picture and its geometry always come from the same presented draw, or neither is replayed.
        val frame = settledCapture.settled?.takeIf { it.host == host }
        val current = if (interrupted) renderedContours(currentTime) else frame?.contours ?: nativeContours(host)
        val returnsToVisibleParent = interrupted && oldExit > 0f && next == outgoingTarget
        val retainsOutgoing = interrupted && oldExit > 0f && !returnsToVisibleParent
        // Active incoming pixels are never recorded. Without a coherent outgoing body, reveal
        // the live destination immediately instead of restarting an empty-body phase. The outline
        // still freezes its presented geometry and completes the replacement route's own clock.
        val revealInterruptedBody =
            interrupted &&
                oldEntry > 0f &&
                frame == null &&
                !returnsToVisibleParent &&
                !(retainsOutgoing && leaving != null)
        val selected =
            if (pendingEndpoint != null) {
                pendingEndpoint?.takeIf { it.destination == next }?.bounds
            } else {
                pendingOrigin
            }
        val visibleSelection = pendingEndpoint?.takeIf { it.destination == next }?.visibleBounds ?: selected
        val returnTarget = returnTargets[target]
        val returnPoint = returnTarget?.point
        closingOrigin = returnTarget?.unoutlinedOrigin.takeUnless { forward }
        // Resolve the activating row against native groups before freezing or clearing their reports.
        val activatedGroup =
            selected?.let { bounds ->
                (frame?.contours ?: nativeContours(host))
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { it[nearestSettingsContour(it, bounds.center)].key }
            }
        correspondenceKey =
            if (forward) {
                activatedGroup?.let { key ->
                    if (interrupted) correspondence?.firstOrNull { it.target.key == key }?.key ?: key else key
                } ?: correspondenceKey
            } else {
                returnTarget?.childGroupKey?.takeIf { key -> current.orEmpty().any { it.key == key } }
                    ?: returnTarget?.groupKey ?: correspondenceKey
            }
        targetAnchorKey = if (forward) null else returnTarget?.groupKey
        val eligible =
            animate &&
                !changedHost &&
                !host.isEmpty &&
                current != null &&
                (visibleSelection?.visibleIn(host) == true || (!forward && returnPoint != null) || interrupted)
        // An anchor-only route contributes its one real outline; it pairs with one destination group.
        val anchorSource =
            anchorContour
                ?.takeIf { forward && eligible && current?.isEmpty() == true }
                ?.invoke()
                ?.takeIf { it.bounds.validIn(host) }
                ?.copy(key = anchorGroupKeys.getOrPut(next) { nextGroupKey++ }, viewport = host)
        // Without an outline to leave from, the measured origin itself is the one source contour,
        // so a single group grows out of it instead of every group growing from a point.
        val outlineLessOrigin = anchorSource == null && forward && eligible && current?.isEmpty() == true
        val originSource =
            selected
                ?.takeIf { outlineLessOrigin && visibleSelection?.visibleIn(host) == true }
                ?.let { settingsOriginContour(it, host, anchorGroupKeys.getOrPut(next) { nextGroupKey++ }) }
        val emptySource = anchorSource ?: originSource
        if (emptySource != null) correspondenceKey = emptySource.key
        if (forward) {
            if (eligible &&
                selected != null &&
                visibleSelection?.visibleIn(host) == true
            ) {
                returnTargets[next] =
                    ReturnTarget(selected.center, correspondenceKey, unoutlinedOrigin = originSource?.bounds)
            } else {
                returnTargets.remove(next)
            }
        } else {
            returnTargets.remove(target)
        }
        if (!retainsOutgoing) {
            // Bind the cached mask to this frozen picture; raster construction belongs to draw.
            leavingMask = null
            leaving = frame
            outgoingTarget = target
        }
        sourceContours = emptySource?.let(::listOf) ?: current.orEmpty()
        targetContours = null
        correspondence = null
        rebaseTime = 0f
        settledCapture.reset()
        exitStart =
            if (retainsOutgoing) {
                oldExit
            } else if (interrupted) {
                oldEntry
            } else {
                1f
            }
        entryStart =
            if (revealInterruptedBody) {
                1f
            } else if (returnsToVisibleParent) {
                oldExit
            } else {
                0f
            }
        entryOnly = returnsToVisibleParent || (leaving == null && current.isNullOrEmpty())
        if (returnsToVisibleParent) leaving = null
        val anchor = selected ?: returnPoint?.let { Rect(it, it) } ?: host
        origin = anchor.takeIf { eligible }
        transitionHost = host
        target = next
        opening = forward
        destinations.clear()
        bubbleCache.invalidate()
        rows.clear()
        nativeFrame = null
        pendingOrigin = null
        pendingEndpoint = null
        if (!active) finish()
        return active
    }

    /** A parent records the same contours the child currently paints, including an interrupted frame. */
    internal fun presentedContours(
        host: Rect,
        time: Float,
    ): List<SettingsContour>? =
        if (active && host == transitionHost && time < 1f) {
            renderedContours(time)
        } else {
            nativeContours(host)
        }

    /** Full native bounds are retained; the separate containing viewport clips offscreen edges. */
    private fun nativeContours(host: Rect) = childContours?.let { it() } ?: ownNativeContours(host)

    private fun ownNativeContours(host: Rect): List<SettingsContour>? {
        nativeFrame?.takeIf { it.host == host }?.let { return it.contours }
        return buildNativeContours(host).also { nativeFrame = NativeFrame(host, it) }
    }

    fun finish() {
        nativeFrame = null
        origin = null
        leaving = null
        sourceContours = emptyList()
        targetContours = null
        correspondence = null
        leavingMask = null
    }

    fun cancel() {
        finish()
        clearPictures()
        returnTargets.clear()
        routeGroupKeys.clear()
        anchorGroupKeys.clear()
        correspondenceKey = null
    }

    fun clearPictures() {
        settledCapture.reset()
        leaving = null
        leavingMask = null
    }

    fun bounds(
        host: Rect,
        time: Float,
    ): Rect? {
        if (!time.isFinite() || (transitionHost != Rect.Zero && host != transitionHost)) {
            finish()
            clearPictures()
            returnTargets.clear()
            transitionHost = Rect.Zero
        }
        return host.takeIf { active }
    }

    /** Draws one frame; capture inputs are read unobserved, so a settled frame records only once they rest. */
    @Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
    fun ContentDrawScope.draw(
        host: Rect,
        time: Float,
        recording: Boolean,
        backplate: Color,
        captureContent: Boolean = true,
    ) {
        if (!recording) clearPictures()
        if (!captureContent) settledCapture.reset()
        val isSettled = bounds(host, time) == null || time >= 1f
        val inputs = if (recording && captureContent) peekCaptureInputs() else null
        if (settledCapture.settled != null && settledCapture.settled?.inputs != inputs) settledCapture.reset()
        if (isSettled) {
            val canCapture = recording && captureContent && capturesAtRest(inputs)
            val native = if (canCapture) nativeContours(host) else null
            when {
                canCapture && native != null -> {
                    leaving = null
                    drawSettledPageFrame(this@SettingsPageMorph, native, host, canCapture, inputs)
                }
                canCapture -> drawCancelledUnrecordedPage(this@SettingsPageMorph)
                else -> drawUnrecordedSettledPage(this@SettingsPageMorph)
            }
            return
        }
        val native = nativeContours(host) ?: return drawCancelledUnrecordedPage(this@SettingsPageMorph)
        updateNativeFrame(native, host, time)
        drawRect(backplate)
        val contours = renderedContours(time)
        val borderlessEntry = native.isEmpty() && leaving == null
        val showNativeBody = incomingPresence(time) > 0f || borderlessEntry
        val showUnoutlinedBody = unoutlinedBodyIsVisible(time, borderlessEntry)
        val showOutgoing = leaving != null && outgoingPresence(time) > 0f
        val interiors =
            when {
                !showNativeBody && !showOutgoing -> bodyMask
                contours.isEmpty() -> leaving?.body ?: bodyMask
                else -> movingBodyMask(contours, host)
            }
        contours.forEach { drawContourFill(it, host) }
        val header = headerMaskCache.forSize(size, bodyCoverage)
        val unoutlined = unoutlinedBodyMask.takeIf { showUnoutlinedBody }
        val b = Rect(Offset.Zero, size)
        val live = b.nativeLiveBodyMask(bodyCoverage, bodyMask, interiors, unoutlined, showNativeBody, header)
        val directBody = !showNativeBody || borderlessEntry || entryOnly || entryStart > 0f
        val bodyAlpha = if (directBody) 1f else settingsPageHandoffAlpha(opening, time, true)
        val uniformBackplate = uniformOpaqueBackplate(backplate, contours)
        val outgoingFirst = canDrawOutgoingBeforeLiveBody(showOutgoing, showNativeBody, showUnoutlinedBody)
        if (outgoingFirst) clipPath(interiors) { this@draw.drawOutgoingInk(host, time, uniformBackplate) }
        drawNativeLiveBody(live, mask, bodyAlpha, uniformBackplate) { header }
        if (showOutgoing && !outgoingFirst) {
            clipPath(interiors) { this@draw.drawOutgoingInk(host, time, Color.Unspecified) }
        }
        contours.forEach { drawContinuousContour(it, host) }
    }

    /** Returns whether unoutlined body content is painted at [time] for the current entry path. */
    internal fun unoutlinedBodyIsVisible(
        time: Float,
        borderlessEntry: Boolean,
    ): Boolean = entryStart > 0f || geometryFraction(time) >= CONTENT_HANDOFF_FRACTION || borderlessEntry

    /** Cross-window presentation uses the same native contour batch and exclusive stroke mask. */
    fun ContentDrawScope.drawExternal(
        source: SettingsContour,
        host: Rect,
        presence: Float,
        backplate: Color,
    ) {
        val native = nativeContours(host)
        if (presence >= 1f || native == null) {
            drawContent()
            return
        }
        if (native.isEmpty()) {
            // Avoid flashing settled content at presence == 0 before contours report.
            if (presence == 0f && destinations.isEmpty() && viewports.isEmpty()) {
                drawRect(backplate)
            } else {
                drawContent()
            }
            return
        }
        drawRect(backplate)
        if (maskFrame != native || maskHost != host || externalSource != source) {
            maskFrame = native
            maskHost = host
            mask = nativeChromeMask(native, host)
            bodyMask = nativeBodyMask(native, host)
            bodyCoverage = measuredBodyCoverage(native, host)
            unoutlinedBodyMask = Path().apply { op(bodyCoverage, bodyMask, PathOperation.Difference) }
            headerMaskCache.invalidate()
            externalSource = source
            externalPairs =
                matchSettingsContours(
                    listOf(source),
                    native,
                    source.key,
                    source.destination,
                    source.bounds.center,
                    host,
                )
        }
        val contours =
            interpolateSettingsContours(
                listOf(source),
                native,
                presence,
                source.bounds.center,
                host,
                source.key,
                correspondence = externalPairs,
            )
        contours.forEach { drawContourFill(it, host) }
        val interiors = movingBodyMask(contours, host)
        val uniform = uniformOpaqueBackplate(backplate, contours)
        val header = headerMaskCache.forSize(size, bodyCoverage)
        drawExternalLiveBody(bodyCoverage, bodyMask, interiors, unoutlinedBodyMask, mask, presence, uniform, header)
        contours.forEach { drawContinuousContour(it, host) }
    }

    /** Frozen ink stays at native coordinates and leaves only through the moving interior clip. */
    private fun ContentDrawScope.drawOutgoingInk(
        host: Rect,
        time: Float,
        opaqueBackplate: Color,
    ) {
        val frame = leaving ?: return
        if (outgoingPresence(time) <= 0f) return
        val alpha = settingsPageHandoffAlpha(opening, time, false)
        val chrome = leavingMask ?: nativeChromeMask(frame.contours, host).also { leavingMask = it }
        val clipTop = (maxOf(frame.bodyTop, bodyTop) - host.top).coerceAtLeast(0f)
        drawFrozenSettingsBody(frame, chrome, alpha, clipTop, opaqueBackplate)
    }

    /** Commit one measured native batch to this owner before painting its body and chrome. */
    private fun updateNativeFrame(
        native: List<SettingsContour>?,
        host: Rect,
        time: Float,
    ) {
        val end = closingTarget(native)
        if (targetContours != null && targetContours != end) {
            // All layout callbacks precede drawing; one coherent measured batch updates the target.
            sourceContours = renderedContours(time)
            nativeFrame = null
            rebaseTime = time.coerceIn(0f, 1f)
            targetContours = end
            updateCorrespondence()
        }
        // Native masks change only with measured batches; body ink stays at native coordinates.
        // Headers and ink outside measured body viewports remain live throughout.
        val chrome = if (!opening && native?.isEmpty() == true) end else native
        if (maskFrame != chrome || maskHost != host || bodyReports !== nativeFrame) {
            bodyReports = nativeFrame
            maskHost = host
            maskFrame = chrome
            mask = nativeChromeMask(chrome.orEmpty(), host)
            bodyMask = nativeBodyMask(native.orEmpty(), host)
            bodyCoverage = measuredBodyCoverage(native.orEmpty(), host)
            unoutlinedBodyMask = Path().apply { op(bodyCoverage, bodyMask, PathOperation.Difference) }
            headerMaskCache.invalidate()
            externalSource = null
        }
    }
}
