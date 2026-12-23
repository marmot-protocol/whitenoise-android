package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult

/**
 * Optional capability of a highlight resolver or a layout reporter that knows which leaves the spoken sentence
 * touches. One without it is treated as touching every leaf.
 */
internal interface TtsActiveLeaves {
    /** Every leaf with a part of the active sentence, and the path of every container around it. */
    val activeLeafIds: Set<String>

    /** True when the active sentence is inside one of [pathPrefixes], such as a collapsed `<details>` body. */
    fun hasActiveLeafUnder(pathPrefixes: List<String>): Boolean = pathPrefixes.any(activeLeafIds::contains)
}

/** Whether the active sentence can touch [leafId], which holds for any leaf when the receiver doesn't know. */
private fun Any.concernsLeaf(leafId: String): Boolean {
    val active = this as? TtsActiveLeaves ?: return true
    return leafId in active.activeLeafIds
}

/**
 * The document's current highlight resolver, which is replaced on every spoken word, handed only to the leaves it
 * concerns. A long document mounts hundreds of leaves, so even asking each one whether its highlight changed takes
 * longer than a frame (#5955). Used while composing, so leaves below see the resolver of the same composition.
 */
internal class TtsLeafHighlights {
    private var shown by mutableStateOf<TtsLeafHighlightResolver?>(null)
    private val leaves = HashMap<String, MutableState<TtsLeafHighlightResolver?>>()

    /** Replaces the current resolver and updates the leaves the previous one or [next] concerns. */
    fun show(next: TtsLeafHighlightResolver?) {
        val previous = Snapshot.withoutReadObservation { shown }
        if (previous === next) return
        shown = next
        val changed = listOfNotNull(previous, next)
        val known = changed.mapNotNull { (it as? TtsActiveLeaves)?.activeLeafIds }
        val leafIds = if (known.size == changed.size) known.flatten().toSet() else leaves.keys
        leafIds.forEach { leafId -> leaves[leafId]?.value = next?.takeIf { it.concernsLeaf(leafId) } }
    }

    /** The resolver while it concerns [leafId], else null. */
    fun resolverFor(leafId: String): State<TtsLeafHighlightResolver?> =
        leaves.getOrPut(leafId) {
            mutableStateOf(Snapshot.withoutReadObservation { shown }?.takeIf { it.concernsLeaf(leafId) })
        }
}

/** The document's [TtsLeafHighlights], which leaves read through [rememberTtsLeafHighlight]. */
internal val LocalTtsLeafHighlights = staticCompositionLocalOf { TtsLeafHighlights() }

/** One document's [TtsLeafHighlights], showing [resolver]. */
@Composable
internal fun rememberTtsLeafHighlights(resolver: TtsLeafHighlightResolver?): TtsLeafHighlights {
    val highlights = remember { TtsLeafHighlights() }
    highlights.show(resolver)
    return highlights
}

/** This leaf's own highlight. Only a leaf that gains, loses or moves its highlight recomposes for a spoken word. */
@Composable
internal fun rememberTtsLeafHighlight(
    leafId: String,
    text: String,
): TtsLeafHighlight? {
    val highlights = LocalTtsLeafHighlights.current
    val highlight by remember(highlights, leafId, text) {
        val resolver = highlights.resolverFor(leafId)
        derivedStateOf { resolver.value?.invoke(leafId, text) }
    }
    return highlight
}

/** True while the spoken sentence is inside a leaf under one of [pathPrefixes]. */
@Composable
internal fun rememberTtsActiveUnder(pathPrefixes: List<String>): Boolean {
    val highlights = LocalTtsLeafHighlights.current
    val active by remember(highlights, pathPrefixes) {
        val resolvers = pathPrefixes.map(highlights::resolverFor)
        derivedStateOf { resolvers.any { it.value is TtsActiveLeaves } }
    }
    return active
}

/**
 * Gives a document's leaves one reporter that outlives the spoken sentence. [current] is replaced on every sentence,
 * and passing it down directly would recompose every leaf only to report the same layout again. Null while nothing
 * needs sentence geometry, so leaves skip their position callbacks.
 */
@Composable
internal fun rememberTtsSentenceLayoutRelay(current: TtsSentenceLayoutReporter?): TtsSentenceLayoutReporter? {
    val relay = remember { TtsSentenceLayoutRelay() }
    SideEffect { relay.retarget(current) }
    return relay.takeIf { current != null }
}

/**
 * Remembers what each mounted leaf last reported and repeats it to the reporter of the next sentence. A reporter that
 * knows its [TtsActiveLeaves] hears only from those, because every leaf reports again on each frame of a scroll.
 */
internal class TtsSentenceLayoutRelay : TtsSentenceLayoutReporter {
    private class LeafReport(
        val text: String,
        val layout: TextLayoutResult,
        val coordinates: LayoutCoordinates,
    )

    private val leaves = LinkedHashMap<String, LeafReport>()
    private var target: TtsSentenceLayoutReporter? = null

    /** Clears the previous reporter's leaves, then hands [next] the mounted leaves it concerns. */
    fun retarget(next: TtsSentenceLayoutReporter?) {
        val previous = target
        if (previous == next) return
        target = next
        leavesOf(previous).forEach { (leafId, leaf) -> previous?.invoke(leafId, leaf.text, null, null) }
        leavesOf(next).forEach { (leafId, leaf) ->
            if (leaf.coordinates.isAttached) next?.invoke(leafId, leaf.text, leaf.layout, leaf.coordinates)
        }
    }

    /** The mounted leaves [reporter] concerns. */
    private fun leavesOf(reporter: TtsSentenceLayoutReporter?): List<Pair<String, LeafReport>> {
        val active = (reporter as? TtsActiveLeaves)?.activeLeafIds ?: leaves.keys
        return if (reporter == null) emptyList() else active.mapNotNull { id -> leaves[id]?.let { id to it } }
    }

    /** Records or forgets one leaf's layout and passes the report on to the current sentence. */
    override fun invoke(
        leafId: String,
        renderedText: String,
        layoutResult: TextLayoutResult?,
        coordinates: LayoutCoordinates?,
    ) {
        val known = leaves[leafId]
        if (layoutResult == null || coordinates == null) {
            leaves.remove(leafId)
        } else if (known?.layout !== layoutResult || known.coordinates !== coordinates || known.text != renderedText) {
            leaves[leafId] = LeafReport(renderedText, layoutResult, coordinates)
        }
        target?.takeIf { it.concernsLeaf(leafId) }?.invoke(leafId, renderedText, layoutResult, coordinates)
    }
}
