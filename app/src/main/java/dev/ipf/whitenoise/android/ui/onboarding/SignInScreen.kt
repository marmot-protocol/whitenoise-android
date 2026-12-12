package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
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
    onCancelAmberRequest: (() -> Unit)? = null,
    onUseRemoteSigner: ((RemoteSignerEntry) -> Unit)? = null,
) {
    SecureSecretSurface()
    // The real onboarding owner supplies the native state; the fallback retains existing standalone callers/tests.
    val field = signInField ?: remember { SignInFieldState(identity) }
    val key = field.key
    val inputFocus = remember { FocusRequester() }
    var inputFocused by remember { mutableStateOf(false) }
    val view = LocalView.current
    val currentError by rememberUpdatedState(errorRes)
    val updateError by rememberUpdatedState(onErrorChange)
    val changed by rememberUpdatedState(onIdentityChange)
    var lastReportedKey by remember(key) { mutableStateOf(key.text.toString()) }

    /** Retire the last scan notice without clearing unrelated setup errors. */
    fun clearScanNotice() {
        if (currentError.isSignInScanNotice()) updateError(null)
    }

    /** Reports a key edit once per distinct value. */
    fun reportKeyEdit(value: String) {
        field.discardPasteForDifferentValue(value)
        if (value != lastReportedKey) {
            clearScanNotice()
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

    /** Open pairing without carrying over the previous scan warning. */
    fun startPairing(entry: RemoteSignerEntry) {
        clearScanNotice()
        onUseRemoteSigner?.invoke(entry)
    }

    /** Retire the warning before leaving for Amber. */
    fun startAmber() {
        clearScanNotice()
        onLoginWithAmber()
    }

    /** Submits the key after flushing the last edit. */
    fun submit() {
        if (busy) return
        val value = key.text.toString()
        // Flush a just-typed edit before native work; its queued observer cannot erase the resulting error or consent.
        reportKeyEdit(value)
        if (onUseRemoteSigner != null && isBunkerLink(value)) {
            startPairing(RemoteSignerEntry(value.trim(), field.clipboardPaste))
            return
        }
        clearScanNotice()
        val invalid = signInValidationError(value)
        if (invalid == null) {
            onSignInValue?.invoke(value) ?: onSignIn()
        } else {
            if (!inputFocused) inputFocus.requestFocus()
            if (invalid == currentError) {
                // An unchanged live region cannot announce the same rejected submission twice.
                @Suppress("DEPRECATION")
                view.announceForAccessibility(view.resources.getString(signInHintResource(invalid)))
            }
            onErrorChange(invalid)
        }
    }
    val back = if (busy) onSystemBackWhileBusy else onBack
    val cancelRequest = onCancelAmberRequest?.takeIf { busy && loggingInWithAmber && amberSignInStage == 1 }
    // Only Android Back doubles as Cancel. The toolbar arrow always means leaving the screen.
    BackHandler { (cancelRequest ?: back)?.invoke() }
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
                signerAvailable = onUseRemoteSigner != null || amberSignerAvailable,
                remoteSignerAvailable = onUseRemoteSigner != null,
                inputFocus = inputFocus,
                onInputFocusChanged = { inputFocused = it },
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
            onUseRemoteSigner = if (onUseRemoteSigner == null) null else ::startPairing,
            onLoginWithAmber = if (amberSignerAvailable) ::startAmber else null,
            loggingInWithAmber = loggingInWithAmber,
            amberSignInStage = amberSignInStage,
            cancelRequest = cancelRequest,
        )
    }
    if (recoveryConsentVisible && !busy) {
        SignInRecoveryDialog(identity, onRecoveryConsentConfirm, onRecoveryConsentDismiss)
    }
}

/** Only the local entry checks should return focus to the input. */
private fun signInValidationError(value: String): Int? =
    when (IdentityEntryInput.classify(value)) {
        IdentityEntryInput.Kind.Invalid -> R.string.identity_entry_error_invalid_key
        IdentityEntryInput.Kind.PublicKey -> R.string.sign_in_error_public_key
        IdentityEntryInput.Kind.EncryptedSecretKey -> R.string.sign_in_error_encrypted
        IdentityEntryInput.Kind.SecretKey -> null
    }

/** Ask before replacing an incomplete setup for the selected identity. */
@Composable
@Suppress("FunctionNaming")
private fun SignInRecoveryDialog(
    identity: String,
    onRecoveryConsentConfirm: () -> Unit,
    onRecoveryConsentDismiss: () -> Unit,
) {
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

/** Keep available signers together. An active signer's instructions stay readable while actions are disabled. */
@Composable
@Suppress("FunctionNaming")
private fun SignInOptions(
    busy: Boolean,
    onUseRemoteSigner: ((RemoteSignerEntry) -> Unit)?,
    onLoginWithAmber: (() -> Unit)?,
    loggingInWithAmber: Boolean,
    amberSignInStage: Int?,
    cancelRequest: (() -> Unit)?,
) {
    if (onUseRemoteSigner == null && onLoginWithAmber == null) return
    Column {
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
        if (onLoginWithAmber != null) {
            AmberSignInStatus(amberSignInStage.takeIf { loggingInWithAmber }, cancelRequest)
        }
    }
}

/** Keep the same polite announcement target for both stages without adding space when idle. */
@Composable
@Suppress("FunctionNaming")
private fun AmberSignInStatus(
    stage: Int?,
    cancelRequest: (() -> Unit)?,
) {
    val reveal = remember { BringIntoViewRequester() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val bottomInset = with(LocalDensity.current) { WhiteNoiseSpacing.Section.toPx() }
    LaunchedEffect(stage, size, bottomInset) {
        if (stage != null && size.height > 0) {
            // Include the page's existing bottom padding so the scroll fade clears the last line or Cancel.
            val bottom = size.height.toFloat()
            reveal.bringIntoView(Rect(0f, bottom - 1f, size.width.toFloat(), bottom + bottomInset))
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
            .bringIntoViewRequester(reveal)
            .onSizeChanged { size = it },
    ) {
        Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            if (stage != null) {
                val message =
                    if (stage == 1) R.string.amber_signin_waiting_request else R.string.amber_signin_waiting_proof
                Text(
                    stringResource(message),
                    modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (cancelRequest != null) {
            TextButton(onClick = cancelRequest, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}
