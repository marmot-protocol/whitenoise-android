package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/*
 * The settled page frame is recorded only once its viewport inputs (scroll offsets, collapsing top bar) have
 * come to rest. The draw reads those inputs without observing them, so a scroll never invalidates the host draw
 * — a host-side collector watches them instead and asks for one redraw, and one recording, after they hold still.
 */

/**
 * [SettingsPageMorph.restingCaptureInputs] before any inputs were seen at rest, so nothing that depends on capture
 * inputs records. Every later publish redraws the host once, even with equal inputs, so it can record that frame.
 */
internal val NoRestingCaptureInputs = Any()

/** The page's current capture inputs, read without subscribing the caller's draw to every scroll delta. */
internal fun SettingsPageMorph.peekCaptureInputs(): Any? = Snapshot.withoutReadObservation { captureInputs?.invoke() }

/**
 * Whether a frame drawn with [inputs] may be recorded: always for a page without capture inputs, otherwise only
 * once [inputs] equal the inputs last published at rest. Observes only the published value, which changes once
 * per settle rather than once per scroll frame.
 */
internal fun SettingsPageMorph.capturesAtRest(inputs: Any?) = captureInputs == null || restingCaptureInputs == inputs

/** True once the mounted destination or its active child has already reported outlined contours. */
internal val SettingsPageMorph.hasDestinationContours: Boolean
    get() = destinations.isNotEmpty() || childContours?.invoke()?.isNotEmpty() == true

/**
 * Returns true only when [current] is missing or stale relative to [contours], [currentBodyTop], [host], or
 * [inputs], preventing AMOLED screens at rest from double-drawing and allocating masks on every frame.
 */
internal fun needsSettledCapture(
    current: PresentedFrame?,
    contours: List<SettingsContour>,
    currentBodyTop: Float,
    host: Rect,
    inputs: Any?,
): Boolean {
    if (current == null) return true
    return current.host != host ||
        current.bodyTop != currentBodyTop ||
        current.contours != contours ||
        current.inputs != inputs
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

/** Runs [publishRestingCaptureInputs] for [morph]'s page while this host is attached. */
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

/** Collects the page's capture inputs on the host's frame clock for as long as the host is attached. */
private class SettingsPageCaptureAtRestNode(
    var morph: SettingsCardMorph,
) : Modifier.Node() {
    private var job: Job? = null

    /** Starts collecting when the host joins the composition. */
    override fun onAttach() = restart()

    /** Replaces any running collection with one for the current [morph]. */
    fun restart() {
        job?.cancel()
        val page = morph.page ?: return
        val owner = morph
        val capturing = { (owner.captureContent || owner.recordRouteSnapshot) && owner.recording }
        if (isAttached) job = coroutineScope.launch { page.publishRestingCaptureInputs(capturing) }
    }
}
