@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.qr.AccountIdHexResolver
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/**
 * Check a submitted or scanned contact on the device. Only a valid one reaches [onContact], which creates the
 * account and opens that profile. Typing and pasting stay drafts until Go or Open profile. [onSearchByName]
 * creates the account first and opens New Message search.
 */
@Composable
internal fun FirstRunFindPage(
    resolve: suspend (String) -> String?,
    onBack: () -> Unit,
    onContact: (String) -> Unit,
    onSearchByName: () -> Unit,
    scannerContent: @Composable (() -> Unit, (String) -> Unit) -> Unit = { dismiss, scan ->
        QrScannerDialog(onDismiss = dismiss, onScan = scan)
    },
) {
    val contact = rememberTextFieldState()
    val resolveScope = rememberCoroutineScope()
    // A scan or paste warning can temporarily replace the draft hint, never its validation state.
    var notice by rememberSaveable(contact.text.toString()) { mutableStateOf<Int?>(null) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var pageActive by remember { mutableStateOf(true) }
    var resolveToken by remember { mutableLongStateOf(0L) }
    DisposableEffect(Unit) { onDispose { pageActive = false } }

    OnboardingPinnedActionPage(
        title = stringResource(R.string.first_run_find_people),
        onBack = onBack,
        actions = null,
        contentHorizontalPadding = 0.dp,
    ) {
        FindPeopleOptions(
            scanFailed = notice == R.string.error_not_white_noise_profile_qr,
            onScan = {
                notice = null
                resolveToken++
                scanning = true
            },
            onSearchByName = onSearchByName,
        )
        FirstRunContactField(
            state = contact,
            notice = notice,
            onBlocked = { notice = R.string.first_run_contact_blocked },
            openDraft = { raw, onInvalid ->
                notice = null
                val token = ++resolveToken
                resolveScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val found = resolve(raw)
                    if (!pageActive || resolveToken != token) return@launch
                    if (found != null) onContact(found) else onInvalid()
                }
            },
        )
    }

    if (scanning) {
        // Scanner disposal cancels unaccepted callbacks; accepted scans survive via pageActive + resolveToken.
        var scannerActive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { scannerActive = false } }
        scannerContent({ if (scannerActive) scanning = false }) { raw ->
            if (scannerActive && scanning) {
                scanning = false
                val token = ++resolveToken
                resolveScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val found = resolve(raw)
                    if (!pageActive || resolveToken != token) return@launch
                    if (found == null) notice = R.string.error_not_white_noise_profile_qr else onContact(found)
                }
            }
        }
    }
}

/** Put name search first. Both actions stay in place when the contact field expands. */
@Composable
private fun FindPeopleOptions(
    scanFailed: Boolean,
    onScan: () -> Unit,
    onSearchByName: () -> Unit,
) {
    Column {
        SettingsGroup {
            row("search") { context ->
                SettingsLink(
                    context,
                    stringResource(R.string.first_run_search_by_name),
                    onClick = onSearchByName,
                    modifier = Modifier.testTag("first_run.search_by_name"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_search) },
                )
            }
            row("scan") { context ->
                SettingsLink(
                    context,
                    stringResource(R.string.scan_qr_code),
                    onClick = onScan,
                    modifier = Modifier.testTag("first_run.scan"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_qr_code_2) },
                )
            }
        }
        ContactNotice(
            if (scanFailed) stringResource(R.string.error_not_white_noise_profile_qr) else null,
            Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        )
    }
}

/** Reject sign-in material before either the IME or the explicit paste action can display it. */
private fun contactInput(onBlocked: () -> Unit): InputTransformation =
    InputTransformation {
        if (SensitiveQrUriGuard.classify(asCharSequence().toString()) != null) {
            revertAllChanges()
            onBlocked()
        }
    }

/** The contact link or public key stays a draft until Go or Open profile. */
@Composable
private fun FirstRunContactField(
    state: TextFieldState,
    @StringRes notice: Int?,
    onBlocked: () -> Unit,
    openDraft: (String, onInvalid: () -> Unit) -> Unit,
) {
    var rejectedDraft by rememberSaveable(state.text.toString()) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    /** Return focus to the input before removing a rejected draft’s submit button. */
    fun submit() {
        val raw = state.text.toString()
        if (raw.isNotBlank()) {
            openDraft(raw) {
                focus.requestFocus()
                rejectedDraft = true
            }
        }
    }

    val error = if (rejectedDraft) stringResource(R.string.first_run_contact_invalid) else null
    val message = if (notice == R.string.first_run_contact_blocked) stringResource(notice) else error
    Column(
        Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin).padding(top = WhiteNoiseSpacing.Related),
    ) {
        ContactInput(state, focus, error, onBlocked, ::submit)
        ContactNotice(message, Modifier.padding(start = WhiteNoiseSpacing.CompactScreenMargin))
    }
    if (state.text.isNotBlank() && !rejectedDraft) {
        WhiteNoiseButton(
            onClick = ::submit,
            modifier =
                Modifier
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .fillMaxWidth()
                    .testTag("first_run.open_contact"),
        ) { Text(stringResource(R.string.chat_list_search_open_profile)) }
    }
}

/** Keep the announcement attached to the action that failed, even when the draft stays valid. */
@Composable
private fun ContactNotice(
    message: String?,
    modifier: Modifier,
) {
    Box(modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        if (message != null) {
            Text(
                message,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Present input, paste and clear as a single field, without persisting rejected text. */
@Composable
private fun ContactInput(
    state: TextFieldState,
    focus: FocusRequester,
    error: String?,
    onBlocked: () -> Unit,
    onSubmit: () -> Unit,
) {
    val context = LocalContext.current
    // Only the rejection event crosses the edit boundary. Never store the rejected text.
    val rejected = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val reportBlocked by rememberUpdatedState(onBlocked)
    LaunchedEffect(rejected) { rejected.collect { reportBlocked() } }
    val input = remember { contactInput { rejected.tryEmit(Unit) } }

    WhiteNoiseTextField(
        state = state,
        inputTransformation = input,
        modifier =
            Modifier
                .focusRequester(focus)
                .fillMaxWidth()
                .testTag("first_run.contact"),
        label = { Text(stringResource(R.string.first_run_contact_field)) },
        placeholder = {
            Text(
                stringResource(R.string.first_run_contact_example),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            )
        },
        trailingIcon = {
            OnboardingFieldAction(
                empty = state.text.isEmpty(),
                onClear = { state.setTextAndPlaceCursorAtEnd("") },
            ) { clip ->
                val pasted = clip.plainText(context)?.trim().orEmpty()
                if (SensitiveQrUriGuard.classify(pasted) != null) {
                    onBlocked()
                } else if (pasted.isNotEmpty()) {
                    state.setTextAndPlaceCursorAtEnd(pasted)
                }
            }
        },
        errorMessage = error,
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

/** Off-main suspending variant of [firstRunContact] for live user input and QR scans. */
internal suspend fun firstRunContactSuspend(
    raw: String,
    accountIdHex: suspend (String) -> String?,
): String? =
    when (val outcome = QrScanResult.resolveSuspend(raw, QrScanUseCase.ViewProfile, accountIdHex)) {
        is QrScanOutcome.OpenProfileNpub -> outcome.npub
        is QrScanOutcome.OpenProfileNprofile -> outcome.nprofile
        QrScanOutcome.Invalid,
        is QrScanOutcome.FillRecipientQuery,
        is QrScanOutcome.BlockedSensitivePayload,
        -> null
    }
