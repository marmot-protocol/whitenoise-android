package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult

/**
 * The document's current highlight resolver, which is replaced on every spoken word. It is held in a state so leaves
 * read it through [rememberTtsLeafHighlight] instead of all recomposing for each word (#5955).
 */
internal val LocalTtsLeafHighlightResolver =
    staticCompositionLocalOf<State<TtsLeafHighlightResolver?>> { mutableStateOf(null) }

/** This leaf's own highlight. Only a leaf that gains, loses or moves its highlight recomposes for a spoken word. */
@Composable
internal fun rememberTtsLeafHighlight(
    leafId: String,
    text: String,
): TtsLeafHighlight? {
    val resolver = LocalTtsLeafHighlightResolver.current
    val highlight by remember(resolver, leafId, text) { derivedStateOf { resolver.value?.invoke(leafId, text) } }
    return highlight
}

/** True while the spoken sentence is inside a leaf under one of [pathPrefixes]. */
@Composable
internal fun rememberTtsActiveUnder(pathPrefixes: List<String>): Boolean {
    val resolver = LocalTtsLeafHighlightResolver.current
    val active by remember(resolver, pathPrefixes) {
        derivedStateOf { (resolver.value as? TtsActiveLeafPrefixMatcher)?.hasActiveLeafUnder(pathPrefixes) == true }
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

/** Remembers what each mounted leaf last reported and repeats it to the reporter of the next sentence. */
internal class TtsSentenceLayoutRelay : TtsSentenceLayoutReporter {
    private class LeafReport(
        val text: String,
        val layout: TextLayoutResult,
        val coordinates: LayoutCoordinates,
    )

    private val leaves = LinkedHashMap<String, LeafReport>()
    private var target: TtsSentenceLayoutReporter? = null

    /** Clears every leaf from the previous reporter, then hands the mounted leaves to [next]. */
    fun retarget(next: TtsSentenceLayoutReporter?) {
        val previous = target
        if (previous == next) return
        target = next
        leaves.forEach { (leafId, leaf) -> previous?.invoke(leafId, leaf.text, null, null) }
        leaves.forEach { (leafId, leaf) ->
            if (leaf.coordinates.isAttached) next?.invoke(leafId, leaf.text, leaf.layout, leaf.coordinates)
        }
    }

    /** Records or forgets one leaf's layout and passes the report on to the current sentence. */
    override fun invoke(
        leafId: String,
        renderedText: String,
        layoutResult: TextLayoutResult?,
        coordinates: LayoutCoordinates?,
    ) {
        if (layoutResult == null || coordinates == null) {
            leaves.remove(leafId)
        } else {
            leaves[leafId] = LeafReport(renderedText, layoutResult, coordinates)
        }
        target?.invoke(leafId, renderedText, layoutResult, coordinates)
    }
}
