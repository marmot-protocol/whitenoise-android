package dev.ipf.whitenoise.android.ui.settings

import android.graphics.Picture
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/*
 * The settled page frame is recorded only once its viewport inputs (scroll offsets, collapsing top bar) have
 * come to rest, and only when size, layout geometry, or committed snapshot state has changed since the last
 * capture. The draw reads viewport inputs without observing them, so a scroll never invalidates the host draw —
 * a host-side collector watches them instead and asks for one redraw, and one recording, after they hold still.
 */

/**
 * [SettingsPageMorph.restingCaptureInputs] before any inputs were seen at rest, so nothing that depends on capture
 * inputs records. Every later publish redraws the host once, even with equal inputs, so it can record that frame.
 */
internal val NoRestingCaptureInputs = Any()

/** Holds the settled AMOLED picture and staleness counters for one page morph. */
internal class SettingsPageSettledCapture {
    var settled: PresentedFrame? = null
    var nativeFrameVersion: Int = 0
        private set
    private val snapshotGenerationCounter = AtomicLong(0L)
    val snapshotGeneration: Long get() = snapshotGenerationCounter.get()

    @Volatile
    private var drawDirty: Boolean = false

    /** Increments the layout geometry version when destinations, rows, or viewports change. */
    fun bumpNativeFrameVersion() {
        nativeFrameVersion++
    }

    /** Increments the committed Compose snapshot generation observed while AMOLED capture is active. */
    fun bumpSnapshotGeneration() {
        snapshotGenerationCounter.incrementAndGet()
    }

    /** Records a committed Compose snapshot and marks the cached picture draw-dirty if any draw read changed. */
    fun onSnapshotApplied(changed: Set<Any>) {
        val reads = settled?.drawReads
        if (!reads.isNullOrEmpty() && changed.any { it in reads }) drawDirty = true
        snapshotGenerationCounter.incrementAndGet()
    }

    /** Stores [frame] as the current settled capture and clears draw-dirty tracking. */
    fun markRecorded(frame: PresentedFrame) {
        drawDirty = false
        settled = frame
    }

    /** Returns whether committed snapshot state makes [frame] uncertain or stale for an outgoing navigation replay. */
    fun isSnapshotStaleForNavigation(frame: PresentedFrame): Boolean {
        val advancedBeyondNav = snapshotGeneration > frame.snapshotGeneration + 1L
        return drawDirty || advancedBeyondNav
    }

    /** Clears any retained settled picture. */
    fun reset() {
        drawDirty = false
        settled = null
    }

    /** Returns whether the cached picture must be refreshed for the current size, geometry, and snapshot state. */
    @Suppress("LongParameterList")
    fun needsCapture(
        width: Int,
        height: Int,
        host: Rect,
        inputs: Any?,
        bodyTop: Float,
        contours: List<SettingsContour>,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        val current = settled ?: return true
        return current.width != width ||
            current.height != height ||
            current.host != host ||
            current.inputs != inputs ||
            current.bodyTop != bodyTop ||
            current.nativeFrameVersion != nativeFrameVersion ||
            current.snapshotGeneration != snapshotGeneration ||
            (current.contours !== contours && current.contours != contours)
    }
}

/** The page's current capture inputs, read without subscribing the caller's draw to every scroll delta. */
internal fun SettingsPageMorph.peekCaptureInputs(): Any? = Snapshot.withoutReadObservation { captureInputs?.invoke() }

/**
 * Whether a frame drawn with [inputs] may be recorded: always for a page without capture inputs, otherwise only
 * once [inputs] equal the inputs last published at rest. Observes only the published value, which changes once
 * per settle rather than once per scroll frame.
 */
internal fun SettingsPageMorph.capturesAtRest(inputs: Any?) = captureInputs == null || restingCaptureInputs == inputs

/** Returns whether any retained picture is stale for [inputs], [host], layout geometry, or content freshness. */
internal fun SettingsPageMorph.isStalePicture(
    inputs: Any?,
    host: Rect = Rect.Zero,
): Boolean {
    val retained = settledCapture.settled ?: leaving ?: return false
    val settled = settledCapture.settled
    val settledStale =
        retained === settled &&
            (
                settled.bodyTop != bodyTop ||
                    settled.nativeFrameVersion != settledCapture.nativeFrameVersion ||
                    settledCapture.isSnapshotStaleForNavigation(settled)
            )
    return retained.inputs != inputs || (host != Rect.Zero && retained.host != host) || settledStale
}

/** Draws a settled frame without recording and drops any outgoing frame reference. */
internal fun ContentDrawScope.drawUnrecordedSettledPage(page: SettingsPageMorph) {
    page.leaving = null
    drawContent()
}

/** Cancels active morph state, clears cached pictures, and draws the live page directly. */
internal fun ContentDrawScope.drawCancelledUnrecordedPage(page: SettingsPageMorph) {
    page.finish()
    page.clearPictures()
    drawUnrecordedSettledPage(page)
}

/**
 * Draws a settled AMOLED page once when the cached [PresentedFrame] is still fresh, and records a
 * refreshed [Picture] only when size, geometry, inputs, or committed snapshot state changed.
 */
internal fun ContentDrawScope.drawSettledPageFrame(
    page: SettingsPageMorph,
    native: List<SettingsContour>?,
    host: Rect,
    capture: Boolean,
    inputs: Any?,
) {
    if (!capture) {
        drawContent()
        return
    }
    val state = page.settledCapture
    val width = ceil(size.width).toInt()
    val height = ceil(size.height).toInt()
    val contours = native.orEmpty()
    if (!state.needsCapture(width, height, host, inputs, page.bodyTop, contours)) {
        drawContent()
        return
    }
    val picture = state.settled?.picture ?: Picture()
    val generation = state.snapshotGeneration
    val frameVersion = state.nativeFrameVersion
    val drawReads = HashSet<Any>()
    Snapshot.observe(readObserver = { drawReads.add(it) }) {
        drawAndRecord(picture)
    }
    state.markRecorded(
        PresentedFrame(
            picture = picture,
            contours = contours,
            body = page.activeNativeBody(contours, host),
            bodyTop = page.bodyTop,
            host = host,
            inputs = inputs,
            width = width,
            height = height,
            nativeFrameVersion = frameVersion,
            snapshotGeneration = generation,
            drawReads = drawReads,
        ),
    )
}

/**
 * Publishes the capture inputs to [SettingsPageMorph.restingCaptureInputs] each time they hold still for one
 * frame, while [capturing] allows a recording. A value that changed again by then is left for its own settle, and
 * a page without capture inputs, or one that may not record, does no work at all.
 */
internal suspend fun SettingsPageMorph.publishRestingCaptureInputs(capturing: () -> Boolean) {
    snapshotFlow {
        val read = captureInputs
        if (read != null && capturing()) read() else NoRestingCaptureInputs
    }.collectLatest { inputs ->
        if (inputs === NoRestingCaptureInputs) return@collectLatest
        withFrameNanos { }
        if (capturing() && captureInputs?.invoke() == inputs) restingCaptureInputs = inputs
    }
}

/** Runs [publishRestingCaptureInputs] and snapshot staleness observation for [morph]'s page while attached. */
internal fun Modifier.settingsPageCaptureAtRest(morph: SettingsCardMorph): Modifier =
    if (morph.page == null) this else this then SettingsPageCaptureAtRestElement(morph)

/** Element for [settingsPageCaptureAtRest], keyed by the morph it publishes for. */
private data class SettingsPageCaptureAtRestElement(
    val morph: SettingsCardMorph,
) : ModifierNodeElement<SettingsPageCaptureAtRestNode>() {
    /** Creates the node that collects [morph]'s capture inputs. */
    override fun create() = SettingsPageCaptureAtRestNode(morph)

    /** Restarts collection when the host is handed a different morph. */
    override fun update(node: SettingsPageCaptureAtRestNode) {
        if (node.morph === morph) return
        node.morph = morph
        node.restart()
    }

    /** Names the modifier for layout inspection. */
    override fun InspectorInfo.inspectableProperties() {
        name = "settingsPageCaptureAtRest"
    }
}

/** Collects capture inputs and tracks committed snapshots only while AMOLED capture is active. */
private class SettingsPageCaptureAtRestNode(
    var morph: SettingsCardMorph,
) : Modifier.Node() {
    private var restingJob: Job? = null
    private var observerJob: Job? = null
    private var attachedPage: SettingsPageMorph? = null

    /** Starts collecting when the host joins the composition. */
    override fun onAttach() = restart()

    /** Releases observers and coroutines when the host leaves composition. */
    override fun onDetach() = clearActiveWork()

    /** Replaces any running collection with one for the current [morph]. */
    fun restart() {
        clearActiveWork()
        val page = morph.page ?: return
        if (!isAttached) return
        val owner = morph
        val capturingInputs = { (owner.captureContent || owner.recordRouteSnapshot) && owner.recording }
        val capturingPage = { owner.captureContent && owner.recording }
        attachedPage = page
        restingJob = coroutineScope.launch { page.publishRestingCaptureInputs(capturingInputs) }
        observerJob =
            coroutineScope.launch {
                snapshotFlow(capturingPage).distinctUntilChanged().collectLatest { active ->
                    if (!active) return@collectLatest
                    val handle =
                        Snapshot.registerApplyObserver { changed, _ ->
                            page.settledCapture.onSnapshotApplied(changed)
                        }
                    page.settledCapture.bumpSnapshotGeneration()
                    try {
                        awaitCancellation()
                    } finally {
                        handle.dispose()
                    }
                }
            }
    }

    /** Cancels active jobs when the host detaches or switches morph instances. */
    private fun clearActiveWork() {
        restingJob?.cancel()
        restingJob = null
        observerJob?.cancel()
        observerJob = null
        attachedPage = null
    }
}
