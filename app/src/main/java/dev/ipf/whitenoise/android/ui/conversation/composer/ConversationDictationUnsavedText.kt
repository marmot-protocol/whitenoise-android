@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.publicSelectionClipboard
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier

internal const val DICTATION_UNSAVED_TEXT_TAG = "dictation-unsaved-text"

private val UNSAVED_TEXT_MAX_HEIGHT = 240.dp

/**
 * Takes the place of Retry once the chat of these words is gone. They can reach no draft and no message any more, and
 * the one-line capsule has no room for them, so it opens them to read and to copy.
 */
@Composable
internal fun ConversationDictationUnsavedTextAction(transcript: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    IconButton(
        onClick = { open = true },
        modifier =
            Modifier
                .size(48.dp)
                .explainOnLongPress(
                    composerExplanation(
                        R.string.dictation_unsaved_show,
                        R.string.explanation_conversation_dictation_recovery_show,
                    ),
                ),
    ) {
        Icon(
            painterResource(R.drawable.ic_visibility),
            contentDescription = stringResource(R.string.dictation_unsaved_show),
        )
    }
    if (open) ConversationDictationUnsavedTextDialog(transcript, onClose = { open = false })
}

/**
 * Shows words that no chat holds. Copying closes it, so the Copied notice is not hidden, and leaves the words with the
 * capsule, where Discard is the only thing that removes them.
 */
@Composable
internal fun ConversationDictationUnsavedTextDialog(
    transcript: String,
    @StringRes explanation: Int = R.string.dictation_unsaved_text,
    onClose: () -> Unit,
) {
    val copier = rememberClipboardCopier()
    WhiteNoiseAlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.dictation_unsaved_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(explanation))
                CompositionLocalProvider(publicSelectionClipboard()) {
                    SelectionContainer(Modifier.heightIn(max = UNSAVED_TEXT_MAX_HEIGHT).fadingVerticalScroll()) {
                        Text(
                            transcript,
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.testTag(DICTATION_UNSAVED_TEXT_TAG),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (copier.copy(transcript)) dismiss() }) { Text(stringResource(R.string.copy)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
    )
}
