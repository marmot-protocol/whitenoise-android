package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced

/** Keeps one scroll position per form with transient geometry for its focused field. */
@Composable
internal fun rememberFocusedFieldScroll(): FocusedFieldScroll {
    val state = rememberScrollState()
    return remember(state) { FocusedFieldScroll(state) }
}

/** Observe the available height outside the scroll modifier, before it places its content. */
internal fun Modifier.formViewport(form: FocusedFieldScroll): Modifier = onPlaced(form::placeViewport)

/** Track the full decorated field so its outline stays above the pinned footer. */
@Composable
internal fun Modifier.trackedField(form: FocusedFieldScroll): Modifier {
    val field = remember(form) { form.Field() }
    return fillMaxWidth().onPlaced { field.coordinates = it }.onFocusChanged(field::updateFocus)
}

/** Moves a visible field with the rising footer without starting another animation. */
internal class FocusedFieldScroll(
    val state: ScrollState,
) {
    private var focused: Field? = null
    private var previousHeight = 0

    /**
     * The field still has its previous placement. ScrollState already knows the new range and will
     * read its offset when the child is placed. Correct only the newly covered portion in this pass.
     * Leave oversized fields and fields scrolled out of view to the text editor's caret handling.
     */
    fun placeViewport(viewport: LayoutCoordinates) {
        val oldHeight = previousHeight
        val height = viewport.size.height
        previousHeight = height
        if (height >= oldHeight) return
        val field = focused?.coordinates?.takeIf { it.isAttached } ?: return
        val bounds = viewport.localBoundingBoxOf(field, clipBounds = false)
        val wasVisible = bounds.top >= 0f && bounds.bottom <= oldHeight
        val covered = bounds.bottom - height
        if (wasVisible && bounds.height <= height && covered > 0f) {
            Snapshot.withoutReadObservation { state.dispatchRawDelta(covered) }
        }
    }

    /** Focus can arrive before placement, and an old field can lose focus after the next one gains it. */
    inner class Field {
        var coordinates: LayoutCoordinates? = null

        /** Clear the anchor only when the losing field still owns it. */
        fun updateFocus(state: FocusState) {
            if (state.isFocused) {
                focused = this
            } else if (focused === this) {
                focused = null
            }
        }
    }
}
