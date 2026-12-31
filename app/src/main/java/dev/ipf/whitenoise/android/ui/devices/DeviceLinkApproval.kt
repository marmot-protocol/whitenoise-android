@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.DeviceLinkChoices
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.deviceLabelFits
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val DEVICE_LINK_LABEL_TAG = "device_link.label"
internal const val DEVICE_LINK_ADD_TO_CHATS_TAG = "device_link.add_to_chats"
internal const val DEVICE_LINK_BRING_HISTORY_TAG = "device_link.bring_history"
internal const val DEVICE_LINK_SIGNER_NOTE_TAG = "device_link.signer_note"

/**
 * The step for a link request on a device already signed in. Link device and Not now are offered only while MDK
 * shows the code to compare. Every other state explains why linking is not offered or how it turned out, with a way
 * to close that answers nothing. [retryTime] renders the moment MDK will accept requests again.
 */
internal fun deviceLinkRequestStep(
    state: DeviceLinkPromptStateFfi,
    retryTime: (ULong) -> String,
): DeviceLinkStep {
    val title = R.string.link_request_title
    return when (state) {
        DeviceLinkPromptStateFfi.Preparing ->
            DeviceLinkStep(
                title,
                R.string.link_request_preparing,
                secondary = DeviceLinkAction.Close,
                inProgress = true,
            )
        is DeviceLinkPromptStateFfi.Comparing ->
            DeviceLinkStep(
                title = R.string.link_device_compare_title,
                detail = R.string.link_request_compare_detail,
                code = state.code,
                primary = DeviceLinkAction.Link,
                mismatch = DeviceLinkAction.DontMatch,
                secondary = DeviceLinkAction.DontLink,
            )
        DeviceLinkPromptStateFfi.CompetingRequests ->
            DeviceLinkStep(title, R.string.link_request_competing, secondary = DeviceLinkAction.Close)
        is DeviceLinkPromptStateFfi.RateLimited ->
            DeviceLinkStep(
                title = title,
                detail = R.string.link_request_rate_limited,
                detailArgs = listOf(retryTime(state.retryAt)),
                secondary = DeviceLinkAction.Close,
            )
        is DeviceLinkPromptStateFfi.CannotLink ->
            DeviceLinkStep(title, R.string.link_request_missing_capability, secondary = DeviceLinkAction.Close)
        DeviceLinkPromptStateFfi.UpdateNewDevice ->
            DeviceLinkStep(title, R.string.link_request_cannot_link, secondary = DeviceLinkAction.Close)
        DeviceLinkPromptStateFfi.UpdateThisDevice ->
            DeviceLinkStep(title, R.string.link_request_update_this, secondary = DeviceLinkAction.Close)
        DeviceLinkPromptStateFfi.TooManyDevices ->
            DeviceLinkStep(title, R.string.link_request_too_many, secondary = DeviceLinkAction.Close)
        DeviceLinkPromptStateFfi.Linking ->
            DeviceLinkStep(title, R.string.link_request_linking, secondary = DeviceLinkAction.Close, inProgress = true)
        DeviceLinkPromptStateFfi.Linked ->
            DeviceLinkStep(title, R.string.link_request_linked, primary = DeviceLinkAction.Done)
        is DeviceLinkPromptStateFfi.AddedElsewhere -> addedElsewhereStep(state)
        is DeviceLinkPromptStateFfi.Ended ->
            DeviceLinkStep(title, deviceLinkEndReason(state.reason), primary = DeviceLinkAction.Close)
    }
}

/** "<device> was added by <device>", or the unnamed wording when the roster lacks either name. */
private fun addedElsewhereStep(state: DeviceLinkPromptStateFfi.AddedElsewhere): DeviceLinkStep {
    val named = state.deviceLabel.isNotBlank() && state.addedByLabel.isNotBlank()
    return DeviceLinkStep(
        title = R.string.link_request_title,
        detail = if (named) R.string.link_request_added_elsewhere else R.string.link_request_added_elsewhere_unnamed,
        detailArgs = if (named) listOf(state.deviceLabel, state.addedByLabel) else emptyList(),
        primary = DeviceLinkAction.Done,
    )
}

/** Transient consent for one request, owned above the dialog so covering it cannot reset the sharing choices. */
@Stable
internal class DeviceLinkApprovalDraft(
    name: String = "",
    add: Boolean = true,
    history: Boolean = true,
) {
    val label = TextFieldState(name)
    var addToAllChats by mutableStateOf(add)
    var bringHistory by mutableStateOf(history)

    companion object {
        val Saver =
            listSaver<DeviceLinkApprovalDraft, Any>(
                save = { listOf(it.label.text.toString(), it.addToAllChats, it.bringHistory) },
                restore = { values ->
                    DeviceLinkApprovalDraft(
                        name = values[0] as String,
                        add = values[values.lastIndex - 1] as Boolean,
                        history = values.last() as Boolean,
                    )
                },
            )
    }
}

/** Retain the transient choices across activity recreation for this composition. */
@Composable
internal fun rememberApprovalDraft() =
    rememberSaveable(
        saver = DeviceLinkApprovalDraft.Saver,
        init = { DeviceLinkApprovalDraft() },
    )

/**
 * A link request as the approving device shows it. While MDK shows the code, the new device's name is on the step
 * itself, so the user sees what it will be called before linking, and an empty field shows the default it gets.
 * Both sharing choices are visible and start on, as MDK offers them. The choices stay as entered if a submission
 * fails. [onLink] receives them, They don't match calls [onMismatch], Don't link calls [onDecline], and [onClose]
 * leaves without answering.
 *
 * Link can be tapped only [DEVICE_LINK_ARM_DELAY_MS] after the code first appears. A [repeated] request offers no
 * Link at all: it warns instead, with Review devices ([onReviewDevices]) and Don't link ([onDecline]). For an
 * [externalSigner] account the step says the signer app will ask the user to approve.
 */
@Composable
@Suppress("LongParameterList") // The request's state, its three answers, leaving, and the warning's devices route.
internal fun DeviceLinkRequestContent(
    state: DeviceLinkPromptStateFfi,
    running: DeviceLinkCommand?,
    onLink: (DeviceLinkChoices) -> Unit,
    onMismatch: () -> Unit,
    onDecline: () -> Unit,
    onClose: () -> Unit,
    failureMessage: Int? = null,
    draft: DeviceLinkApprovalDraft = rememberApprovalDraft(),
    repeated: Boolean = false,
    onReviewDevices: () -> Unit = onClose,
    externalSigner: Boolean = false,
) {
    val label = draft.label
    // MDK requires a name. The approving device supplies the default, shown in the empty field.
    val placeholder = stringResource(R.string.link_request_default_label)
    val name =
        label.text
            .toString()
            .trim()
            .ifEmpty { placeholder }
    val nameFits = deviceLabelFits(name)
    val warning = repeatedLinkRequestStep(state).takeIf { repeated }
    val step = warning ?: deviceLinkRequestStep(state) { IdentityFormatter.clockTime(it) }
    var codeVisible by remember(step.code) { mutableStateOf(false) }
    val armed = rememberLinkArmed(step.code, codeVisible)
    DeviceLinkStepLayout(
        screenTitle =
            stringResource(
                if (warning == null) R.string.link_request_title else R.string.link_request_repeated_screen_title,
            ),
        step = step,
        running = running,
        onBack = onClose,
        primaryEnabled = step.primary != DeviceLinkAction.Link || (nameFits && armed),
        failureMessage = failureMessage,
        onCodeVisible = { codeVisible = true },
        closeNavigation = true,
        onAction = { action ->
            when (action) {
                DeviceLinkAction.Link -> {
                    if (nameFits && armed) {
                        onLink(DeviceLinkChoices(name, draft.addToAllChats, draft.bringHistory))
                    }
                }
                DeviceLinkAction.DontMatch -> onMismatch()
                DeviceLinkAction.NotNow, DeviceLinkAction.DontLink -> onDecline()
                DeviceLinkAction.ReviewDevices -> onReviewDevices()
                else -> onClose()
            }
        },
        content =
            if (warning == null && state is DeviceLinkPromptStateFfi.Comparing) {
                {
                    DeviceLinkSignerNote(shown = externalSigner)
                    DeviceLinkNameField(
                        label = label,
                        placeholder = placeholder,
                        tooLong = stringResource(R.string.link_request_label_too_long).takeUnless { nameFits },
                        enabled = running == null,
                    )
                    DeviceLinkSharingChoices(
                        addToAllChats = draft.addToAllChats,
                        bringHistory = draft.bringHistory,
                        enabled = running == null,
                        onAddToAllChats = { draft.addToAllChats = it },
                        onBringHistory = { draft.bringHistory = it },
                    )
                }
            } else {
                null
            },
    )
}

/**
 * The new device's name. Empty, it shows [placeholder], the name the device gets when the user enters none.
 * [tooLong] is the message for a name over MDK's limit, or null when the name fits.
 */
@Composable
private fun DeviceLinkNameField(
    label: TextFieldState,
    placeholder: String,
    tooLong: String?,
    enabled: Boolean,
) {
    WhiteNoiseTextField(
        state = label,
        enabled = enabled,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag(DEVICE_LINK_LABEL_TAG),
        label = { Text(stringResource(R.string.link_request_label)) },
        placeholder = { Text(placeholder) },
        // A name of only spaces is sent as the default, so the field empties and shows that default.
        inputTransformation = { if (length > 0 && asCharSequence().isBlank()) replace(0, length, "") },
        supportingText = tooLong?.let { message -> { Text(message) } },
        errorMessage = tooLong,
        lineLimits = TextFieldLineLimits.SingleLine,
    )
}

/** The approving user's two choices: whether the new device joins the account's chats and gets their history. */
@Composable
private fun DeviceLinkSharingChoices(
    addToAllChats: Boolean,
    bringHistory: Boolean,
    enabled: Boolean,
    onAddToAllChats: (Boolean) -> Unit,
    onBringHistory: (Boolean) -> Unit,
) {
    SettingsGroup {
        switchRow(
            "add_to_chats",
            R.string.link_request_add_to_chats,
            addToAllChats,
            onAddToAllChats,
            iconRes = R.drawable.ic_settings_chat_bubble_outline,
            explanationRes = R.string.link_request_add_to_chats_detail,
            subtitleRes = R.string.link_request_add_to_chats_detail,
            modifier = Modifier.testTag(DEVICE_LINK_ADD_TO_CHATS_TAG),
            enabled = enabled,
        )
        switchRow(
            "bring_history",
            R.string.link_request_bring_history,
            bringHistory,
            onBringHistory,
            iconRes = R.drawable.ic_history,
            explanationRes = R.string.link_request_bring_history_detail,
            subtitleRes = R.string.link_request_bring_history_detail,
            modifier = Modifier.testTag(DEVICE_LINK_BRING_HISTORY_TAG),
            enabled = enabled,
        )
    }
}

/**
 * Linking as the new device shows it, or the waiting step while MDK has not answered the start yet. For an
 * [externalSigner] account the comparison step says the signer app will ask the user to approve.
 */
@Composable
internal fun LinkThisDeviceContent(
    step: DeviceLinkStep,
    running: DeviceLinkCommand?,
    onBack: () -> Unit,
    onAction: (DeviceLinkAction) -> Unit,
    failureMessage: Int? = null,
    externalSigner: Boolean = false,
    closeNavigation: Boolean = false,
) {
    DeviceLinkStepLayout(
        screenTitle = stringResource(R.string.link_device_this_title),
        step = step,
        running = running,
        onBack = onBack,
        onAction = onAction,
        failureMessage = failureMessage,
        closeNavigation = closeNavigation,
        content =
            if (externalSigner && step.primary == DeviceLinkAction.ConfirmMatch) {
                { DeviceLinkSignerNote(shown = true) }
            } else {
                null
            },
    )
}

/**
 * Tells an external-signer account that its signer app asks for approval of what this link sends. Shown only when
 * [shown].
 */
@Composable
private fun DeviceLinkSignerNote(shown: Boolean) {
    if (!shown) return
    SettingsCallout(
        text = stringResource(R.string.link_device_signer_approves),
        modifier = Modifier.testTag(DEVICE_LINK_SIGNER_NOTE_TAG),
    )
}

/** Whether the profile [ref] signs through an external signer app, which asks the user to approve. */
internal fun WhiteNoiseAppState.signsExternally(ref: String) = accounts.any { it.label == ref && it.externalSigning }
