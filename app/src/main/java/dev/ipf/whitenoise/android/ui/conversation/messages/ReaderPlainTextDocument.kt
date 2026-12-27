@file:Suppress("FunctionNaming") // Compose UI functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.TtsLeafHighlights
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.rememberTtsLeafHighlights
import dev.ipf.whitenoise.android.ui.rememberTtsSentenceLayoutRelay
import kotlinx.coroutines.withContext

/** Slices in the first frame. They hold more than a tablet screen of text, and the rest follows one per frame. */
private const val FIRST_FRAME_SLICES = 2

/**
 * A whole plain-text file. A short one is a single text. A long one opens with its first slices only, and each later
 * frame adds one more below them, so no frame measures the whole file (#6475). Slices stay once they are added,
 * because native selection forgets the texts a lazy list disposes. [selectionActive] says that text is selected.
 */
@Composable
@Suppress("LongParameterList") // The same optional speech hooks as the single text it is made of.
internal fun ReaderPlainTextDocument(
    text: String,
    onSelectableTextLayoutChanged: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit,
    highlightResolver: TtsLeafHighlightResolver? = null,
    highlightStyle: TtsReadAloudHighlightStyle? = null,
    sentenceLayoutReporter: TtsSentenceLayoutReporter? = null,
    sentenceActions: TtsSentenceActions? = null,
    selectionActive: Boolean = false,
) {
    val first = remember(text) { readerTextSlices(text).take(FIRST_FRAME_SLICES).toList() }
    if (first.size == 1) {
        ReaderSelectablePlainText(
            text = text,
            onSelectableTextLayoutChanged = onSelectableTextLayoutChanged,
            leafId = first.single().leafId,
            highlightResolver = highlightResolver,
            highlightStyle = highlightStyle,
            sentenceLayoutReporter = sentenceLayoutReporter,
            sentenceActions = sentenceActions,
            selectionActive = selectionActive,
        )
        return
    }
    val slices = rememberReaderSlices(text, first)
    val shown = rememberShownSliceCount(text, slices.size)
    val highlights = rememberTtsLeafHighlights(highlightResolver)
    val layoutRelay = rememberTtsSentenceLayoutRelay(sentenceLayoutReporter)
    Column(Modifier.fillMaxWidth()) {
        for (slice in slices.subList(0, shown)) {
            key(slice.leafId) {
                ReaderPlainTextSlice(
                    slice = slice,
                    onSelectableTextLayoutChanged = onSelectableTextLayoutChanged,
                    highlights = highlights,
                    highlightStyle = highlightStyle,
                    sentenceLayoutReporter = layoutRelay,
                    sentenceActions = sentenceActions,
                    selectionActive = selectionActive,
                )
            }
        }
    }
}

/** One slice ready to render. */
private class ReaderSliceContent(
    val leafId: String,
    val content: AnnotatedString,
)

/** Every slice of one text, together with that text, so a stale result is never shown. */
private class PreparedReaderSlices(
    val text: String,
    val slices: List<ReaderSliceContent>,
)

/**
 * The [first] slices as written, then every slice of the prepared text. Emoji annotation reads the whole text, because
 * code spans can cross slices, so it runs off the main thread.
 */
@Composable
private fun rememberReaderSlices(
    text: String,
    first: List<ReaderTextSlice>,
): List<ReaderSliceContent> {
    val dispatcher = LocalReaderPreparationDispatcher.current
    val prepared by produceState<PreparedReaderSlices?>(null, text, dispatcher) {
        value =
            withContext(dispatcher) {
                val document = EmojiShortcodes.annotate(AnnotatedString(text))
                PreparedReaderSlices(text, sliceContents(readerTextSlices(text).toList(), document))
            }
    }
    val opening = remember(text) { sliceContents(first, AnnotatedString(text)) }
    // produceState keeps the previous value while a new one is prepared, so use it only for the same text.
    return prepared?.takeIf { it.text == text }?.slices ?: opening
}

/** Cuts [document] along [slices]. */
private fun sliceContents(
    slices: List<ReaderTextSlice>,
    document: AnnotatedString,
): List<ReaderSliceContent> = slices.map { ReaderSliceContent(it.leafId, it.contentOf(document)) }

/** Grows by one slice per frame until all [available] ones are shown. */
@Composable
private fun rememberShownSliceCount(
    text: String,
    available: Int,
): Int {
    var shown by remember(text) { mutableIntStateOf(FIRST_FRAME_SLICES) }
    LaunchedEffect(text, available) {
        while (shown < available) {
            withFrameNanos { }
            shown++
        }
    }
    return shown.coerceAtMost(available)
}

/** One slice in its own layer, so adding the next one or moving a highlight does not draw the others again. */
@Composable
@Suppress("LongParameterList") // The document's hooks, with highlights narrowed to this slice.
private fun ReaderPlainTextSlice(
    slice: ReaderSliceContent,
    onSelectableTextLayoutChanged: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit,
    highlights: TtsLeafHighlights,
    highlightStyle: TtsReadAloudHighlightStyle?,
    sentenceLayoutReporter: TtsSentenceLayoutReporter?,
    sentenceActions: TtsSentenceActions?,
    selectionActive: Boolean,
) {
    val highlightResolver by remember(highlights, slice.leafId) { highlights.resolverFor(slice.leafId) }
    ReaderSelectablePlainText(
        text = slice.content.text,
        onSelectableTextLayoutChanged = onSelectableTextLayoutChanged,
        leafId = slice.leafId,
        highlightResolver = highlightResolver,
        highlightStyle = highlightStyle,
        sentenceLayoutReporter = sentenceLayoutReporter,
        sentenceActions = sentenceActions,
        annotated = slice.content,
        selectionActive = selectionActive,
        modifier = Modifier.graphicsLayer(),
    )
}
