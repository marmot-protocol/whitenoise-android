@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipboardManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.common.withPrimaryClipForPaste
import dev.ipf.whitenoise.android.ui.qr.AccountIdHexResolver
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Finds a friend before the account exists. A contact link or key from the paste button, Go or a scan is checked on
 * the device, and only a valid one reaches [onContact], which creates the account and opens that profile. Typing stays
 * a draft until Go. Search by name needs an
 * account to search from, so [onSearchByName] creates it first and opens New Message search.
 */
@Composable
internal fun FirstRunFindPage(
    resolve: (String) -> String?,
    onBack: () -> Unit,
    onContact: (String) -> Unit,
    onSearchByName: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = remember(context) { ContextCompat.getSystemService(context, ClipboardManager::class.java) }
    val contact = rememberTextFieldState()
    // An error belongs to the field text it was shown for, so any edit clears it.
    var invalid by rememberSaveable { mutableStateOf<Int?>(null) }
    var invalidText by rememberSaveable { mutableStateOf("") }
    var scanning by rememberSaveable { mutableStateOf(false) }

    /** Opens [raw] when it is a contact, or shows [error] for the current field text. */
    fun submit(
        raw: String,
        @StringRes error: Int,
    ) {
        val found = resolve(raw)
        if (found != null) {
            onContact(found)
        } else if (raw.isNotBlank()) {
            invalid = error
            invalidText = contact.text.toString()
        }
    }

    OnboardingPinnedActionPage(
        title = stringResource(R.string.first_run_find_people),
        onBack = onBack,
        actions = {
            TextButton(onSearchByName, Modifier.fillMaxWidth().testTag("first_run.search_by_name")) {
                FirstRunButtonLabel(R.drawable.ic_search, R.string.first_run_search_by_name)
            }
        },
    ) {
        Text(
            stringResource(R.string.first_run_find_detail),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        FirstRunContactField(
            state = contact,
            error = invalid?.takeIf { invalidText == contact.text.toString() },
            onPaste = {
                clipboard.withPrimaryClipForPaste { clip ->
                    val pasted = clip.plainText(context)?.trim().orEmpty()
                    contact.setTextAndPlaceCursorAtEnd(pasted)
                    submit(pasted, R.string.first_run_contact_invalid)
                }
            },
            onSubmit = { submit(contact.text.toString(), R.string.first_run_contact_invalid) },
        )
        WhiteNoiseOutlinedButton({ scanning = true }, Modifier.fillMaxWidth().testTag("first_run.scan")) {
            FirstRunButtonLabel(R.drawable.ic_settings_qr_code_2, R.string.scan_qr_code)
        }
    }

    if (scanning) {
        QrScannerDialog(onDismiss = { scanning = false }, onScan = { raw ->
            scanning = false
            submit(raw, R.string.error_not_white_noise_profile_qr)
        })
    }
}

/** A button's leading icon and label. */
@Composable
private fun FirstRunButtonLabel(
    @DrawableRes icon: Int,
    @StringRes label: Int,
) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
    Spacer(Modifier.width(WhiteNoiseSpacing.Related))
    Text(stringResource(label))
}

/** The contact link or key field, with a paste button and Go to submit what was typed. */
@Composable
private fun FirstRunContactField(
    state: TextFieldState,
    @StringRes error: Int?,
    onPaste: () -> Boolean,
    onSubmit: () -> Unit,
) {
    WhiteNoiseTextField(
        state = state,
        modifier = Modifier.fillMaxWidth().testTag("first_run.contact"),
        label = { Text(stringResource(R.string.first_run_contact_field)) },
        trailingIcon = {
            SystemPasteIconButton(onPaste = onPaste, modifier = Modifier.padding(horizontal = 4.dp)) {
                Icon(painterResource(R.drawable.ic_content_paste), stringResource(R.string.paste))
            }
        },
        supportingText = error?.let { { Text(stringResource(it)) } },
        errorMessage = error?.let { stringResource(it) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        onKeyboardAction = { onSubmit() },
        lineLimits = TextFieldLineLimits.SingleLine,
    )
}

/** The npub or nprofile a pasted or scanned [raw] names, decoded on the device, or null when it names no profile. */
internal fun firstRunContact(
    raw: String,
    accountIdHex: AccountIdHexResolver,
): String? =
    when (val outcome = QrScanResult.resolve(raw, QrScanUseCase.ViewProfile, accountIdHex)) {
        is QrScanOutcome.OpenProfileNpub -> outcome.npub
        is QrScanOutcome.OpenProfileNprofile -> outcome.nprofile
        QrScanOutcome.Invalid,
        is QrScanOutcome.FillRecipientQuery,
        is QrScanOutcome.BlockedSensitivePayload,
        -> null
    }
