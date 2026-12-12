package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityEntryInput
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSecureInputCenter
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSecureTextField
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCanOfferPaste
import dev.ipf.whitenoise.android.ui.common.withPrimaryClipForPaste
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.BunkerClipboardPaste
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.isBunkerLink
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Paste and the real CameraX scanner only fill a fully masked native field; import always needs the explicit
 * action.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun SignInKeyField(
    key: TextFieldState,
    busy: Boolean,
    errorRes: Int?,
    onIdentityChange: (String) -> Unit,
    onErrorChange: (Int?) -> Unit,
    onSubmit: () -> Unit,
    onBunkerClipboardPaste: (BunkerClipboardPaste?) -> Unit = {},
    signerAvailable: Boolean = false,
    scanRejection: MutableState<Int?> = remember(key, busy) { mutableStateOf(null) },
    scannerContent: @Composable (() -> Unit, (String) -> Unit) -> Unit = { dismiss, scan ->
        SignInQrScanner(onDismiss = dismiss, onScan = scan)
    },
) {
    var scannerSession by remember { mutableStateOf<Long?>(null) }
    var nextScannerSession by remember { mutableStateOf(0L) }
    var active by remember { mutableStateOf(true) }
    val currentBusy by rememberUpdatedState(busy)
    DisposableEffect(Unit) {
        onDispose {
            active = false
            scannerSession = null
        }
    }
    LaunchedEffect(busy) {
        if (busy) scannerSession = null
    }
    val context = LocalContext.current
    val clipboard = remember(context) { ContextCompat.getSystemService(context, ClipboardManager::class.java) }
    val canPaste = rememberClipboardCanOfferPaste(clipboard)
    // The shared identity form also accepts public keys. This field only signs in.
    val errorText =
        errorRes?.let {
            val invalidKey = it == R.string.identity_entry_error_invalid_key
            stringResource(if (invalidKey) R.string.sign_in_error_invalid_key else it)
        }

    /** Replaces the active field and reports whether the new value came from a provider paste. */
    fun replaceKey(
        value: String,
        paste: BunkerClipboardPaste? = null,
    ) {
        if (currentBusy || !active) return
        key.setTextAndPlaceCursorAtEnd(value)
        onBunkerClipboardPaste(paste)
        onIdentityChange(value)
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseSecureTextField(
            state = key,
            enabled = !busy,
            textObfuscationMode = TextObfuscationMode.Hidden,
            modifier =
                Modifier
                    .weight(1f)
                    .alignBy(WhiteNoiseSecureInputCenter)
                    .testTag("onboarding.sign_in.private_key"),
            label = { Text(stringResource(R.string.private_key)) },
            placeholder = {
                Text(
                    stringResource(R.string.onboarding_enter_private_key),
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                )
            },
            // The same mapped hint covers both paths. Only field validation marks the draft invalid.
            errorMessage = errorText.takeUnless { scanRejection.value == errorRes },
            supportingText = { SignInHint(errorText, signerAvailable) },
            trailingIcon = {
                if (!busy && (key.text.isNotEmpty() || canPaste)) {
                    if (key.text.isEmpty()) {
                        SystemPasteIconButton(
                            onPaste = {
                                clipboard.withPrimaryClipForPaste { clip ->
                                    IdentityEntryInput.pasteValue(clip.plainText(context))?.let { value ->
                                        replaceKey(value, BunkerClipboardPaste.capture(clip, value))
                                    }
                                }
                            },
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_content_paste), stringResource(R.string.paste))
                        }
                    } else {
                        IconButton(
                            onClick = { replaceKey("") },
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear))
                        }
                    }
                }
            },
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
            onKeyboardAction = { if (!busy && key.text.isNotBlank()) onSubmit() },
            containerModifier = Modifier.testTag("onboarding.sign_in.private_key_container"),
        )
        SignInScanButton(enabled = !busy) {
            if (!currentBusy && active) {
                scannerSession = ++nextScannerSession
            }
        }
    }
    val session = scannerSession
    if (session != null && !busy) {
        scannerContent(
            { if (scannerSession == session) scannerSession = null },
            { raw ->
                // Only the currently open scanner may deliver once; dismiss/reopen invalidates old callbacks.
                if (!currentBusy && active && scannerSession == session) {
                    scannerSession = null
                    // A scanned bunker link fills the field like a pasted one; Sign in then opens the remote signer.
                    val scanned = IdentityEntryInput.scannedValue(raw) ?: raw.trim().takeIf(::isBunkerLink)
                    val error = signInScanError(scanned)
                    scanRejection.value = error?.takeIf { key.text.isNotBlank() }
                    if (error != null || errorRes.isScanRejection()) onErrorChange(error)
                    if (scanned != null && error == null) replaceKey(scanned)
                }
            },
        )
    }
}

/** Center the scanner on the input surface regardless of wrapped help or error text. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming")
@Composable
private fun RowScope.SignInScanButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.extraLarge,
        modifier =
            Modifier
                .alignBy { it.measuredHeight / 2 }
                .size(WhiteNoiseButtonDefaults.TaskHeight)
                .testTag("onboarding.sign_in.scan"),
    ) {
        Icon(painterResource(R.drawable.ic_qr_code_scanner), stringResource(R.string.scan_qr_code))
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SignInQrScanner(
    onDismiss: () -> Unit,
    onScan: (String) -> Unit,
) {
    QrScannerDialog(
        onDismiss = onDismiss,
        onScan = onScan,
        permissionDetailRes = R.string.qr_private_key_permission_detail,
        allowedSensitivePayloads = setOf(SensitiveQrKind.PrivateKey, SensitiveQrKind.RemoteSignerGrant),
    )
}

/** Announce a rejected entry even when focus is on the submit button or returning from the scanner. */
@Composable
@Suppress("FunctionNaming")
private fun SignInHint(
    errorText: String?,
    signerAvailable: Boolean,
) {
    Text(
        errorText ?: stringResource(keyHelp(signerAvailable)),
        modifier = if (errorText == null) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (errorText == null) LocalContentColor.current else MaterialTheme.colorScheme.error,
    )
}

/** Mention alternative signers only when this entry point can actually open one. */
private fun keyHelp(signerAvailable: Boolean): Int =
    if (signerAvailable) {
        R.string.sign_in_secret_key_or_signer
    } else {
        R.string.sign_in_secret_key_help
    }

/** Clear a prior scan error even when re-scanning the same value produces no text edit. */
private fun Int?.isScanRejection(): Boolean =
    when (this) {
        R.string.identity_entry_error_invalid_key, R.string.sign_in_error_public_key -> true
        else -> false
    }

/** Classify the scan before replacing the draft. A public key cannot sign in. */
private fun signInScanError(scanned: String?): Int? =
    when {
        scanned == null -> R.string.identity_entry_error_invalid_key
        IdentityEntryInput.classify(scanned) == IdentityEntryInput.Kind.PublicKey -> R.string.sign_in_error_public_key
        else -> null
    }
