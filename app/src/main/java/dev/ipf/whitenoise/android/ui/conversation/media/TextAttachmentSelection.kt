@file:Suppress(
    "FunctionNaming", // Compose UI functions intentionally use PascalCase.
    "MatchingDeclarationName", // The controller and its Compose adapters form one selection unit.
)

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.common.publicSelectionClipboard
import dev.ipf.whitenoise.android.ui.common.transformingFieldClipboard
import dev.ipf.whitenoise.android.ui.conversation.messages.ReaderPlainTextDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ReaderTextSelectionController
import dev.ipf.whitenoise.android.ui.conversation.messages.readerTextSelectionLongPress
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberReaderTextSelectionController

internal typealias TextAttachmentSelectionController = ReaderTextSelectionController

/** Keeps one selection session scoped to a single attachment candidate. */
@Composable
internal fun rememberTextAttachmentSelectionController(
    candidate: TextAttachmentCandidate,
    readerState: TextAttachmentReaderState,
): TextAttachmentSelectionController {
    val controller = rememberReaderTextSelectionController(candidate)

    LaunchedEffect(readerState) {
        if (readerState !is TextAttachmentReaderState.Ready) controller.reset()
    }
    return controller
}

/** Adds long-press selection without stealing ordinary reader scrolling. */
@Composable
internal fun Modifier.textAttachmentSelectionLongPress(
    preview: TextAttachmentPreview,
    onLongPress: (Offset) -> Boolean,
): Modifier = readerTextSelectionLongPress(preview, onLongPress)

/** Renders plain or Markdown attachment text under the shared selection controller. */
@Composable
@Suppress("LongParameterList") // Shared reader callbacks plus one optional speech presentation bundle.
internal fun TextAttachmentSelectableContent(
    preview: TextAttachmentPreview,
    selection: TextAttachmentSelectionController,
    mentionDisplayName: ((String) -> String?)?,
    onNostrProfileTap: ((String) -> Unit)?,
    onCopyLink: (String) -> Unit,
    speech: TextAttachmentTtsUi? = null,
) {
    val content: @Composable () -> Unit = {
        preview.markdownDocument?.takeIf { it.blocks.isNotEmpty() }?.let { document ->
            MarkdownMessageBody(
                document = document,
                modifier = Modifier.fillMaxWidth(),
                mentionDisplayName = mentionDisplayName,
                onNostrProfileTap = onNostrProfileTap,
                onSelectableTextLayoutChanged = selection.selectableTextLayoutReporter,
                onLinkTextLayoutChanged = selection.markdownLinkLayoutReporter,
                onCopyLink = onCopyLink,
                ttsLeafHighlightResolver = speech?.highlight,
                ttsReadAloudHighlightStyle = speech?.style,
                ttsSentenceLayoutReporter = speech?.layoutReporter,
                ttsSentenceActions = speech?.sentenceActions,
                deferLinkActivation = speech?.deferLinkActivation,
            )
        } ?: ReaderPlainTextDocument(
            text = preview.text,
            onSelectableTextLayoutChanged = selection.selectableTextLayoutReporter,
            highlightResolver = speech?.highlight,
            highlightStyle = speech?.style,
            sentenceLayoutReporter = speech?.layoutReporter,
            selectionActive = selection.active,
            sentenceActions = speech?.sentenceActions,
        )
    }
    // Selection changes the parent, while the source leaf and its viewport retain the same lifetime.
    val latestContent by rememberUpdatedState(content)
    val movableContent =
        remember(selection, preview.text, preview.markdownDocument) { movableContentOf { latestContent() } }
    if (selection.active) {
        val isPlainText = preview.markdownDocument?.blocks.isNullOrEmpty()
        // Compose joins the selected texts with newlines, which a line that spans two slices does not have.
        CompositionLocalProvider(
            transformingFieldClipboard(selection) { copied ->
                if (isPlainText) selection.selectedText(copied) else null
            },
        ) {
            CompositionLocalProvider(publicSelectionClipboard()) {
                SelectionContainer(state = selection.selectionState) { movableContent() }
            }
        }
    } else {
        movableContent()
    }
}
