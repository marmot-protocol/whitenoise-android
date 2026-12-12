package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityEntryInput
import dev.ipf.whitenoise.android.ui.common.SecureSecretSurface
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerEntry
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.isBunkerLink
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop

/**
 * Secure native key entry and explicit import/Amber actions; the existing owner retains recovery and account
 * lifecycle.
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun SignInContent(
    identity: String,
    busy: Boolean,
    errorRes: Int?,
    offlineErrorVisible: Boolean = false,
    onOfflineRetry: () -> Unit = {},
    onIdentityChange: (String) -> Unit,
    onErrorChange: (Int?) -> Unit,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
    recoveryConsentVisible: Boolean = false,
    onRecoveryConsentConfirm: () -> Unit = {},
    onRecoveryConsentDismiss: () -> Unit = {},
    signInField: SignInFieldState? = null,
    amberSignerAvailable: Boolean = false,
    loggingInWithAmber: Boolean = false,
    amberSignInStage: Int? = null,
    onLoginWithAmber: () -> Unit = {},
    onSignInValue: ((String) -> Unit)? = null,
    onSystemBackWhileBusy: (() -> Unit)? = null,
    onUseRemoteSigner: ((RemoteSignerEntry) -> Unit)? = null,
) {
    SecureSecretSurface()
    // The real onboarding owner supplies the native state; the fallback retains existing standalone callers/tests.
    val field = signInField ?: remember { SignInFieldState(identity) }
    val key = field.key
    val scanRejection = field.scanRejection
    val changed by rememberUpdatedState(onIdentityChange)
    var lastReportedKey by remember(key) { mutableStateOf(key.text.toString()) }

    /** Reports a key edit once per distinct value. */
    fun reportKeyEdit(value: String) {
        field.discardPasteForDifferentValue(value)
        if (value != lastReportedKey) {
            scanRejection.value = null
            lastReportedKey = value
            changed(value)
        }
    }
    if (signInField == null) {
        LaunchedEffect(identity) {
            if (key.text.toString() != identity) field.replaceText(identity)
        }
    }
    LaunchedEffect(key) {
        snapshotFlow { key.text.toString() }.drop(1).collect { reportKeyEdit(it) }
    }
    val canSignIn = key.text.isNotBlank() && !busy

    /** Submits the key after flushing the last edit. */
    fun submit() {
        if (busy) return
        val value = key.text.toString()
        // Flush a just-typed edit before native work; its queued observer cannot erase the resulting error or consent.
        reportKeyEdit(value)
        if (onUseRemoteSigner != null && isBunkerLink(value)) {
            // Pairing can return to this draft with the same scan notice, just like the signer row.
            onUseRemoteSigner(RemoteSignerEntry(value.trim(), field.clipboardPaste))
            return
        }
        scanRejection.value = null
        when (IdentityEntryInput.classify(value)) {
            IdentityEntryInput.Kind.Invalid -> onErrorChange(R.string.identity_entry_error_invalid_key)
            IdentityEntryInput.Kind.PublicKey -> onErrorChange(R.string.sign_in_error_public_key)
            IdentityEntryInput.Kind.SecretKey,
            IdentityEntryInput.Kind.EncryptedSecretKey,
            -> {
                onSignInValue?.invoke(value) ?: onSignIn()
            }
        }
    }
    val back = if (busy) onSystemBackWhileBusy else onBack
    // A non-dismissible import still consumes Android Back while the arrow is disabled.
    BackHandler { back?.invoke() }
    OnboardingPinnedActionPage(
        title = stringResource(R.string.sign_in),
        onBack = back,
        actions = null,
        contentHorizontalPadding = 0.dp,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            SignInKeyField(
                key,
                busy,
                errorRes,
                ::reportKeyEdit,
                onErrorChange,
                ::submit,
                onBunkerClipboardPaste = { field.clipboardPaste = it },
                scanRejection = scanRejection,
                signerAvailable = onUseRemoteSigner != null || amberSignerAvailable,
            )
            WhiteNoiseButton(
                onClick = ::submit,
                enabled = canSignIn,
                loading = busy && !loggingInWithAmber,
                loadingLabel = stringResource(R.string.onboarding_signing_in),
                modifier = Modifier.fillMaxWidth().testTag("onboarding.sign_in.action"),
            ) { Text(stringResource(R.string.sign_in)) }
            if (offlineErrorVisible) OnboardingOfflineNotice(onOfflineRetry)
        }
        SignInOptions(
            busy = busy,
            onUseRemoteSigner = onUseRemoteSigner,
            onLoginWithAmber = onLoginWithAmber.takeIf { amberSignerAvailable },
            loggingInWithAmber = loggingInWithAmber,
            amberSignInStage = amberSignInStage,
        )
    }
    if (recoveryConsentVisible && !busy) {
        WhiteNoiseAlertDialog(
            ownerKey = identity,
            onDismissRequest = onRecoveryConsentDismiss,
            title = { Text(stringResource(R.string.sign_in_recovery_title)) },
            text = { Text(stringResource(R.string.sign_in_recovery_message)) },
            confirmButton = {
                TextButton(onClick = { close(onRecoveryConsentConfirm) }) {
                    Text(stringResource(R.string.sign_in_recovery_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** Keep available signers together. An active signer's instructions stay readable while actions are disabled. */
@Composable
@Suppress("FunctionNaming")
private fun SignInOptions(
    busy: Boolean,
    onUseRemoteSigner: ((RemoteSignerEntry) -> Unit)?,
    onLoginWithAmber: (() -> Unit)?,
    loggingInWithAmber: Boolean,
    amberSignInStage: Int?,
) {
    if (onUseRemoteSigner == null && onLoginWithAmber == null) return
    SettingsGroup(Modifier.padding(top = WhiteNoiseSpacing.Related)) {
        if (onUseRemoteSigner != null) {
            row("remote_signer") { context ->
                SettingsLink(
                    context,
                    stringResource(R.string.remote_signer_use),
                    onClick = { onUseRemoteSigner(RemoteSignerEntry()) },
                    enabled = !busy,
                    modifier = Modifier.testTag("onboarding.sign_in.remote_signer"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_devices) },
                )
            }
        }
        if (onLoginWithAmber != null) {
            row("amber") { context ->
                SettingsLink(
                    context,
                    stringResource(R.string.onboarding_login_with_amber),
                    onClick = onLoginWithAmber,
                    enabled = !busy,
                    busy = loggingInWithAmber,
                    modifier = Modifier.testTag("onboarding.sign_in.amber"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_key) },
                )
            }
        }
    }
    if (onLoginWithAmber != null && loggingInWithAmber && amberSignInStage != null) {
        val message =
            if (amberSignInStage == 1) R.string.amber_signin_waiting_request else R.string.amber_signin_waiting_proof
        Text(
            stringResource(message),
            modifier =
                Modifier
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
