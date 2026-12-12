package dev.ipf.whitenoise.android.ui.conversation.composer

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.AndroidClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.nativeClipboardManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import kotlinx.coroutines.awaitCancellation

/**
 * Hosts the composer's platform text input and expands preserved partial-mention selections to the whole mention chip
 * when Copy or Cut writes to the clipboard, so keyboard synchronization stays exact without cutting a fragment (#5047).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun ComposerEditorInputHost(
    allowKeyboardInput: Boolean,
    imeSelection: ComposerImeSelection,
    content: @Composable () -> Unit,
) {
    val currentClipboard = LocalClipboard.current
    val mentionClipboard =
        remember(currentClipboard, imeSelection) {
            ComposerMentionClipboard(currentClipboard, imeSelection)
        }
    CompositionLocalProvider(LocalClipboard provides mentionClipboard) {
        InterceptPlatformTextInput(
            interceptor = { request, nextHandler ->
                if (!allowKeyboardInput) awaitCancellation()
                nextHandler.startInputMethod(composerInputMethodRequest(request, imeSelection))
            },
            content = content,
        )
    }
}

// Compose's Android text menu checks the platform clipboard type before opening.
@SuppressLint("VisibleForTests")
internal class ComposerMentionClipboard(
    private val clipboard: Clipboard,
    private val imeSelection: ComposerImeSelection,
) : AndroidClipboard {
    override val clipboardManager: ClipboardManager get() = clipboard.nativeClipboardManager

    override suspend fun getClipEntry(): ClipEntry? = clipboard.getClipEntry()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val data = clipEntry?.clipData
        val copied = data?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
        val expanded = copied?.let { expandPreservedMentionCopy(imeSelection, it) }
        if (data != null && expanded != null && expanded != copied) {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(data.description.label, expanded)))
        } else {
            clipboard.setClipEntry(clipEntry)
        }
    }
}

/**
 * Expands [copiedText] to include an untouched mention prefix when Copy or Cut runs on a preserved backward selection.
 * Handles both live Copy and Cut where `onValueChange` runs synchronously before the suspend clipboard write executes.
 */
internal fun expandPreservedMentionCopy(
    imeSelection: ComposerImeSelection,
    copiedText: String,
): String? {
    val live = preservedMentionClipboardPair(imeSelection.readAcceptedValue(), imeSelection.preservedChipSelection())
    if (live != null && live.first == copiedText) return live.second
    val pending = imeSelection.pendingCutClipboard
    return if (pending != null && pending.first == copiedText) {
        imeSelection.pendingCutClipboard = null
        pending.second
    } else {
        null
    }
}

internal fun preservedMentionClipboardPair(
    value: TextFieldValue,
    preservedSelection: TextRange?,
): Pair<String, String>? =
    preservedSelection
        ?.takeIf { it == value.selection && !it.collapsed }
        ?.let { preserved ->
            val start = preserved.min.coerceIn(0, value.text.length)
            val end = preserved.max.coerceIn(start, value.text.length)
            val chip =
                MentionComposer.chipRanges(value.text).firstOrNull {
                    it.first < start && start <= it.last && it.last < end
                }
            chip?.let { value.text.substring(start, end) to value.text.substring(it.first, end) }
        }
