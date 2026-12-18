@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.EmojiCategory
import dev.ipf.whitenoise.android.ui.EmojiPickerTab
import dev.ipf.whitenoise.android.ui.EmojiSection
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

/**
 * The composer's emoji keyboard. Browsing fills the pane with the section grid above a bottom rail:
 * search in the bottom-start corner, the category toggles spread evenly across the middle and
 * backspace at the end. Search replaces the grid with the field and one row of matches or recents.
 * The keyboard covers the rest of the pane.
 */
@Suppress("LongParameterList")
@Composable
internal fun ComposerEmojiKeyboard(
    browseHeight: Dp,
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
    ComposerSearchOverlay(
        searchOpen = search.isOpen,
        motionEnabled = rememberSystemAnimationsEnabled(),
        modifier = modifier,
        search = { resultsVisible ->
            val density = LocalDensity.current
            Column(
                Modifier.fillMaxWidth().onSizeChanged {
                    onSearchContentHeightChange(with(density) { it.height.toDp() })
                },
            ) {
                EmojiSearchField(search, onSearchActiveChange, Modifier.fillMaxWidth())
                val matches = if (searching) sections else sections.filter { it.category == EmojiCategory.Recent }
                EmojiSearchRow(matches, noResults, rowState, selectionEnabled && resultsVisible, onPick = onPick)
            }
        },
    ) { browseModifier ->
        // Only the search host grows by the search row's height.
        Column(
            browseModifier
                .heightIn(max = browseHeight)
                .fillMaxSize(),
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
    }
}

/**
 * The field and matches share pixels with the grid heading and first row. Negative positions show
 * the grid and positive positions show search. Reversals resume at the current opacity.
 */
@Composable
internal fun ComposerSearchOverlay(
    searchOpen: Boolean,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
    search: @Composable (Boolean) -> Unit,
    browse: @Composable (Modifier) -> Unit,
) {
    val target = if (searchOpen) 1f else -1f
    val position =
        if (motionEnabled) {
            animateFloatAsState(target, tween(COMPOSER_EMOJI_PANE_MOTION_MILLIS), label = "composerEmojiSearch")
        } else {
            rememberUpdatedState(target)
        }
    val hasSearchPixels by remember(position) { derivedStateOf { position.value > 0f } }
    val browseVisible by remember(position) { derivedStateOf { position.value <= -0.5f } }
    val canBrowse = !searchOpen && browseVisible
    Box(modifier) {
        browse(
            Modifier
                .align(Alignment.BottomCenter)
                .graphicsLayer { alpha = (-position.value).coerceAtLeast(0f) }
                .focusProperties { if (!canBrowse) canFocus = false }
                .emojiInputGate { canBrowse },
        )
        if (searchOpen || hasSearchPixels) {
            Box(Modifier.graphicsLayer { alpha = position.value.coerceAtLeast(0f) }) {
                EmojiSearchFrame(active = searchOpen, motionEnabled = motionEnabled) { search(hasSearchPixels) }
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
 * Search clears its query immediately on close. Fade the last drawn field and results together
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
