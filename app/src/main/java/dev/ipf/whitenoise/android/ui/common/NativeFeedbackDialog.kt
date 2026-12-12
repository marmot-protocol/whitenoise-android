package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ToastMessage

/** Keeps a native operation result visible above a full-screen window, including safe-report Copy. */
@Suppress("FunctionNaming")
@Composable
internal fun NativeFeedbackDialog(
    feedback: ToastMessage,
    onDismiss: () -> Unit,
    tagPrefix: String,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
) {
    val context = LocalContext.current
    val clipboard = rememberClipboardCopier()
    val report = feedback.diagnosticReport?.takeIf { feedback.copyable }
    WhiteNoiseAlertDialog(
        properties = DialogProperties(securePolicy = securePolicy),
        onDismissRequest = onDismiss,
        title = { Text(feedback.title.resolve(context)) },
        text = {
            feedback.detail?.let { detail ->
                CompositionLocalProvider(publicSelectionClipboard()) {
                    SelectionContainer { Text(detail.resolve(context)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("$tagPrefix-dismiss")) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton =
            report?.let { safeReport ->
                {
                    TextButton(
                        onClick = { clipboard.copy(safeReport) },
                        modifier = Modifier.testTag("$tagPrefix-copy"),
                    ) { Text(stringResource(R.string.copy)) }
                }
            },
    )
}
