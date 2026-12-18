package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult

/** Per-content link geometry. Hosts retain their own lifetime and snapshot policy. */
internal class MarkdownLinkLayoutRegistry(
    private val layouts: MutableMap<Any, MarkdownLinkTextLayout> = linkedMapOf(),
) {
    val values: Collection<MarkdownLinkTextLayout> get() = layouts.values

    // Leaves report on every placement, so every scrolled frame. The coordinates object stays the same while the leaf
    // moves, so an unchanged report writes nothing and a snapshot-backed host records no state change per frame.
    val report: MarkdownLinkTextLayoutReporter = { key, text, layoutResult, coordinates ->
        if (layoutResult != null && coordinates != null) {
            if (!layouts[key].isSameReport(text, layoutResult, coordinates)) {
                layouts[key] = MarkdownLinkTextLayout(text, layoutResult, coordinates)
            }
        } else if (key in layouts) {
            layouts.remove(key)
        }
    }
}

/** True when this entry already holds exactly these objects. */
private fun MarkdownLinkTextLayout?.isSameReport(
    text: AnnotatedString,
    layoutResult: TextLayoutResult,
    coordinates: LayoutCoordinates,
): Boolean =
    this != null &&
        this.text === text &&
        this.layoutResult === layoutResult &&
        this.coordinates === coordinates
