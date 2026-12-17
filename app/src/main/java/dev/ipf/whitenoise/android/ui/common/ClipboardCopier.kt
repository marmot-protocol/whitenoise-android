package dev.ipf.whitenoise.android.ui.common

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.AndroidClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.nativeClipboardManager
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import kotlinx.coroutines.CancellationException

/** Writes public [text] to the clipboard without any feedback; false when the system refuses the clip. */
internal fun copyToClipboard(
    context: Context,
    label: String,
    text: String,
): Boolean =
    runCatching {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }.isSuccess

/** Keep the native selection actions and restore authored emoji shortcodes at the clipboard boundary. */
@Composable
internal fun emojiFieldClipboard(enabled: Boolean): ProvidedValue<Clipboard> =
    transformingFieldClipboard(key = enabled) { visual ->
        if (enabled) decodeEmojiClipboardText(visual) else null
    }

/**
 * Keeps the native Android text selection menu while letting a field rewrite single-item plain-text clips
 * before they reach the system clipboard.
 */
@Composable
internal fun transformingFieldClipboard(
    key: Any?,
    transform: (String) -> String?,
): ProvidedValue<Clipboard> {
    val current = LocalClipboard.current
    val latestTransform by rememberUpdatedState(transform)
    val fieldClipboard = remember(current, key) { TransformingFieldClipboard(current) { latestTransform(it) } }
    return LocalClipboard provides fieldClipboard
}

// Compose's Android text menu checks the platform clipboard type before opening.
@SuppressLint("VisibleForTests")
private class TransformingFieldClipboard(
    private val clipboard: Clipboard,
    private val transform: (String) -> String?,
) : AndroidClipboard {
    override val clipboardManager: ClipboardManager get() = clipboard.nativeClipboardManager

    override suspend fun getClipEntry(): ClipEntry? = clipboard.getClipEntry()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val data = clipEntry?.clipData
        val visual =
            data
                ?.takeIf { it.itemCount == 1 }
                ?.getItemAt(0)
                ?.text
                ?.toString()
        val canonical = visual?.let(transform)
        if (data != null && canonical != null && visual != canonical) {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(data.description.label, canonical)))
        } else {
            clipboard.setClipEntry(clipEntry)
        }
    }
}

/**
 * The one way a user action copies public text. It writes the clip and then confirms through the shared Copied
 * notice, which only older Android releases need. Secrets go through [copySensitiveToClipboard] instead.
 */
@Stable
internal class ClipboardCopier(
    private val context: Context,
    private val confirmCopied: () -> Unit,
    private val reportNotCopied: () -> Unit,
) {
    /** Copies [text]; true when the clip was written and confirmed, false when refused and Not copied was shown. */
    fun copy(
        text: String,
        label: String = "plain text",
    ): Boolean = reportResult(copyToClipboard(context, label, text))

    /** Keeps Compose's selection clip, including any formatting and its label. */
    suspend fun copySelection(
        clipboard: Clipboard,
        clipEntry: ClipEntry?,
    ): Boolean {
        if (clipEntry == null) {
            clipboard.setClipEntry(null)
            return false
        }
        val result =
            runCatching { clipboard.setClipEntry(clipEntry) }.onFailure {
                if (it is CancellationException) throw it
            }
        return reportResult(result.isSuccess)
    }

    private fun reportResult(written: Boolean): Boolean {
        if (written) confirmCopied() else reportNotCopied()
        return written
    }
}

/**
 * Returns the shared [ClipboardCopier] for public text, the composable way to copy anything that is not a secret.
 * Secrets use [copySensitiveToClipboard] instead.
 */
@Composable
internal fun rememberClipboardCopier(): ClipboardCopier {
    val context = LocalContext.current
    val confirmCopied = rememberCopyConfirmation()
    val reportNotCopied = rememberTransientNoticeOf(R.string.not_copied, TransientNoticeKind.Information)
    return remember(context, confirmCopied, reportNotCopied) {
        ClipboardCopier(context, confirmCopied, reportNotCopied)
    }
}

/**
 * Routes a [SelectionContainer][androidx.compose.foundation.text.selection.SelectionContainer]'s toolbar Copy
 * through the shared [ClipboardCopier], so copying selected public text confirms like every other public copy.
 * Provide it around the container. [onCopyCompleted] runs after each confirmed copy, for example to close a dialog
 * so the Copied notice is not hidden behind it.
 */
@Composable
internal fun publicSelectionClipboard(onCopyCompleted: () -> Unit = {}): ProvidedValue<Clipboard> =
    LocalClipboard provides rememberSelectionCopyClipboard(onCopyCompleted)

/** A [SelectionCopyClipboard] over the current clipboard; [onCopyCompleted] runs after each confirmed copy. */
@Composable
internal fun rememberSelectionCopyClipboard(onCopyCompleted: () -> Unit = {}): Clipboard {
    val delegate = LocalClipboard.current
    val copier = rememberClipboardCopier()
    val latestOnCopyCompleted by rememberUpdatedState(onCopyCompleted)
    return remember(delegate, copier) {
        SelectionCopyClipboard(delegate, copier) { latestOnCopyCompleted() }
    }
}

/** Passes native selection clips, with their formatting and label, to [ClipboardCopier.copySelection]. */
internal class SelectionCopyClipboard(
    private val delegate: Clipboard,
    private val copier: ClipboardCopier,
    private val onCopyCompleted: () -> Unit,
) : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = delegate.getClipEntry()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        if (copier.copySelection(delegate, clipEntry)) onCopyCompleted()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override val nativeClipboard: ClipboardManager
        get() = delegate.nativeClipboard
}
