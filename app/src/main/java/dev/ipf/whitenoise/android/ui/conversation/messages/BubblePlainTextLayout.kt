package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.ui.TtsLeafHighlight
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.textLayoutGeometryChanged

internal class PlainTextLayoutTracker {
    var layoutResult: TextLayoutResult? = null
    var coordinates: LayoutCoordinates? = null
    var needsHighlight: Boolean = false
    var sentenceLayoutReporter: TtsSentenceLayoutReporter? = null
    var onTextLayoutCallback: (TextLayoutResult) -> Unit = {}
}

internal class BubblePlainTextLayoutBinding(
    val highlightModifier: Modifier,
    val positionedModifier: Modifier,
    val onTextLayout: (TextLayoutResult) -> Unit,
)

/** Remembers the active conversation search highlight for [messageIdHex], or null when unmarked. */
@Composable
internal fun rememberBubbleSearchHighlight(
    messageIdHex: String,
    bubbleContentColor: Color,
): MessageSearchHighlight? {
    val searchMarking = LocalConversationSearchMarking.current
    val searchNeedle = searchMarking?.needle?.takeIf { searchMarking.marks(messageIdHex) }
    return remember(searchNeedle, bubbleContentColor) {
        searchNeedle?.takeIf { it.isNotBlank() }?.let { needle ->
            MessageSearchHighlight(
                needle = needle,
                fill = bubbleContentColor.copy(alpha = MESSAGE_SEARCH_HIGHLIGHT_ALPHA),
            )
        }
    }
}

/**
 * Tracks plain-text bubble layout and coordinates off-snapshot so normal scrolling avoids
 * `onGloballyPositioned` and `mutableStateOf` churn while stationary TTS or search activation
 * reads the already-measured layout immediately (#4419).
 */
@Composable
internal fun rememberBubblePlainTextLayoutBinding(
    bodyText: String,
    plainHighlight: TtsLeafHighlight?,
    highlightStyle: TtsReadAloudHighlightStyle,
    searchHighlight: MessageSearchHighlight?,
    sentenceLayoutReporter: TtsSentenceLayoutReporter?,
    onTextLayoutCallback: (TextLayoutResult) -> Unit,
): BubblePlainTextLayoutBinding {
    val tracker = remember(bodyText) { PlainTextLayoutTracker() }
    var highlightLayoutVersion by remember(bodyText) { mutableIntStateOf(0) }
    val positionedModifier = rememberPlainTextTtsPositioning(bodyText, tracker, sentenceLayoutReporter)
    val searchRanges =
        remember(searchHighlight?.needle, bodyText) {
            searchHighlight?.let { messageSearchMatchRanges(bodyText, it.needle) }.orEmpty()
        }
    val hasSearchHighlight = searchHighlight != null && searchRanges.isNotEmpty()
    val needsHighlight = plainHighlight != null || hasSearchHighlight
    tracker.needsHighlight = needsHighlight
    tracker.sentenceLayoutReporter = sentenceLayoutReporter
    tracker.onTextLayoutCallback = onTextLayoutCallback
    val highlightModifier =
        if (needsHighlight) {
            // Subscribe this scope to layout-driven invalidations only while a highlight is active.
            val activeLayout = tracker.layoutResult.takeIf { highlightLayoutVersion >= 0 }
            var modifier: Modifier = Modifier
            if (plainHighlight != null) {
                modifier = modifier.ttsReadAloudHighlight(activeLayout, plainHighlight, highlightStyle)
            }
            if (hasSearchHighlight) {
                modifier = modifier.messageSearchHighlight(activeLayout, searchRanges, searchHighlight)
            }
            modifier
        } else {
            Modifier
        }
    val onTextLayout =
        remember(tracker, bodyText) {
            { layout: TextLayoutResult ->
                val changed = textLayoutGeometryChanged(tracker.layoutResult, layout)
                tracker.layoutResult = layout
                if (changed && tracker.needsHighlight) highlightLayoutVersion++
                tracker.sentenceLayoutReporter?.invoke(
                    "plain",
                    bodyText,
                    layout,
                    tracker.coordinates?.takeIf { it.isAttached },
                )
                tracker.onTextLayoutCallback(layout)
            }
        }
    return BubblePlainTextLayoutBinding(
        highlightModifier = highlightModifier,
        positionedModifier = positionedModifier,
        onTextLayout = onTextLayout,
    )
}

/** Attaches TTS layout/position reporting only while a read-aloud reporter is active. */
@Composable
private fun rememberPlainTextTtsPositioning(
    bodyText: String,
    tracker: PlainTextLayoutTracker,
    sentenceLayoutReporter: TtsSentenceLayoutReporter?,
): Modifier {
    if (sentenceLayoutReporter == null) {
        tracker.coordinates = null
        return Modifier
    }
    LaunchedEffect(sentenceLayoutReporter, bodyText) {
        sentenceLayoutReporter("plain", bodyText, tracker.layoutResult, tracker.coordinates?.takeIf { it.isAttached })
    }
    DisposableEffect(sentenceLayoutReporter, bodyText) {
        onDispose { sentenceLayoutReporter("plain", bodyText, null, null) }
    }
    return Modifier.onGloballyPositioned { coordinates ->
        tracker.coordinates = coordinates
        sentenceLayoutReporter("plain", bodyText, tracker.layoutResult, coordinates.takeIf { it.isAttached })
    }
}
