package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.ui.common.transformingFieldClipboard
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
    imageReceiver: ComposerImageReceiver,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        transformingFieldClipboard(imeSelection) { copied -> expandPreservedMentionCopy(imeSelection, copied) },
    ) {
        InterceptPlatformTextInput(
            interceptor = { request, nextHandler ->
                if (!allowKeyboardInput) awaitCancellation()
                nextHandler.startInputMethod(composerInputMethodRequest(request, imeSelection, imageReceiver))
            },
            content = content,
        )
    }
}

/**
 * Expands [copiedText] to include an untouched mention prefix when Copy or Cut runs on a preserved backward selection.
 * Handles live Copy, accessibility Copy (which collapses selection via `onValueChange` before writing the clip), and
 * Cut (which deletes via `onValueChange` before the suspend clipboard write executes).
 */
internal fun expandPreservedMentionCopy(
    imeSelection: ComposerImeSelection,
    copiedText: String,
): String? {
    val live = preservedMentionClipboardPair(imeSelection.readAcceptedValue(), imeSelection.preservedChipSelection())
    if (live != null && live.first == copiedText) return live.second
    val pending = imeSelection.pendingClipboardExpansion
    return if (pending != null && pending.first == copiedText) {
        imeSelection.pendingClipboardExpansion = null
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
                    start in (it.first + 1)..it.last && end >= it.last + 1
                } ?: return@let null
            value.text.substring(start, end) to value.text.substring(chip.first, end)
        }
