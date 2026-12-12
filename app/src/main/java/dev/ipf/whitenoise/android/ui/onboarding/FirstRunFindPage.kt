@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCanOfferPaste
import dev.ipf.whitenoise.android.ui.common.withPrimaryClipForPaste
import dev.ipf.whitenoise.android.ui.qr.AccountIdHexResolver
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Check a submitted or scanned contact on the device. Only a valid one reaches [onContact], which creates the
 * account and opens that profile. Typing and pasting stay drafts until Go or Open profile. [onSearchByName]
 * creates the account first and opens New Message search.
 */
@Composable
internal fun FirstRunFindPage(
    resolve: (String) -> String?,
    onBack: () -> Unit,
    onContact: (String) -> Unit,
    onSearchByName: () -> Unit,
    scannerContent: @Composable (() -> Unit, (String) -> Unit) -> Unit = { dismiss, scan ->
        QrScannerDialog(onDismiss = dismiss, onScan = scan)
    },
) {
    val contact = rememberTextFieldState()
    // An error belongs to the field text it was shown for, so any edit clears it.
    var fieldError by rememberSaveable(contact.text.toString()) { mutableStateOf<Int?>(null) }
    var scanFailed by rememberSaveable(contact.text.toString()) { mutableStateOf(false) }
    // A later scan or paste warning must not revive Open profile for a rejected draft.
    var rejectedDraft by rememberSaveable(contact.text.toString()) { mutableStateOf(false) }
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
            scanFailed = error == R.string.error_not_white_noise_profile_qr
            if (!scanFailed) {
                rejectedDraft = true
                fieldError = error
            }
        }
    }

    OnboardingPinnedActionPage(
        title = stringResource(R.string.first_run_find_people),
        onBack = onBack,
        actions = null,
        contentHorizontalPadding = 0.dp,
    ) {
        Text(
            stringResource(R.string.first_run_find_detail),
            modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        FindPeopleOptions(
            onScan = {
                scanFailed = false
                scanning = true
            },
            onSearchByName = onSearchByName,
        )
        if (scanFailed) InvalidContactScan()
        FirstRunContactField(
            state = contact,
            rejectedDraft = rejectedDraft,
            error = fieldError,
            onBlocked = {
                scanFailed = false
                fieldError = R.string.first_run_contact_blocked
            },
            onSubmit = { submit(contact.text.toString(), R.string.first_run_contact_invalid) },
        )
    }

    if (scanning) {
        // A dismissed scanner must never commit a contact after the page or scanner has reopened.
        var active by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { active = false } }
        scannerContent({ if (active) scanning = false }) { raw ->
            if (active && scanning) {
                scanning = false
                submit(raw, R.string.error_not_white_noise_profile_qr)
            }
        }
    }
}

/** A scan failure belongs to the scanner, independent of the contact the user typed. */
@Composable
private fun InvalidContactScan() {
    Text(
        stringResource(R.string.error_not_white_noise_profile_qr),
        color = MaterialTheme.colorScheme.error,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Put name search first. Both actions stay in place when the contact field expands. */
@Composable
private fun FindPeopleOptions(
    onScan: () -> Unit,
    onSearchByName: () -> Unit,
) {
    SettingsGroup(Modifier.padding(top = WhiteNoiseSpacing.Related)) {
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
    rejectedDraft: Boolean,
    @StringRes error: Int?,
    onBlocked: () -> Unit,
    onSubmit: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = remember(context) { ContextCompat.getSystemService(context, ClipboardManager::class.java) }
    val canPaste = rememberClipboardCanOfferPaste(clipboard)
    // Only the rejection event crosses the edit boundary. Never store the rejected text.
    val rejected = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val reportBlocked by rememberUpdatedState(onBlocked)
    LaunchedEffect(rejected) { rejected.collect { reportBlocked() } }
    val input = remember { contactInput { rejected.tryEmit(Unit) } }

    fun paste() =
        clipboard.withPrimaryClipForPaste { clip ->
            val pasted = clip.plainText(context)?.trim().orEmpty()
            if (SensitiveQrUriGuard.classify(pasted) != null) {
                onBlocked()
            } else if (pasted.isNotEmpty()) {
                state.setTextAndPlaceCursorAtEnd(pasted)
            }
        }

    WhiteNoiseTextField(
        state = state,
        inputTransformation = input,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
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
            val inset = Modifier.padding(horizontal = 4.dp)
            if (state.text.isNotEmpty()) {
                IconButton(onClick = { state.setTextAndPlaceCursorAtEnd("") }, modifier = inset) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear))
                }
            } else if (canPaste) {
                SystemPasteIconButton(onPaste = ::paste, modifier = inset) {
                    Icon(painterResource(R.drawable.ic_content_paste), stringResource(R.string.paste))
                }
            }
        },
        supportingText =
            error?.let { { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } },
        errorMessage = error?.let { stringResource(it) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        onKeyboardAction = { onSubmit() },
        lineLimits = TextFieldLineLimits.SingleLine,
    )
    if (state.text.isNotBlank() && !rejectedDraft) {
        WhiteNoiseButton(
            onClick = onSubmit,
            modifier =
                Modifier
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .fillMaxWidth()
                    .testTag("first_run.open_contact"),
        ) { Text(stringResource(R.string.chat_list_search_open_profile)) }
    }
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
