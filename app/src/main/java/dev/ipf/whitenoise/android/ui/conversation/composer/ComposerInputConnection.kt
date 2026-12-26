@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.os.Build
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.SurroundingText
import androidx.annotation.RequiresApi
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.getSelectedText
import androidx.compose.ui.text.input.getTextAfterSelection
import androidx.compose.ui.text.input.getTextBeforeSelection

/**
 * Wraps the existing Compose session with access to accepted text and command origin, and tells the keyboard that the
 * editor takes images. Compose's `TextFieldValue` field declares none, so keyboards refused every GIF and sticker.
 */
internal fun composerInputMethodRequest(
    request: PlatformTextInputMethodRequest,
    selection: ComposerImeSelection,
    imageReceiver: ComposerImageReceiver,
): PlatformTextInputMethodRequest =
    object : PlatformTextInputMethodRequest {
        override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
            val connection = request.createInputConnection(outAttributes)
            outAttributes.contentMimeTypes = ComposerImageReceiver.KEYBOARD_MIME_TYPES
            return ComposerInputConnection(connection, selection, imageReceiver)
        }
    }

/**
 * The legacy Compose connection can answer with its pre-frame snapshot after a hardware Backspace.
 * IMEs use that stale text to resume composition across the preceding separator. Read the accepted
 * composer owner directly and identify keyboard range proposals while Compose applies their batches.
 */
internal class ComposerInputConnection(
    target: InputConnection,
    private val imeSelection: ComposerImeSelection,
    private val imageReceiver: ComposerImageReceiver,
) : InputConnectionWrapper(target, false) {
    private var active = true
    private var batchDepth = 0
    private var pendingSelection: TextRange? = null

    /** Follows Compose's nesting so a queued selection is available when the outer batch drains. */
    override fun beginBatchEdit(): Boolean {
        val accepted = super.beginBatchEdit()
        if (accepted) batchDepth++
        return accepted
    }

    /** Marks the queued range only during the callback that applies the outer batch. */
    override fun endBatchEdit(): Boolean {
        if (batchDepth > 0) batchDepth--
        if (batchDepth != 0) return super.endBatchEdit()

        val selection = pendingSelection
        pendingSelection = null
        return imeSelection.dispatch(selection) { super.endBatchEdit() }
    }

    /** Forwards the IME range while preserving its origin for the composer field callback. */
    override fun setSelection(
        start: Int,
        end: Int,
    ): Boolean {
        if (!active) return false
        val selection = if (start >= 0 && end >= 0) TextRange(start, end) else null
        return if (batchDepth == 0) {
            imeSelection.dispatch(selection) { super.setSelection(start, end) }
        } else {
            super.setSelection(start, end).also { accepted -> if (accepted) pendingSelection = selection }
        }
    }

    private fun readAcceptedValue(): TextFieldValue = imeSelection.readAcceptedValue()

    override fun getTextBeforeCursor(
        length: Int,
        flags: Int,
    ): CharSequence? = if (active) readAcceptedValue().getTextBeforeSelection(length).toString() else null

    override fun getTextAfterCursor(
        length: Int,
        flags: Int,
    ): CharSequence? = if (active) readAcceptedValue().getTextAfterSelection(length).toString() else null

    override fun getSelectedText(flags: Int): CharSequence? {
        if (!active) return null
        val value = readAcceptedValue()
        return if (value.selection.collapsed) null else value.getSelectedText().toString()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    override fun getSurroundingText(
        beforeLength: Int,
        afterLength: Int,
        flags: Int,
    ): SurroundingText? {
        if (!active) return null
        val value = readAcceptedValue()
        val before = value.getTextBeforeSelection(beforeLength).toString()
        val selected = value.getSelectedText().toString()
        val after = value.getTextAfterSelection(afterLength).toString()
        return SurroundingText(
            before + selected + after,
            before.length,
            before.length + selected.length,
            value.selection.min - before.length,
        )
    }

    override fun getExtractedText(
        request: ExtractedTextRequest?,
        flags: Int,
    ): ExtractedText? {
        // Preserve Compose's registration of extracted-text monitoring for active connections.
        if (!active || super.getExtractedText(request, flags) == null) return null
        val value = readAcceptedValue()
        return ExtractedText().apply {
            text = value.text
            startOffset = 0
            partialStartOffset = -1
            partialEndOffset = value.text.length
            selectionStart = value.selection.min
            selectionEnd = value.selection.max
            this.flags = if ('\n' in value.text) 0 else ExtractedText.FLAG_SINGLE_LINE
        }
    }

    /** Hands a GIF, sticker or image chosen on the keyboard to the composer, as a paste does. */
    override fun commitContent(
        inputContentInfo: InputContentInfo,
        flags: Int,
        opts: Bundle?,
    ): Boolean = active && imageReceiver.onKeyboardContent(inputContentInfo, flags)

    override fun closeConnection() {
        active = false
        batchDepth = 0
        pendingSelection = null
        super.closeConnection()
    }
}
