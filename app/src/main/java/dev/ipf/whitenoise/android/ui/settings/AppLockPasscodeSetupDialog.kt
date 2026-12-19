@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Holds both transient entries and their validation feedback for one setup dialog. */
private class PasscodeSetupFields(
    initialKind: AppLockPasscodeKind,
) {
    var kind by mutableStateOf(initialKind)
        private set
    val first = TextFieldState()
    val confirm = TextFieldState()
    var firstError by mutableStateOf<String?>(null)
        private set
    var confirmError by mutableStateOf<String?>(null)
        private set
    var saveError by mutableStateOf<String?>(null)
        private set
    var saving by mutableStateOf(false)
        private set

    /** Discards both copies of the credential when leaving the dialog or switching input type. */
    fun clear() {
        first.clearSecretText()
        confirm.clearSecretText()
    }

    /** Starts with empty fields when changing between PIN and passphrase. */
    fun select(next: AppLockPasscodeKind) {
        if (saving || kind == next) return
        kind = next
        clear()
        firstError = null
        confirmError = null
        saveError = null
    }

    /** Persists a matching pair once and keeps the dialog open if the durable write fails. */
    fun submit(
        context: Context,
        scope: CoroutineScope,
        onSave: suspend (String, AppLockPasscodeKind) -> Boolean,
        onDismiss: () -> Unit,
    ) {
        if (saving) return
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
        if (validation != null || raw != repeated) return
        saving = true
        scope.launch {
            val saved =
                try {
                    onSave(raw, kind)
                } finally {
                    saving = false
                }
            if (saved) {
                clear()
                onDismiss()
            } else {
                saveError = context.getString(R.string.app_lock_setup_save_failed)
            }
        }
    }
}

/** Collects and confirms a new app credential, clearing both fields on stop, dismissal, or disposal. */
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
    val fields = remember { PasscodeSetupFields(initialKind) }
    val dismiss: () -> Unit = {
        if (!fields.saving) {
            fields.clear()
            onDismiss()
        }
    }
    DisposableEffect(Unit) { onDispose(fields::clear) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        fields.clear()
        // A started policy write finishes in the controller even after this dialog leaves composition.
        onDismiss()
    }

    val attemptSave = { fields.submit(context, scope, onSave, onDismiss) }
    WhiteNoiseAlertDialog(
        onDismissRequest = dismiss,
        dismissEnabled = { !fields.saving },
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
                        fields = fields,
                        onSubmit = attemptSave,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !fields.saving) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            WhiteNoiseButton(
                onClick = attemptSave,
                enabled = !fields.saving && fields.first.text.isNotEmpty() && fields.confirm.text.isNotEmpty(),
                modifier = Modifier.testTag("passcode.setup.save"),
            ) { Text(stringResource(R.string.app_lock_setup_save)) }
        },
    )
}

/** Offers PIN or passphrase entry while both fields are editable. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasscodeKindPicker(fields: PasscodeSetupFields) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        val kinds = AppLockPasscodeKind.entries
        kinds.forEachIndexed { index, option ->
            SegmentedButton(
                selected = fields.kind == option,
                onClick = { fields.select(option) },
                enabled = !fields.saving,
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
}

/** Shows the paired masked fields, loss-of-access warning and any persistence error. */
@Composable
private fun AppLockPasscodeSetupBody(
    title: String,
    fields: PasscodeSetupFields,
    onSubmit: () -> Unit,
) {
    val kind = fields.kind
    val isPin = kind == AppLockPasscodeKind.Pin
    val firstLabel = if (isPin) R.string.app_lock_new_pin_label else R.string.app_lock_new_passphrase_label
    val confirmLabel = if (isPin) R.string.app_lock_confirm_pin_label else R.string.app_lock_confirm_passphrase_label
    Column(
        modifier = Modifier.fillMaxWidth().whiteNoiseVerticalScroll().testTag("passcode.setup.dialog"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        PasscodeKindPicker(fields)
        PasscodeSecureInputField(
            state = fields.first,
            kind = kind,
            label = stringResource(firstLabel),
            modifier = Modifier.fillMaxWidth().testTag("passcode.setup.first"),
            enabled = !fields.saving,
            errorMessage = fields.firstError,
            imeAction = ImeAction.Next,
        )
        PasscodeSecureInputField(
            state = fields.confirm,
            kind = kind,
            label = stringResource(confirmLabel),
            modifier = Modifier.fillMaxWidth().testTag("passcode.setup.confirm"),
            enabled = !fields.saving,
            errorMessage = fields.confirmError,
            imeAction = ImeAction.Done,
            onKeyboardAction = { onSubmit() },
        )
        WhiteNoiseCallout(
            text = stringResource(R.string.app_lock_setup_warning),
            icon = R.drawable.ic_warning,
        )
        if (fields.saving) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.app_lock_passcode_checking), style = MaterialTheme.typography.bodySmall)
            }
        }
        fields.saveError?.let {
            WhiteNoiseCallout(
                text = it,
                icon = R.drawable.ic_error,
                isError = true,
            )
        }
    }
}

/** Selects the validation message for the kind and length bounds of this credential. */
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
