package dev.ipf.whitenoise.android.ui.common

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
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

/**
 * Writes [text] to the clipboard without any feedback; false when the system refuses the clip. Every caller chooses
 * [sensitive]: true for private chat content, which [markSensitive] hides from previews, false for public values.
 */
internal fun copyToClipboard(
    context: Context,
    label: String,
    text: String,
    sensitive: Boolean,
): Boolean =
    runCatching {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) clip.markSensitive()
        clipboard.setPrimaryClip(clip)
    }.isSuccess

/**
 * Asks Android 13 and later to hide the clip's text from the copy preview and other clipboard previews; earlier
 * releases ignore the flag. Unlike [copySensitiveToClipboard], which also removes a secret on a deadline, this is
 * for decrypted chat content the user copies to paste elsewhere, so it stays until replaced.
 */
private fun ClipData.markSensitive() {
    val extras = description.extras ?: PersistableBundle()
    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    description.extras = extras
}

/** Keep the native selection actions and restore authored emoji shortcodes at the clipboard boundary. */
@Composable
internal fun emojiFieldClipboard(enabled: Boolean): ProvidedValue<Clipboard> {
    val current = LocalClipboard.current
    val fieldClipboard = remember(current, enabled) { if (enabled) EmojiFieldClipboard(current) else current }
    return LocalClipboard provides fieldClipboard
}

// Compose's Android text menu checks the platform clipboard type before opening.
@SuppressLint("VisibleForTests")
private class EmojiFieldClipboard(
    private val clipboard: Clipboard,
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
        val canonical = visual?.let(::decodeEmojiClipboardText)
        if (data != null && canonical != null && visual != canonical) {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(data.description.label, canonical)))
        } else {
            clipboard.setClipEntry(clipEntry)
        }
    }
}

/**
 * The one way a user action copies public text or private chat content. It writes the clip and then confirms through
 * the shared Copied notice, which only older Android releases need. Secrets go through [copySensitiveToClipboard].
 */
@Stable
internal class ClipboardCopier(
    private val context: Context,
    private val confirmCopied: () -> Unit,
    private val reportNotCopied: () -> Unit,
) {
    /**
     * Copies [text]; true when the clip was written and confirmed, false when refused and Not copied was shown.
     * [sensitive] is true for chat content, so Android does not preview it, and false for public values.
     */
    fun copy(
        text: String,
        label: String = "plain text",
        sensitive: Boolean,
    ): Boolean = reportResult(copyToClipboard(context, label, text, sensitive))

    /** Keeps Compose's selection clip, including any formatting and its label; [sensitive] hides chat content. */
    suspend fun copySelection(
        clipboard: Clipboard,
        clipEntry: ClipEntry?,
        sensitive: Boolean,
    ): Boolean {
        if (clipEntry == null) {
            clipboard.setClipEntry(null)
            return false
        }
        if (sensitive) clipEntry.clipData.markSensitive()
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
    LocalClipboard provides rememberSelectionCopyClipboard(sensitive = false, onCopyCompleted = onCopyCompleted)

/**
 * The [publicSelectionClipboard] for decrypted chat content, such as message text, edit history, attachments,
 * transcripts and agent output: each copied clip is marked sensitive so Android does not preview it.
 */
@Composable
internal fun privateSelectionClipboard(onCopyCompleted: () -> Unit = {}): ProvidedValue<Clipboard> =
    LocalClipboard provides rememberSelectionCopyClipboard(sensitive = true, onCopyCompleted = onCopyCompleted)

/**
 * A [SelectionCopyClipboard] over the current clipboard; [sensitive] marks chat content and [onCopyCompleted] runs
 * after each confirmed copy.
 */
@Composable
internal fun rememberSelectionCopyClipboard(
    sensitive: Boolean,
    onCopyCompleted: () -> Unit = {},
): Clipboard {
    val delegate = LocalClipboard.current
    val copier = rememberClipboardCopier()
    val latestOnCopyCompleted by rememberUpdatedState(onCopyCompleted)
    return remember(delegate, copier, sensitive) {
        SelectionCopyClipboard(delegate, copier, sensitive) { latestOnCopyCompleted() }
    }
}

/** Passes native selection clips, with their formatting and label, to [ClipboardCopier.copySelection]. */
internal class SelectionCopyClipboard(
    private val delegate: Clipboard,
    private val copier: ClipboardCopier,
    private val sensitive: Boolean,
    private val onCopyCompleted: () -> Unit,
) : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = delegate.getClipEntry()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        if (copier.copySelection(delegate, clipEntry, sensitive)) onCopyCompleted()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override val nativeClipboard: ClipboardManager
        get() = delegate.nativeClipboard
}
