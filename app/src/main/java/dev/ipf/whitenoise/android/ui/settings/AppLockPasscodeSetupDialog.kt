@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.PasscodeValidationError
import dev.ipf.whitenoise.android.state.validatePasscodeInput
import dev.ipf.whitenoise.android.ui.common.PasscodeSecureInputField
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import dev.ipf.whitenoise.android.ui.common.WindowSecureFlag
import dev.ipf.whitenoise.android.ui.common.clearSecretText
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import kotlinx.coroutines.launch

/**
 * Secure modal dialog for setting or changing the White Noise passcode (6+ digit PIN or 6+ char passphrase).
 *
 * Commits only after confirmation matches, validation passes, and [onSave] confirms durable persistence.
 * Clears secret input buffers on submit, dismiss, `ON_STOP`, and disposal.
 */
@Suppress("LongMethod")
@Composable
internal fun AppLockPasscodeSetupDialog(
    changing: Boolean,
    initialKind: AppLockPasscodeKind = AppLockPasscodeKind.Pin,
    onDismiss: () -> Unit,
    onSave: suspend (raw: String, kind: AppLockPasscodeKind) -> Boolean,
) {
    WindowSecureFlag()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(initialKind) }
    val first = remember { TextFieldState() }
    val confirm = remember { TextFieldState() }
    var firstError by remember { mutableStateOf<String?>(null) }
    var confirmError by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val clearAll: () -> Unit = {
        first.clearSecretText()
        confirm.clearSecretText()
    }
    DisposableEffect(Unit) { onDispose(clearAll) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        clearAll()
        if (!saving) onDismiss()
    }

    val attemptSave: () -> Unit = {
        if (!saving) {
            val raw = first.text.toString()
            val repeated = confirm.text.toString()
            val validation = validatePasscodeInput(raw, kind)
            firstError = validation?.let { context.getString(passcodeValidationErrorRes(it, kind)) }
            confirmError =
                if (validation == null && raw != repeated) {
                    context.getString(R.string.app_lock_setup_error_mismatch)
                } else {
                    null
                }
            saveError = null
            if (validation == null && raw == repeated) {
                saving = true
                scope.launch {
                    val saved =
                        try {
                            onSave(raw, kind)
                        } finally {
                            saving = false
                        }
                    if (saved) {
                        clearAll()
                        onDismiss()
                    } else {
                        saveError = context.getString(R.string.app_lock_setup_save_failed)
                    }
                }
            }
        }
    }

    WhiteNoiseAlertDialog(
        onDismissRequest = {
            if (!saving) {
                clearAll()
                onDismiss()
            }
        },
        dismissEnabled = { !saving },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false),
        modifier = Modifier.systemBarsPadding().imePadding(),
        text = {
            ProtectDialogInput { snackbar ->
                Column {
                    WhiteNoiseSnackbarHost(snackbar)
                    AppLockPasscodeSetupBody(
                        title =
                            stringResource(
                                if (changing) R.string.app_lock_change_title else R.string.app_lock_setup_title,
                            ),
                        kind = kind,
                        onKindChange = { next ->
                            if (!saving && next != kind) {
                                kind = next
                                clearAll()
                                firstError = null
                                confirmError = null
                                saveError = null
                            }
                        },
                        first = first,
                        confirm = confirm,
                        firstError = firstError,
                        confirmError = confirmError,
                        saveError = saveError,
                        saving = saving,
                        onSubmit = attemptSave,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    clearAll()
                    onDismiss()
                },
                enabled = !saving,
            ) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            WhiteNoiseButton(
                onClick = attemptSave,
                enabled = !saving && first.text.isNotEmpty() && confirm.text.isNotEmpty(),
                modifier = Modifier.testTag("passcode.setup.save"),
            ) { Text(stringResource(R.string.app_lock_setup_save)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList", "LongMethod")
@Composable
private fun AppLockPasscodeSetupBody(
    title: String,
    kind: AppLockPasscodeKind,
    onKindChange: (AppLockPasscodeKind) -> Unit,
    first: TextFieldState,
    confirm: TextFieldState,
    firstError: String?,
    confirmError: String?,
    saveError: String?,
    saving: Boolean,
    onSubmit: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .whiteNoiseVerticalScroll()
                .testTag("passcode.setup.dialog"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val kinds = AppLockPasscodeKind.entries
            kinds.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = kind == option,
                    onClick = { onKindChange(option) },
                    enabled = !saving,
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = kinds.size),
                    modifier = Modifier.testTag("passcode.setup.kind.${option.preferenceValue}"),
                ) {
                    Text(
                        stringResource(
                            if (option == AppLockPasscodeKind.Pin) {
                                R.string.app_lock_kind_pin
                            } else {
                                R.string.app_lock_kind_passphrase
                            },
                        ),
                    )
                }
            }
        }
        PasscodeSecureInputField(
            state = first,
            kind = kind,
            label =
                stringResource(
                    if (kind == AppLockPasscodeKind.Pin) {
                        R.string.app_lock_new_pin_label
                    } else {
                        R.string.app_lock_new_passphrase_label
                    },
                ),
            modifier = Modifier.fillMaxWidth().testTag("passcode.setup.first"),
            enabled = !saving,
            errorMessage = firstError,
            imeAction = ImeAction.Next,
        )
        PasscodeSecureInputField(
            state = confirm,
            kind = kind,
            label =
                stringResource(
                    if (kind == AppLockPasscodeKind.Pin) {
                        R.string.app_lock_confirm_pin_label
                    } else {
                        R.string.app_lock_confirm_passphrase_label
                    },
                ),
            modifier = Modifier.fillMaxWidth().testTag("passcode.setup.confirm"),
            enabled = !saving,
            errorMessage = confirmError,
            imeAction = ImeAction.Done,
            onKeyboardAction = { onSubmit() },
        )
        WhiteNoiseCallout(
            text = stringResource(R.string.app_lock_setup_warning),
            icon = R.drawable.ic_warning,
        )
        if (saving) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.app_lock_passcode_checking), style = MaterialTheme.typography.bodySmall)
            }
        }
        saveError?.let {
            WhiteNoiseCallout(
                text = it,
                icon = R.drawable.ic_error,
                isError = true,
            )
        }
    }
}

private fun passcodeValidationErrorRes(
    error: PasscodeValidationError,
    kind: AppLockPasscodeKind,
): Int =
    when (error) {
        PasscodeValidationError.DigitsOnlyRequired -> R.string.app_lock_setup_error_pin_digits
        PasscodeValidationError.BlankNotAllowed -> R.string.app_lock_setup_error_passphrase_blank
        PasscodeValidationError.TooShort ->
            if (kind == AppLockPasscodeKind.Pin) {
                R.string.app_lock_setup_error_pin_short
            } else {
                R.string.app_lock_setup_error_passphrase_short
            }
        PasscodeValidationError.TooLong ->
            if (kind == AppLockPasscodeKind.Pin) {
                R.string.app_lock_setup_error_pin_long
            } else {
                R.string.app_lock_setup_error_passphrase_long
            }
    }
