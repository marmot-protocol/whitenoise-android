package dev.ipf.whitenoise.android.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.updates.AppSelfUpdateState

/**
 * The failure window. Back and a tap outside call [onDismiss], which returns to idle and keeps a kept download
 * part for the next try (#5978). Only the Cancel or Close button calls [onCancel], which deletes it.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun AppSelfUpdateErrorDialog(
    state: AppSelfUpdateState.Error,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    canRemindLater: Boolean,
    onRemindLater: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        modifier = Modifier.testTag(APP_UPDATE_DIALOG_TAG),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_self_update_error_title)) },
        text = { Text(stringResource(state.messageRes)) },
        confirmButton = {
            if (state.retryable) {
                TextButton(onClick = onRetry, modifier = Modifier.testTag("appUpdate.retry")) {
                    Text(stringResource(R.string.app_self_update_retry))
                }
            }
        },
        dismissButton = {
            AppSelfUpdateCancelActions(
                onCancel,
                stringResource(if (state.retryable) R.string.cancel else R.string.close),
                canRemindLater,
                onRemindLater,
            )
        },
    )
}
