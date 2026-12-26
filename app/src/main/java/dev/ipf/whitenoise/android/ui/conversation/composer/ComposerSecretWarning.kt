@file:Suppress("FunctionNaming", "MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.OutgoingSecretKind
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

internal typealias ComposerAttachmentSend = (ComposerAgentPrompt, (Boolean) -> Unit) -> Unit

internal const val COMPOSER_SECRET_BANNER_TAG = "composer.secret_warning.banner"
internal const val COMPOSER_SECRET_BANNER_REMOVE_TAG = "composer.secret_warning.banner.remove"
internal const val COMPOSER_SECRET_DIALOG_REMOVE_TAG = "composer.secret_warning.dialog.remove"
internal const val COMPOSER_SECRET_DIALOG_CANCEL_TAG = "composer.secret_warning.dialog.cancel"
internal const val COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG = "composer.secret_warning.dialog.send_anyway"

/** Send attempt paused for confirmation because outgoing text contains Nostr secret key material. */
@Immutable
internal data class PendingSecretSend(
    val kind: OutgoingSecretKind,
    val onConfirm: () -> Unit,
    val onCancel: () -> Unit = {},
)

/**
 * Holds one send back until the person confirms that it may carry a private key. [ownerKey] names what is being sent,
 * so its dialog is withdrawn when that changes. Never logs or retains the matched secret text.
 */
@Stable
internal open class SecretSendConfirmation(
    internal val ownerKey: Any?,
) {
    var pendingSend by mutableStateOf<PendingSecretSend?>(null)
        private set

    /** Intercepts [text] when it contains a detected secret; otherwise invokes [onProceed] immediately. */
    fun requestSend(
        text: String,
        onProceed: () -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val kind = OutgoingSecretDetector.detect(text)
        if (kind == null) {
            onProceed()
        } else {
            holdSend(PendingSecretSend(kind = kind, onConfirm = onProceed, onCancel = onCancel))
        }
    }

    /** Asks about [pending], cancelling an earlier send that still waited for its answer. */
    fun holdSend(pending: PendingSecretSend) {
        pendingSend?.onCancel?.invoke()
        pendingSend = pending
    }

    /** Clears the pending confirmation and dispatches the intercepted send anyway. */
    fun confirmPendingSend() {
        val pending = pendingSend ?: return
        pendingSend = null
        pending.onConfirm()
    }

    /** Clears the pending confirmation without sending and notifies the cancelled caller. */
    fun dismissPendingSend() {
        val pending = pendingSend ?: return
        pendingSend = null
        pending.onCancel()
    }
}

/** Coordinates the inline composer secret warning and send-time confirmation dialog for one conversation draft. */
@Stable
internal class ComposerSecretGuard(
    ownerKey: Any?,
    private val textState: ComposerTextState,
    private val isEditing: () -> Boolean,
    private val onDraftChange: (TextFieldValue, Boolean) -> Unit,
) : SecretSendConfirmation(ownerKey) {
    /** Cancels any pending send and strips detected secret keys from the active draft. */
    fun removeKeyFromDraft() {
        dismissPendingSend()
        val current = textState.valueState.value
        val cleaned = OutgoingSecretDetector.stripSecrets(current.text)
        if (cleaned == current.text) return
        val updated = TextFieldValue(text = cleaned, selection = TextRange(cleaned.length))
        val textChanged = textState.updateValueFromUser(updated)
        if (!isEditing()) onDraftChange(updated, textChanged)
    }

    /** Wraps a composer text send callback so outgoing secrets pause for confirmation. */
    fun <T> wrapSend(send: (String, T) -> Unit): (String, T) -> Unit =
        { text, callback ->
            requestSend(text = text, onProceed = { send(text, callback) })
        }

    /** Preserves the held model through the outgoing secret confirmation. */
    fun <T> wrapComposerSend(send: (ComposerAgentPrompt, T) -> Unit): (ComposerAgentPrompt, T) -> Unit =
        { prompt, callback ->
            requestSend(text = prompt.text, onProceed = { send(prompt, callback) })
        }

    /** Wraps an attachment-caption send callback, resetting its in-flight callback on dismissal. */
    fun wrapSendAttachments(send: ComposerAttachmentSend?): ComposerAttachmentSend? =
        send?.let { delegate ->
            { prompt, onResult ->
                requestSend(
                    text = prompt.text,
                    onProceed = { delegate(prompt, onResult) },
                    onCancel = { onResult(false) },
                )
            }
        }
}

/** Remembers a conversation-scoped [ComposerSecretGuard] and cancels pending confirmations on switch. */
@Composable
internal fun rememberComposerSecretGuard(
    ownerKey: Any?,
    textState: ComposerTextState,
    isEditing: () -> Boolean,
    onDraftChange: (TextFieldValue, Boolean) -> Unit,
): ComposerSecretGuard {
    val latestIsEditing by rememberUpdatedState(isEditing)
    val latestOnDraftChange by rememberUpdatedState(onDraftChange)
    val guard =
        remember(ownerKey, textState) {
            ComposerSecretGuard(
                ownerKey = ownerKey,
                textState = textState,
                isEditing = { latestIsEditing() },
                onDraftChange = { value, changed -> latestOnDraftChange(value, changed) },
            )
        }
    DisposableEffect(guard) {
        onDispose { guard.dismissPendingSend() }
    }
    return guard
}

/** Renders the inline secret warning banner above the composer and the send confirmation dialog. */
@Composable
internal fun ComposerSecretWarningHost(
    guard: ComposerSecretGuard,
    textState: ComposerTextState,
    modifier: Modifier = Modifier,
) {
    val detectedKind by remember(textState) {
        derivedStateOf(structuralEqualityPolicy()) {
            OutgoingSecretDetector.detect(textState.valueState.value.text)
        }
    }
    detectedKind?.let { kind ->
        ComposerSecretWarningBanner(
            kind = kind,
            onRemoveKey = guard::removeKeyFromDraft,
            modifier = modifier,
        )
    }
    SecretSendConfirmationDialog(guard, onRemoveKey = guard::removeKeyFromDraft)
}

/** Asks about the send [confirmation] holds back, or shows nothing while none waits. */
@Composable
internal fun SecretSendConfirmationDialog(
    confirmation: SecretSendConfirmation,
    onRemoveKey: () -> Unit,
    @StringRes privateKeyTitleRes: Int = R.string.composer_secret_send_title_nsec,
    @StringRes encryptedKeyTitleRes: Int = R.string.composer_secret_send_title_ncryptsec,
) {
    val pending = confirmation.pendingSend ?: return
    ComposerSecretSendDialog(
        kind = pending.kind,
        ownerKey = confirmation.ownerKey,
        onRemoveKey = onRemoveKey,
        onSendAnyway = confirmation::confirmPendingSend,
        onDismiss = confirmation::dismissPendingSend,
        privateKeyTitleRes = privateKeyTitleRes,
        encryptedKeyTitleRes = encryptedKeyTitleRes,
    )
}

/** Inline warning shown above the composer whenever the active draft contains a private key. */
@Composable
internal fun ComposerSecretWarningBanner(
    kind: OutgoingSecretKind,
    onRemoveKey: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleRes =
        when (kind) {
            OutgoingSecretKind.PrivateKey -> R.string.composer_secret_banner_title_nsec
            OutgoingSecretKind.EncryptedPrivateKey -> R.string.composer_secret_banner_title_ncryptsec
        }
    val bodyRes =
        when (kind) {
            OutgoingSecretKind.PrivateKey -> R.string.composer_secret_banner_body_nsec
            OutgoingSecretKind.EncryptedPrivateKey -> R.string.composer_secret_banner_body_ncryptsec
        }
    WhiteNoiseCallout(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs)
                .testTag(COMPOSER_SECRET_BANNER_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite },
        title = stringResource(titleRes),
        text = stringResource(bodyRes),
        icon = R.drawable.ic_warning,
        isError = true,
    ) {
        val amoled = isAmoledSurfaceTheme()
        val scheme = MaterialTheme.colorScheme
        WhiteNoiseCompactButton(
            onClick = onRemoveKey,
            modifier = Modifier.testTag(COMPOSER_SECRET_BANNER_REMOVE_TAG),
            colors =
                if (amoled) {
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = scheme.surface,
                        contentColor = scheme.error,
                    )
                } else {
                    ButtonDefaults.buttonColors(
                        containerColor = scheme.error,
                        contentColor = scheme.onError,
                    )
                },
            border = if (amoled) BorderStroke(1.dp, scheme.error) else null,
        ) {
            Text(stringResource(R.string.composer_secret_remove_key))
        }
    }
}

/** High-friction confirmation dialog shown before sending text containing a detected secret key. */
@Composable
internal fun ComposerSecretSendDialog(
    kind: OutgoingSecretKind,
    ownerKey: Any?,
    onRemoveKey: () -> Unit,
    onSendAnyway: () -> Unit,
    onDismiss: () -> Unit,
    @StringRes privateKeyTitleRes: Int = R.string.composer_secret_send_title_nsec,
    @StringRes encryptedKeyTitleRes: Int = R.string.composer_secret_send_title_ncryptsec,
) {
    val titleRes =
        when (kind) {
            OutgoingSecretKind.PrivateKey -> privateKeyTitleRes
            OutgoingSecretKind.EncryptedPrivateKey -> encryptedKeyTitleRes
        }
    val bodyRes =
        when (kind) {
            OutgoingSecretKind.PrivateKey -> R.string.composer_secret_send_body_nsec
            OutgoingSecretKind.EncryptedPrivateKey -> R.string.composer_secret_send_body_ncryptsec
        }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        ownerKey = ownerKey,
        icon = {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(titleRes), Modifier.semantics { heading() }) },
        text = { Text(stringResource(bodyRes), Modifier.fadingVerticalScroll(rememberScrollState())) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                WhiteNoiseCompactButton(
                    onClick = { close(onRemoveKey) },
                    enabled = acceptsInput,
                    modifier = Modifier.testTag(COMPOSER_SECRET_DIALOG_REMOVE_TAG),
                ) {
                    Text(stringResource(R.string.composer_secret_remove_key))
                }
                TextButton(
                    onClick = dismiss,
                    enabled = acceptsInput,
                    modifier = Modifier.testTag(COMPOSER_SECRET_DIALOG_CANCEL_TAG),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                TextButton(
                    onClick = { close(onSendAnyway) },
                    enabled = acceptsInput,
                    modifier = Modifier.testTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.composer_secret_send_anyway))
                }
            }
        },
    )
}
