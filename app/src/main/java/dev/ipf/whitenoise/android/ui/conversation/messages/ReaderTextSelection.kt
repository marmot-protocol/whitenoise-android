@file:Suppress(
    "FunctionNaming", // Compose UI functions intentionally use PascalCase.
    "MatchingDeclarationName", // The controller and its Compose adapters form one selection unit.
)

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.MarkdownLinkLayoutRegistry
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.TtsSentenceChoice
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.markdownLinkDestinationAt
import dev.ipf.whitenoise.android.ui.ttsSentenceAccessibilityActions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Activates Compose's native selection only after a reader long-press. Keeping
 * the container dormant until then lets the reader's vertical scroll and link
 * taps retain their normal gesture ownership.
 */
internal class ReaderTextSelectionController(
    val selectionState: SelectionState,
) {
    // Layout coordinates update during every scroll frame. Plain registries
    // keep those updates out of snapshot state; only a pending activation
    // advances [layoutRevision] so the delayed native-selection seed retries.
    private val selectableLayouts = linkedMapOf<Any, SelectableTextLayout>()
    private val markdownLinkLayouts = MarkdownLinkLayoutRegistry()

    var layoutRevision by mutableIntStateOf(0)
        private set

    var active by mutableStateOf(false)
        private set

    var pendingPosition by mutableStateOf<Offset?>(null)
        private set

    val selectableTextLayoutReporter:
        (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit = { key, layoutResult, coordinates ->
            if (layoutResult != null && coordinates != null) {
                selectableLayouts[key] = SelectableTextLayout(key, layoutResult, coordinates)
            } else {
                selectableLayouts.remove(key)
            }
            if (active && pendingPosition != null) layoutRevision++
        }

    val markdownLinkLayoutReporter:
        (Any, AnnotatedString, TextLayoutResult?, LayoutCoordinates?) -> Unit =
        { key, text, layoutResult, coordinates ->
            markdownLinkLayouts.report(key, text, layoutResult, coordinates)
            if (active && pendingPosition != null) layoutRevision++
        }

    /** Activates selection only when the press intersects selectable text or a link label. */
    fun requestSelection(position: Offset): Boolean {
        val hasText = textSelectionSeedRange(selectableLayouts.values, position) != null
        val hasLink = markdownLinkDestinationAt(markdownLinkLayouts.values, position) != null
        if (!hasText && !hasLink) return false
        pendingPosition = position
        active = true
        return true
    }

    /** Seeds Compose's native range after selectable children register. */
    fun seedPendingSelection() {
        val position = pendingPosition ?: return
        textSelectionSeedRange(
            layouts = selectableLayouts.values,
            pressInWindow = position,
            selectionOrderedTexts = selectionState.getSelectableTexts(),
        )?.let { range ->
            selectionState.select(range)
            pendingPosition = null
        }
    }

    /**
     * Seeds the pending press a frame after activation, and again after each layout change until it lands. Layout
     * changes never restart the wait, because a long file still adds text in every frame.
     */
    suspend fun seedPendingSelectionWhenLaidOut() {
        while (active && pendingPosition != null) {
            val attempted = layoutRevision
            // SelectionState can only resolve a range after the newly mounted
            // SelectionContainer has registered the reader's selectable leaves.
            withFrameNanos { }
            seedPendingSelection()
            if (pendingPosition != null) snapshotFlow { layoutRevision }.first { it != attempted }
        }
    }

    /** Returns native selected fragments, falling back to the full reader text. */
    fun selectedText(fullText: String): String =
        if (active) {
            joinSelectedFragments(selectionState.selectedTexts).ifEmpty { fullText }
        } else {
            fullText
        }

    /** Resolves a seek from the same current leaf geometry used by native selection. */
    fun renderedHitAt(position: Offset): RenderedTextHit? =
        renderedTextHitAtWindowPosition(
            selectableLayouts.values,
            position,
        )

    /** Preserves immediate link taps outside an active reader speech session. */
    fun hasLinkAt(position: Offset): Boolean = markdownLinkDestinationAt(markdownLinkLayouts.values, position) != null

    /** Ends the current native selection session without dismissing the reader. */
    fun reset() {
        active = false
        pendingPosition = null
    }
}

/** Remembers or adopts the selection owner for one reader content identity. */
@Composable
internal fun rememberReaderTextSelectionController(
    contentKey: Any,
    existing: ReaderTextSelectionController? = null,
): ReaderTextSelectionController {
    if (existing != null) return existing
    val selectionState = rememberSelectionState()
    val controller = remember(contentKey, selectionState) { ReaderTextSelectionController(selectionState) }
    val selectedTexts = controller.selectionState.selectedTexts

    LaunchedEffect(controller.active, controller.pendingPosition) { controller.seedPendingSelectionWhenLaidOut() }
    LaunchedEffect(controller.active, controller.pendingPosition, selectedTexts) {
        // Native Copy dismisses the platform selection. Mirror that dismissal
        // in the dormant/active wrapper so the next Back closes the reader
        // instead of consuming a stale selection session.
        if (controller.active && controller.pendingPosition == null && selectedTexts.isEmpty()) {
            controller.reset()
        }
    }
    return controller
}

/** Converts a reader long press from local coordinates into the shared selection request. */
@Composable
internal fun Modifier.readerTextSelectionLongPress(
    contentKey: Any,
    onLongPress: (Offset) -> Boolean,
): Modifier {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return onGloballyPositioned { coordinates = it }
        .pointerInput(contentKey) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val press = awaitLongPressOrCancellation(down.id)
                val position = press?.let { coordinates?.localToWindow(it.position) }
                if (press != null && position != null && onLongPress(position)) {
                    press.consume()
                    consumePointerInputUntilReleased(down.id)
                }
            }
        }
}

/** Dispatcher for heavy reader text preparation; tests replace it to make pending work deterministic. */
internal val LocalReaderPreparationDispatcher = staticCompositionLocalOf<CoroutineDispatcher> { Dispatchers.Default }

/** Prepared plain text together with the inputs it was built from, so a stale result is never shown. */
private class PreparedPlainText(
    val text: String,
    val source: AnnotatedString?,
    val leafId: String?,
    val sentenceActions: TtsSentenceActions?,
    val annotated: AnnotatedString,
    val choices: List<TtsSentenceChoice>,
)

/** Emoji annotation and sentence splitting scan the whole text, so they run off the main thread. */
@Composable
private fun rememberPreparedPlainText(
    text: String,
    source: AnnotatedString?,
    leafId: String?,
    sentenceActions: TtsSentenceActions?,
): PreparedPlainText? {
    val dispatcher = LocalReaderPreparationDispatcher.current
    val prepared by produceState<PreparedPlainText?>(null, text, source, leafId, sentenceActions, dispatcher) {
        value =
            withContext(dispatcher) {
                val annotated = source ?: EmojiShortcodes.annotate(AnnotatedString(text))
                val choices = sentenceActions?.choices?.invoke(leafId.orEmpty(), annotated.text).orEmpty()
                PreparedPlainText(text, source, leafId, sentenceActions, annotated, choices)
            }
    }
    // produceState keeps the previous value while a new one is prepared, so use it only for the same text.
    return prepared?.takeIf { it.text == text && it.source == source }
}

/** The annotated text a reader shows, held outside snapshot state because only composition reads and writes it. */
private class ShownText(
    var annotated: AnnotatedString,
)

/**
 * [newest], or the one already shown for the same [text] while a selection is active. Compose drops a selection when
 * the annotations of a selected text change, and marking emoji codes does that a moment after a file opens (#6475).
 */
@Composable
private fun rememberUnlessSelected(
    text: String,
    newest: AnnotatedString,
    selectionActive: Boolean,
): AnnotatedString {
    val shown = remember(text) { ShownText(newest) }
    if (!selectionActive) shown.annotated = newest
    return shown.annotated
}

/**
 * Reports a plain-text layout so native selection can seed the pressed word. [annotated] is the same text with emoji
 * already marked, for a caller that shows only a part of a document. [selectionActive] keeps the shown text as it is.
 */
@Composable
@Suppress("LongParameterList") // Optional speech hooks keep existing plain reader callers source-compatible.
internal fun ReaderSelectablePlainText(
    text: String,
    onSelectableTextLayoutChanged: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit,
    leafId: String? = null,
    highlightResolver: TtsLeafHighlightResolver? = null,
    highlightStyle: TtsReadAloudHighlightStyle? = null,
    sentenceLayoutReporter: TtsSentenceLayoutReporter? = null,
    sentenceActions: TtsSentenceActions? = null,
    annotated: AnnotatedString? = null,
    selectionActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val key = remember(text, leafId) { leafId ?: Any() }
    var layoutResult by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    var coordinates by remember(text) { mutableStateOf<LayoutCoordinates?>(null) }
    val prepared = rememberPreparedPlainText(text, annotated, leafId, sentenceActions)
    val newest = prepared?.annotated ?: annotated ?: AnnotatedString(text)
    val rendered = rememberUnlessSelected(text, newest, selectionActive)
    val highlight = prepared?.let { highlightResolver?.invoke(leafId.orEmpty(), rendered.text) }
    // Annotation depends only on the text, so toggling speech actions (selection start) never re-renders it.
    val choices = prepared?.takeIf { it.leafId == leafId && it.sentenceActions === sentenceActions }?.choices
    val actions = ttsSentenceAccessibilityActions(choices.orEmpty(), sentenceActions)

    /** Publishes only after both text layout and window coordinates are available. */
    fun reportIfReady() {
        val layout = layoutResult ?: return
        val layoutCoordinates = coordinates ?: return
        onSelectableTextLayoutChanged(key, layout, layoutCoordinates)
        leafId?.let { sentenceLayoutReporter?.invoke(it, rendered.text, layout, layoutCoordinates) }
    }

    DisposableEffect(key, onSelectableTextLayoutChanged) {
        onDispose { onSelectableTextLayoutChanged(key, null, null) }
    }
    DisposableEffect(key, rendered.text, sentenceLayoutReporter) {
        onDispose {
            leafId?.let { sentenceLayoutReporter?.invoke(it, rendered.text, null, null) }
        }
    }
    LaunchedEffect(sentenceLayoutReporter) { reportIfReady() }
    Text(
        text = rendered,
        inlineContent = EmojiShortcodes.content(),
        style = MaterialTheme.typography.bodyLarge,
        modifier =
            modifier
                .fillMaxWidth()
                .then(
                    if (highlightStyle != null) {
                        Modifier.ttsReadAloudHighlight(layoutResult, highlight, highlightStyle)
                    } else {
                        Modifier
                    },
                ).semantics { if (actions.isNotEmpty()) customActions = actions }
                .onGloballyPositioned {
                    coordinates = it
                    reportIfReady()
                },
        onTextLayout = {
            layoutResult = it
            reportIfReady()
        },
    )
}
