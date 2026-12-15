@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.EmojiCategory
import dev.ipf.whitenoise.android.ui.EmojiPickerTab
import dev.ipf.whitenoise.android.ui.EmojiSection
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

/**
 * The composer's emoji keyboard. Browsing fills the pane with the section grid above a bottom rail:
 * search in the bottom-start corner, the category toggles spread evenly across the middle and
 * backspace at the end. Search crossfades to the field with one row of matches under it, or recents
 * before anything is typed; the keyboard covers the rest of the pane meanwhile.
 */
@Suppress("LongParameterList")
@Composable
internal fun ComposerEmojiKeyboard(
    browsing: List<EmojiSection>,
    search: EmojiSearchState,
    sections: List<EmojiSection>,
    searching: Boolean,
    noResults: Boolean,
    onSearchContentHeightChange: (Dp) -> Unit,
    gridState: LazyGridState,
    rowState: LazyListState,
    categoryState: LazyListState,
    activeCategory: EmojiPickerTab?,
    selectionEnabled: Boolean,
    onPick: (String) -> Unit,
    onCategory: (EmojiPickerTab) -> Unit,
    onBackspace: (() -> Unit)?,
    onSearchActiveChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onBrowseSets: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val motionEnabled = rememberSystemAnimationsEnabled()
    var browsingHeightPx by remember { mutableIntStateOf(0) }
    val browseAlpha by animateFloatAsState(
        targetValue = if (search.isOpen) 0f else 1f,
        animationSpec = if (motionEnabled) tween(COMPOSER_EMOJI_PANE_MOTION_MILLIS) else snap(),
        label = "emoji browser",
    )
    // Keep the measured grid through search. Recreating visible cells on close blocks the IME hand-back.
    Box(modifier) {
        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = browseAlpha }
                .focusProperties { if (search.isOpen) canFocus = false }
                .emojiInputGate { !search.isOpen }
                .pinEmojiBrowsingHeight(
                    searchOpen = { search.isOpen },
                    lastHeightPx = { browsingHeightPx },
                    onMeasured = { browsingHeightPx = it },
                ),
        ) {
            EmojiSectionGrid(
                sections = browsing,
                state = gridState,
                selectionEnabled = selectionEnabled,
                onPick = onPick,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            EmojiCategoryBar(
                categories = browsing.map { it.category },
                selected = activeCategory,
                state = categoryState,
                onSearch = search::open,
                onConfigure = null,
                onBackspace = onBackspace,
                onCategory = onCategory,
                onBrowseSets = onBrowseSets,
                onOpenSettings = onOpenSettings,
                // The pane sits inside the composer card, which has no rounded corners to clear.
                edgeInset = 0.dp,
            )
        }
        ComposerSearchOverlay(search, motionEnabled, onSearchContentHeightChange, onSearchActiveChange) {
            val matches = if (searching) sections else sections.filter { it.category == EmojiCategory.Recent }
            EmojiSearchRow(matches, noResults, rowState, selectionEnabled, onPick = onPick)
        }
    }
}

/** Fades the outgoing search pixels while the retained grid resumes input. */
@Composable
private fun ComposerSearchOverlay(
    search: EmojiSearchState,
    motionEnabled: Boolean,
    onContentHeight: (Dp) -> Unit,
    onActiveChange: (Boolean) -> Unit,
    results: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    Crossfade(
        targetState = search.isOpen,
        animationSpec = if (motionEnabled) tween(COMPOSER_EMOJI_PANE_MOTION_MILLIS) else snap(),
        label = "composerEmojiSearch",
    ) { searchOpen ->
        if (searchOpen) {
            EmojiSearchFrame(active = search.isOpen, motionEnabled = motionEnabled) {
                Column(Modifier.fillMaxWidth().onSizeChanged { onContentHeight(with(density) { it.height.toDp() }) }) {
                    EmojiSearchField(search, onActiveChange, Modifier.fillMaxWidth())
                    results()
                }
            }
        }
    }
}

/** A closing pane can still occupy space while the keyboard rises. Retire its actions immediately. */
@Composable
internal fun Modifier.emojiInputGate(acceptsInput: () -> Boolean): Modifier {
    val latest by rememberUpdatedState(acceptsInput)
    return then(if (acceptsInput()) Modifier else Modifier.clearAndSetSemantics {})
        .onPreviewKeyEvent { !latest() && it.key != Key.Back }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (!latest()) event.changes.forEach { it.consume() }
                }
            }
        }
}

/**
 * Search clears its query immediately on close. Let Crossfade fade the last drawn field and results together
 * without keeping focus, callbacks, or a copy of the query. The layer belongs only to the search branch.
 */
@Composable
internal fun EmojiSearchFrame(
    active: Boolean,
    motionEnabled: Boolean,
    content: @Composable () -> Unit,
) {
    val frame = if (motionEnabled) rememberGraphicsLayer() else null
    if (active) {
        Box(
            Modifier.drawWithContent {
                if (frame == null || size.isEmpty()) {
                    drawContent()
                } else {
                    frame.record { this@drawWithContent.drawContent() }
                    drawLayer(frame)
                }
            },
        ) { content() }
    } else if (frame != null) {
        Spacer(Modifier.fillMaxSize().drawBehind { if (frame.size.height > 0) drawLayer(frame) })
    }
}

/**
 * Keeps the outgoing browsing column at its last full height while search shrinks the pane host,
 * so the bottom category bar stays below the clipped viewport instead of crushing onto the search row.
 */
private fun Modifier.pinEmojiBrowsingHeight(
    searchOpen: () -> Boolean,
    lastHeightPx: () -> Int,
    onMeasured: (Int) -> Unit,
): Modifier =
    layout { measurable, constraints ->
        val searching = searchOpen()
        val saved = lastHeightPx()
        val lockedHeight = if (searching && saved > 0) maxOf(constraints.maxHeight, saved) else constraints.maxHeight
        val placeable = measurable.measure(constraints.copy(minHeight = lockedHeight, maxHeight = lockedHeight))
        if (!searching && placeable.height > 0) onMeasured(placeable.height)
        layout(placeable.width, constraints.constrainHeight(placeable.height)) { placeable.placeRelative(0, 0) }
    }

/**
 * A focus request emits its own focus callback. Ignore that callback while a
 * pane-to-IME handoff is already running so it cannot start a second keyboard
 * request and a second transcript re-anchor.
 */
internal fun shouldStartComposerKeyboardRestore(
    paneOpen: Boolean,
    keyboardRestorePending: Boolean,
): Boolean = paneOpen && !keyboardRestorePending

/** The backing grid keeps its final dimensions as the pane slides into view. */
internal fun Modifier.emojiRevealViewport(
    browseHeight: Dp,
    height: () -> Dp,
): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val visible = height().roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
        val backing = maxOf(visible, browseHeight.roundToPx()).coerceAtMost(constraints.maxHeight)
        val pane = measurable.measure(constraints.copy(minHeight = backing, maxHeight = backing))
        layout(pane.width, visible) { pane.placeRelative(0, 0) }
    }
