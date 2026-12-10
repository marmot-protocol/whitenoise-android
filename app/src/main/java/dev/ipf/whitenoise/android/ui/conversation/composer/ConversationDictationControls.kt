@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.canContinueDictation
import dev.ipf.whitenoise.android.audio.continueDictation
import dev.ipf.whitenoise.android.audio.followUpAwaitingPrevious
import dev.ipf.whitenoise.android.audio.requiresCompletionControls
import dev.ipf.whitenoise.android.audio.speechProviderInstallation
import dev.ipf.whitenoise.android.audio.supportsFollowUpCapture
import dev.ipf.whitenoise.android.state.ConversationDictationPreferences
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import dev.ipf.whitenoise.android.ui.common.SlotIconButton
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.settleControlMorph

internal const val COMPOSER_DICTATION_STRIP_TAG = "composer-dictation-strip"
internal const val COMPOSER_DICTATION_COMPACT_ACTIONS_TAG = "composer-dictation-compact-actions"
internal const val APP_DICTATION_CONTROL_TAG = "app-dictation-control"
internal const val DICTATION_LISTENING_INDICATOR_TAG = "dictation-listening-indicator"
internal const val DICTATION_PROGRESS_TAG = "dictation-progress"

/** The leading listening or Continue slot followed by three full-size command slots. */
internal val DICTATION_ACTIVE_ACTIONS_WIDTH = ComposerShortcutPitch * 4
internal const val DICTATION_ACTIONS_RESIZE_MILLIS = 200
internal val DICTATION_LISTENING_PULSE_WIDTH = 24.dp

/**
 * Controller facts the dictation commands paint from. The floating capsule's exit freezes them
 * with its state, so the closing capsule cannot restyle or resize while it shrinks away.
 */
internal data class DictationControlFacts(
    val captureInProgress: Boolean,
    val deliveryInProgress: Boolean,
    val completionActionsEnabled: Boolean,
    val processingDeliveryMode: ConversationDictationDeliveryMode?,
    val recoveryHandedToComposer: Boolean,
    /** The previous dictation is still being transcribed and another recording may start beside it. */
    val continueAvailable: Boolean = false,
    /** A follow-up owns these commands while the previous dictation is still being transcribed. */
    val previousPending: Boolean = false,
    val keepsLeadingSlot: Boolean = false,
) {
    val reservesLeadingSlot: Boolean get() = captureInProgress || continueAvailable || keepsLeadingSlot
}

internal val ConversationDictationController.controlFacts: DictationControlFacts
    get() =
        DictationControlFacts(
            captureInProgress = captureInProgress,
            // Cancel, Paste and Send belong to a follow-up while one exists, whatever the previous send is doing.
            deliveryInProgress = deliveryInProgress && followUp.pending == null,
            completionActionsEnabled = completionActionsEnabled,
            processingDeliveryMode = processingDeliveryMode,
            recoveryHandedToComposer = recoveryHandedToComposer,
            continueAvailable = canContinueDictation,
            previousPending = followUpAwaitingPrevious,
            keepsLeadingSlot = supportsFollowUpCapture,
        )

/** The composer reserves the same width as the compact controls. */
internal val ConversationDictationController.reservesLeadingSlot: Boolean
    get() = controlFacts.reservesLeadingSlot

/** Floating app-root control used while the immutable dictation origin is not visible. */
@Composable
internal fun ConversationDictationPersistentControl(
    state: ConversationDictationState,
    controller: ConversationDictationController,
    modifier: Modifier = Modifier,
    facts: DictationControlFacts = controller.controlFacts,
    embedded: Boolean = false,
    chromeVisibility: () -> Float = { if (embedded) 0f else 1f },
    movingChromeSize: () -> Size? = { null },
    actionColors: AccountActionColors = accountActionColors(appState = null),
) {
    if (!state.requiresCompletionControls(facts.recoveryHandedToComposer)) return
    val status =
        if (facts.deliveryInProgress) {
            stringResource(R.string.message_status_pending)
        } else {
            dictationStatusLabel(state, facts.captureInProgress)
        }
    val fill = MaterialTheme.colorScheme.surfaceContainerHigh
    val border = MaterialTheme.colorScheme.outlineVariant
    val contentColor = contentColorFor(if (embedded) Color.Transparent else fill)
    Box(
        modifier =
            modifier
                .testTag(if (embedded) "composer-dictation-shell-control" else APP_DICTATION_CONTROL_TAG)
                .persistentDictationChrome(fill, border, status, chromeVisibility, movingChromeSize),
    ) {
        Layout(
            content = {
                // Match Material Surface foreground inheritance without adding another painted container.
                CompositionLocalProvider(LocalContentColor provides contentColor) {
                    // This fixed recovery explanation is not a transcript. Retain its composition while
                    // changing owners so the shared clock can reveal it without replacing the commands.
                    if (state is ConversationDictationState.Failed) {
                        Text(
                            text = status,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier =
                                Modifier
                                    .padding(start = 12.dp)
                                    .graphicsLayer { alpha = chromeVisibility().coerceIn(0f, 1f) }
                                    .then(if (embedded) Modifier.clearAndSetSemantics {} else Modifier),
                        )
                    }
                    ConversationDictationCompactActions(
                        state = state,
                        controller = controller,
                        facts = facts,
                        actionColors = actionColors,
                    )
                }
            },
        ) { measurables, constraints ->
            measurePersistentDictation(measurables, constraints, embedded)
        }
    }
}

/** Compact Cancel/Paste/Send controls shared by the origin composer and floating capsule. */
@Composable
internal fun ConversationDictationCompactActions(
    state: ConversationDictationState,
    controller: ConversationDictationController,
    modifier: Modifier = Modifier,
    facts: DictationControlFacts = controller.controlFacts,
    actionColors: AccountActionColors = accountActionColors(appState = null),
) {
    if (!state.requiresCompletionControls(facts.recoveryHandedToComposer)) return
    val status =
        if (facts.deliveryInProgress) {
            stringResource(R.string.message_status_pending)
        } else {
            dictationStatusLabel(state, facts.captureInProgress)
        }

    // Caller-owned capture keeps its width while the leading icon changes; read width in layout, never composition.
    val motion = rememberSystemAnimationsEnabled()
    val widthState =
        animateDpAsState(
            targetValue = state.compactActionsWidth(facts.reservesLeadingSlot),
            animationSpec = if (motion) tween(DICTATION_ACTIONS_RESIZE_MILLIS) else snap(),
            label = "dictation actions width",
        )
    Box(
        modifier =
            modifier
                .layout { measurable, constraints ->
                    val widthPx = widthState.value.roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                    val placeable = measurable.measure(constraints.copy(minWidth = widthPx, maxWidth = widthPx))
                    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                }.testTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG)
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    stateDescription = status
                },
    ) {
        Crossfade(
            targetState = state.hasActiveRecognitionActions,
            animationSpec = voiceTween(open = false),
            label = "dictation actions mode",
        ) { activeRecognition ->
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                if (activeRecognition) {
                    ConversationDictationActiveActions(controller, facts, actionColors)
                } else {
                    ConversationDictationPrimaryAction(
                        state = state,
                        controller = controller,
                        status = status,
                    )
                    ConversationDictationDismissAction(state, controller)
                }
            }
        }
    }
}

private val ConversationDictationState.hasActiveRecognitionActions: Boolean
    get() =
        this is ConversationDictationState.Starting ||
            this is ConversationDictationState.Listening ||
            this is ConversationDictationState.Processing

/** Reserves one full target per shown command, including the optional Continue slot. */
internal fun ConversationDictationState.compactActionsWidth(reservesLeadingSlot: Boolean) =
    when {
        !hasActiveRecognitionActions -> 96.dp
        reservesLeadingSlot -> DICTATION_ACTIVE_ACTIONS_WIDTH
        else -> DICTATION_ACTIVE_ACTIONS_WIDTH - ComposerShortcutPitch
    }

/**
 * Keeps all three explicit outcomes visible for the lifetime of app-owned recognition.
 */
@Composable
private fun ConversationDictationActiveActions(
    controller: ConversationDictationController,
    facts: DictationControlFacts,
    actionColors: AccountActionColors,
) {
    ConversationDictationLeadingActions(controller, facts)
    SlotIconButton(
        onClick = settleControlMorph(controller::cancel),
        enabled = !facts.deliveryInProgress,
        modifier =
            Modifier
                .width(ComposerShortcutPitch)
                .height(ComposerShortcutTarget)
                .explainOnLongPress(
                    composerExplanation(
                        R.string.cancel,
                        R.string.explanation_conversation_dictation_cancel,
                    ),
                ),
    ) {
        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.cancel))
    }
    ConversationDictationPasteAction(controller, facts)
    ConversationDictationSendAction(controller, facts, actionColors)
}

/** Sends the dictated transcript and crossfades smoothly into a reduced-motion-aware ring while sending. */
@Composable
private fun ConversationDictationSendAction(
    controller: ConversationDictationController,
    facts: DictationControlFacts,
    actionColors: AccountActionColors,
) {
    val sendLabel = stringResource(R.string.send)
    val sendExplanation = composerExplanation(R.string.send, R.string.explanation_conversation_dictation_send)
    val sending = facts.processingDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
    Crossfade(
        targetState = sending,
        animationSpec = voiceTween(open = false),
        label = "dictation send action",
    ) { isSending ->
        if (isSending) {
            SlotIconButton(
                onClick = settleControlMorph(controller::send),
                enabled = facts.completionActionsEnabled,
                modifier =
                    Modifier
                        .width(ComposerShortcutPitch)
                        .height(ComposerShortcutTarget)
                        .explainOnLongPress(sendExplanation)
                        .semantics {
                            contentDescription = sendLabel
                            selected = true
                            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                        },
            ) {
                VoiceSendingIndicator(
                    size = 22.dp,
                    strokeWidth = 2.dp,
                    modifier = Modifier.testTag(DICTATION_PROGRESS_TAG).clearAndSetSemantics {},
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            // The same disc the composer sends with: sending a dictation is sending a message, and the
            // two should not look like different actions.
            ComposerActionDisc(
                onClick = settleControlMorph(controller::send),
                containerColor = actionColors.container,
                contentColor = actionColors.content,
                description = sendLabel,
                icon = R.drawable.ic_arrow_upward,
                enabled = facts.completionActionsEnabled,
                modifier = Modifier.explainOnLongPress(sendExplanation).semantics { selected = false },
                // Keep commands adjacent while retaining Material minimum touch expansion.
                width = ComposerShortcutPitch,
            )
        }
    }
}

/** Pastes the owned transcript and crossfades into progress while that completion action is processing. */
@Composable
private fun ConversationDictationPasteAction(
    controller: ConversationDictationController,
    facts: DictationControlFacts,
) {
    val pasteLabel = stringResource(R.string.paste_dictation_transcript)
    val pasting = facts.processingDeliveryMode == ConversationDictationDeliveryMode.PasteIntoDraft
    SlotIconButton(
        onClick = settleControlMorph(controller::paste),
        enabled = facts.completionActionsEnabled,
        modifier =
            Modifier
                .width(ComposerShortcutPitch)
                .height(ComposerShortcutTarget)
                .explainOnLongPress(
                    composerExplanation(
                        R.string.paste_dictation_transcript,
                        R.string.explanation_conversation_dictation_paste,
                    ),
                ).semantics {
                    contentDescription = pasteLabel
                    selected = pasting
                    if (pasting) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                },
    ) {
        Crossfade(
            targetState = pasting,
            animationSpec = voiceTween(open = false),
            label = "dictation paste action",
        ) { isPasting ->
            if (isPasting) {
                VoiceSendingIndicator(
                    size = 22.dp,
                    strokeWidth = 2.dp,
                    modifier = Modifier.testTag(DICTATION_PROGRESS_TAG).clearAndSetSemantics {},
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null)
            }
        }
    }
}

/** Shows recovery or progress in the first compact action slot. */
@Composable
private fun ConversationDictationPrimaryAction(
    state: ConversationDictationState,
    controller: ConversationDictationController,
    status: String,
) {
    when (state) {
        is ConversationDictationState.Failed ->
            if (state.reason != ConversationDictationFailure.DeliveryUnknown) {
                ConversationDictationFailureAction(state, controller)
            }
        else ->
            Box(Modifier.size(ComposerShortcutTarget), contentAlignment = Alignment.Center) {
                VoiceSendingIndicator(
                    size = 20.dp,
                    strokeWidth = 2.dp,
                    modifier = Modifier.semantics { contentDescription = status },
                    color = MaterialTheme.colorScheme.primary,
                )
            }
    }
}

/** Keeps terminal discard/dismiss semantics separate from active-session cancellation. */
@Composable
private fun ConversationDictationDismissAction(
    state: ConversationDictationState,
    controller: ConversationDictationController,
) {
    val onClick =
        when (state) {
            is ConversationDictationState.Failed -> controller::dismissFailure
            else -> controller::cancel
        }
    val label =
        when (state) {
            is ConversationDictationState.Failed -> R.string.dismiss
            else -> R.string.dictation_cancel
        }
    SlotIconButton(
        onClick = settleControlMorph(onClick),
        modifier = Modifier.width(ComposerShortcutPitch).height(ComposerShortcutTarget),
    ) {
        Icon(
            painterResource(R.drawable.ic_close),
            contentDescription = stringResource(label),
        )
    }
}

/**
 * Maps controller phases to concise, localized live-region announcements.
 *
 * The Failed label is the control's persistent state, kept beside Cancel, Paste and Send with the retained
 * transcript until it is dismissed or acted on. A blocked send also raises one temporary banner at the top of the
 * owning screen through the controller's `onSendBlocked`, that banner is the notification of the event and times
 * out, this label is the recovery state, so the two are one event with its notice and its control, not a duplicate
 * presentation (#3312, manual case CON-034).
 */
@Composable
private fun dictationStatusLabel(
    state: ConversationDictationState,
    captureInProgress: Boolean,
): String =
    when (state) {
        is ConversationDictationState.ProviderSelectionRequired,
        is ConversationDictationState.DisclosureRequired,
        is ConversationDictationState.PermissionRequired,
        -> stringResource(R.string.dictation_preparing)
        is ConversationDictationState.CheckingProvider -> stringResource(R.string.dictation_checking_service)
        is ConversationDictationState.ProviderActivityRequired -> stringResource(R.string.dictation_opening_service)
        is ConversationDictationState.ProviderActivityActive -> stringResource(R.string.dictation_service_open)
        is ConversationDictationState.Starting -> stringResource(R.string.dictation_starting)
        is ConversationDictationState.Listening -> stringResource(R.string.dictation_listening)
        is ConversationDictationState.Processing ->
            stringResource(
                if (captureInProgress) R.string.dictation_listening else R.string.dictation_processing,
            )
        is ConversationDictationState.Failed -> {
            val failureLabel = dictationFailureLabel(state.cause ?: state.reason)
            if (state.reason == ConversationDictationFailure.SendBlocked && state.cause != null) {
                "${stringResource(R.string.dictation_send_blocked)} · $failureLabel"
            } else {
                failureLabel
            }
        }
        is ConversationDictationState.Idle -> ""
    }

/**
 * Maps terminal recognition failures to actionable, localized status text.
 *
 * NoSpeech and NoMatch share "No speech was recognized"; the label does not claim the PCM was silent.
 * Their internal distinction controls retry policy and diagnostics without changing recovery copy.
 */
@Composable
@Suppress("CyclomaticComplexMethod") // Exhaustive enum-to-resource mapping is intentionally flat.
internal fun dictationFailureLabel(reason: ConversationDictationFailure): String {
    val context = LocalContext.current
    // OSTT advice applies only when OSTT is the provider in use; another chosen provider gets generic copy.
    val chosenPackage = ConversationDictationPreferences(context).current().providerSelection?.packageName
    val providerUnavailable =
        when {
            chosenPackage != null && chosenPackage != OFFLINE_SPEECH_TO_TEXT_PACKAGE ->
                R.string.dictation_provider_unavailable
            context.packageManager.speechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_PACKAGE) == null ->
                R.string.dictation_provider_missing
            else -> R.string.dictation_provider_setup_needed
        }
    return stringResource(
        when (reason) {
            ConversationDictationFailure.ProviderUnavailable -> providerUnavailable
            ConversationDictationFailure.ProviderAccessRejected -> R.string.dictation_provider_access_rejected
            ConversationDictationFailure.PermissionDenied -> R.string.dictation_permission_denied
            ConversationDictationFailure.PermissionPermanentlyDenied -> R.string.dictation_permission_denied_permanently
            ConversationDictationFailure.MicrophoneMuted -> R.string.dictation_microphone_muted
            ConversationDictationFailure.MicrophoneInUse -> R.string.dictation_microphone_in_use
            ConversationDictationFailure.AudioFocusUnavailable -> R.string.dictation_audio_focus_unavailable
            ConversationDictationFailure.Interrupted -> R.string.dictation_interrupted
            ConversationDictationFailure.NoSpeech,
            ConversationDictationFailure.NoMatch,
            -> R.string.dictation_no_speech
            ConversationDictationFailure.Network -> R.string.dictation_network_error
            ConversationDictationFailure.ProviderDisconnected -> R.string.dictation_failed
            ConversationDictationFailure.RecognizerBusy -> R.string.dictation_recognizer_busy
            ConversationDictationFailure.AudioBufferFull -> R.string.dictation_audio_buffer_full
            ConversationDictationFailure.TimedOut -> R.string.dictation_timed_out
            ConversationDictationFailure.SendBlocked -> R.string.dictation_send_blocked
            ConversationDictationFailure.DeliveryUnknown -> R.string.delivery_not_confirmed
            ConversationDictationFailure.Unknown -> R.string.dictation_failed
            ConversationDictationFailure.DraftWriteDeferred -> R.string.dictation_waiting_for_unlock
            ConversationDictationFailure.DraftWriteRefused -> R.string.toast_draft_save_failed
        },
    )
}

/** Keeps Continue and the passive listening pulse centered in the same leading slot. */
@Composable
private fun ConversationDictationLeadingActions(
    controller: ConversationDictationController,
    facts: DictationControlFacts,
) {
    val slot = if (facts.keepsLeadingSlot) Modifier.width(ComposerShortcutPitch) else Modifier
    Box(slot, contentAlignment = Alignment.Center) {
        ConversationDictationListeningSlot(
            visible = facts.captureInProgress,
            previousPending = facts.previousPending,
            resize = !facts.keepsLeadingSlot,
        )
        ConversationDictationContinueSlot(facts.continueAvailable) { controller.continueDictation() }
    }
}
