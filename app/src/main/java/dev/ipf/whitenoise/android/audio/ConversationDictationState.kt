package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.ORDINARY_SILENCE_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PERMISSION_RETRY_DELAY_MILLIS

internal data class ConversationDictationTarget(
    val accountRef: String,
    val groupIdHex: String,
    val capturedDraft: TextFieldValue,
    val capturedDraftRevision: Long,
    val mode: ConversationDictationMode,
    val replyToMessageIdHex: String? = null,
    val finishAfterSilenceMillis: Long? = null,
    val silenceDeliveryMode: ConversationDictationDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
    val pauseOtherAudio: Boolean = true,
    val outgoingTranslation: ConversationDictationTranslationChoice? = null,
) {
    /** Compares the stable account and group identifiers without changing the captured target. */
    fun matchesConversation(
        accountRef: String,
        groupIdHex: String,
    ): Boolean =
        this.accountRef.equals(accountRef, ignoreCase = true) &&
            this.groupIdHex.equals(groupIdHex, ignoreCase = true)

    /** A fresh in-app retry uses the current origin choice, including an explicit toggle off. */
    fun retryTranslation(binding: ConversationDictationTranslationBinding?): ConversationDictationTranslationChoice? {
        val origin = binding?.takeIf { mode == ConversationDictationMode.InApp && it.matches(this) }
        return if (origin == null) outgoingTranslation else origin.resolve()?.choice
    }
}

/** A non-null choice requires translation, even while the target language is unset. */
internal data class ConversationDictationTranslationChoice(
    val target: String?,
)

internal class ConversationDictationTranslationBinding(
    val key: ConversationDictationKey,
    val resolve: () -> ConversationDictationTranslation?,
) {
    /** Match the conversation that owns the captured translation choice. */
    fun matches(target: ConversationDictationTarget) = target.matchesConversation(key.accountRef, key.groupIdHex)
}

internal class ConversationDictationTranslation(
    val choice: ConversationDictationTranslationChoice,
    val currentEpoch: () -> Long?,
    val translate: suspend (String) -> String?,
)

internal enum class ConversationDictationMode {
    InApp,
    ProviderActivity,
}

internal enum class ConversationDictationDeliveryMode {
    PasteIntoDraft,
    SendOnFinish,
}

/** Separates an authoritative removal from a probe that could not establish membership. */
internal enum class ConversationDictationTargetValidation {
    Available,
    DefinitelyRemoved,
    Indeterminate,
}

internal data class ConversationDictationDraftSnapshot(
    val value: TextFieldValue,
    val revision: Long,
)

/** Immutable auto-send request that the app must compare with the origin draft again at commit time. */
internal data class ConversationDictationSendRequest(
    val accountRef: String,
    val groupIdHex: String,
    val expectedDraftRevision: Long,
    val expectedDraftText: String,
    val payload: String,
    val replyToMessageIdHex: String? = null,
    /** Called under the origin commit lock immediately before dispatch; false cancels an uncommitted send. */
    val beginDispatch: () -> Boolean = { true },
    /** Releases a successful claim when a fresh ownership check rejects the request before transport. */
    val onDispatchRejectedBeforeTransport: () -> Unit = {},
    /** Called after the send is visibly pending or natively accepted, when dictation UI can release ownership. */
    val onPendingShown: () -> Unit = {},
    /** Reports durable acceptance or definite rejection from the text transport, even after handoff. */
    val onTextSendSettled: (durablyAccepted: Boolean) -> Unit = {},
)

internal enum class ConversationDictationFailure {
    ProviderUnavailable,
    ProviderAccessRejected,
    PermissionDenied,
    PermissionPermanentlyDenied,
    MicrophoneMuted,
    MicrophoneInUse,
    AudioFocusUnavailable,
    Interrupted,
    NoSpeech,
    NoMatch,
    Network,
    ProviderDisconnected,
    RecognizerBusy,
    AudioBufferFull,
    TimedOut,
    DeliveryUnknown,
    SendBlocked,
    Unknown,
    DraftWriteDeferred,
    DraftWriteRefused,
}

/** The enabled external-media policy cannot be honored, so capture must not begin. */
internal class ConversationDictationAudioFocusDenied : RuntimeException()

/** PII-free provider readiness phases emitted for local diagnostics and tests. */
internal enum class ConversationDictationReadinessPhase {
    CheckingService,
    ServiceReady,
    ProviderUnavailable,
    TimedOut,
    Cancelled,
    LaunchingProvider,
}

internal data class ConversationDictationReadinessEvent(
    val phase: ConversationDictationReadinessPhase,
    val elapsedMillis: Long,
)

internal sealed interface ConversationDictationState {
    val sessionId: Long?
    val target: ConversationDictationTarget?

    data object Idle : ConversationDictationState {
        override val sessionId: Long? = null
        override val target: ConversationDictationTarget? = null
    }

    /** Choosing or dismissing a provider never captures audio or changes the captured draft. */
    data class ProviderSelectionRequired(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    data class DisclosureRequired(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
        val usesOfflineSpeechToText: Boolean = false,
        val disclosureIdentity: DictationDisclosureIdentity? = null,
    ) : ConversationDictationState

    data class PermissionRequired(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    data class Starting(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    /** A bounded, microphone-free availability check for the provider Activity. */
    data class CheckingProvider(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
        val startedAtElapsedMillis: Long,
    ) : ConversationDictationState

    data class Listening(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
        val startedAtElapsedMillis: Long,
    ) : ConversationDictationState

    data class Processing(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    /** The provider-owned recognition Activity is queued for launch. */
    data class ProviderActivityRequired(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    /** The provider-owned recognition Activity has been launched. */
    data class ProviderActivityActive(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
    ) : ConversationDictationState

    data class Failed(
        override val sessionId: Long,
        override val target: ConversationDictationTarget,
        val reason: ConversationDictationFailure,
        val retainedTranscript: String? = null,
        val cause: ConversationDictationFailure? = null,
        val recognitionIncomplete: Boolean = false,
        val draftRecovered: Boolean = false,
        val draftSuperseded: Boolean = false,
    ) : ConversationDictationState
}

/** Saved or submitted recovery leaves the ordinary composer in control, including during audio Retry. */
internal fun ConversationDictationState.requiresCompletionControls(recoveryHandedToComposer: Boolean = false): Boolean =
    this !is ConversationDictationState.Idle && !recoveryHandedToComposer

/** Keeps manual dictation alive through silence while bounding broken automatic sessions. */
internal fun ConversationDictationController.restartAfterNoSpeech(
    sessionId: Long,
    target: ConversationDictationTarget,
    readyAtElapsedMillis: Long?,
) {
    val readyDurationMillis = readyAtElapsedMillis?.let { elapsedRealtime() - it }
    val manualNoSpeech =
        target.finishAfterSilenceMillis == null &&
            unresolvedRecognitionFailure?.isEmptyRecognition == true
    val ordinarySilence = readyDurationMillis != null && readyDurationMillis >= ORDINARY_SILENCE_MILLIS
    // Manual completion keeps the logical session alive through rapid provider empty finals.
    val rapid = !manualNoSpeech && !ordinarySilence
    val maxRapidEmpty = ConversationDictationController.MAX_CONSECUTIVE_RAPID_EMPTY_GENERATIONS
    if (restart.noteNoSpeech(rapid, maxRapidEmpty)) {
        failOrRetainTranscript(
            sessionId,
            target,
            unresolvedRecognitionFailure ?: ConversationDictationFailure.NoSpeech,
        )
        return
    }
    scheduleRestart(sessionId, target, GENERATION_RESTART_DELAY_MILLIS, "no_speech")
}

/** Retries one code-9 denial only after fresh native-mode safety checks. */
internal fun ConversationDictationController.recoverPermissionFailure(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (!verifyRestartPreconditions(sessionId, target)) return
    unresolvedRecognitionFailure = ConversationDictationFailure.ProviderAccessRejected
    if (!restart.takePermissionRetry()) {
        // A service that keeps rejecting an otherwise granted caller cannot serve app-owned
        // capture. Report it here instead of opening the provider's own recognition UI; the
        // failure action offers voice-input settings, which is where a selectable service is
        // chosen, and the composer keeps its own controls throughout.
        failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderAccessRejected)
        return
    }
    scheduleRestart(sessionId, target, PERMISSION_RETRY_DELAY_MILLIS, "permission")
}

/** Rechecks target availability, provider availability, and microphone access before a restart. */
@Suppress("ReturnCount") // Each revocable precondition fails closed before reacquiring capture.
private fun ConversationDictationController.verifyRestartPreconditions(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val targetStillAvailable =
        try {
            targetAvailable(target, allowDetachedReply = true)
        } catch (_: RuntimeException) {
            if (state.sessionId == sessionId) {
                failOrRetainTranscript(sessionId, target, ConversationDictationFailure.Unknown)
            }
            return false
        }
    if (state.sessionId != sessionId || finishRequested) return false
    if (!targetStillAvailable) {
        abortSessionPreservingTranscript("target_unavailable")
        return false
    }
    val failure =
        try {
            if (!platform.recognitionAvailable()) {
                ConversationDictationFailure.ProviderUnavailable
            } else {
                recognitionPermissionFailure().takeUnless {
                    it == ConversationDictationFailure.ProviderAccessRejected
                }
            }
        } catch (_: RuntimeException) {
            ConversationDictationFailure.Unknown
        }
    if (state.sessionId != sessionId || finishRequested) return false
    if (failure != null) {
        failOrRetainTranscript(sessionId, target, failure)
        return false
    }
    return true
}

/** A provider's code 9 does not mean White Noise lacks its own microphone grant. */
internal fun ConversationDictationController.recognitionPermissionFailure(): ConversationDictationFailure =
    try {
        when (platform.microphoneAccess()) {
            ConversationDictationMicrophoneAccess.Granted -> ConversationDictationFailure.ProviderAccessRejected
            ConversationDictationMicrophoneAccess.RuntimePermissionRequired ->
                ConversationDictationFailure.PermissionDenied
            ConversationDictationMicrophoneAccess.AppOpDenied ->
                ConversationDictationFailure.PermissionPermanentlyDenied
            ConversationDictationMicrophoneAccess.MicrophoneMuted -> ConversationDictationFailure.MicrophoneMuted
        }
    } catch (_: RuntimeException) {
        ConversationDictationFailure.Unknown
    }

/** Retries provider disconnects with one logical-session-wide bounded backoff budget. */
internal fun ConversationDictationController.recoverProviderDisconnect(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val disconnectDelays = ConversationDictationController.PROVIDER_DISCONNECT_RETRY_DELAYS_MILLIS
    val delayMillis = restart.nextDisconnectDelay(disconnectDelays)
    if (delayMillis == null) {
        failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderDisconnected)
        return
    }
    scheduleRestart(sessionId, target, delayMillis, "provider_disconnected")
}

/** Opens a fresh provider generation after a fenced, cancellable delay. */
@Suppress("ComplexCondition") // All four predicates fence one immutable scheduled restart.
internal fun ConversationDictationController.scheduleRestart(
    sessionId: Long,
    target: ConversationDictationTarget,
    delayMillis: Long,
    reason: String,
) {
    if (state.sessionId != sessionId || finishRequested) return
    cancelPendingRestart()
    state = ConversationDictationState.Starting(sessionId, target)
    val scheduledRestartId = restart.reserve()
    conversationDictationDiagnostic(
        "event=recognizer_restart_scheduled reason=$reason delay_ms=$delayMillis restart=$scheduledRestartId",
    )
    armSilenceDeadline(sessionId, target)
    restart.install(
        scheduledRestartId,
        scheduleTimeout(delayMillis) {
            if (
                state.sessionId == sessionId &&
                state is ConversationDictationState.Starting &&
                !finishRequested &&
                restart.consume(scheduledRestartId)
            ) {
                resumeRecognitionAfterDelay(sessionId, target)
            }
        },
    )
}

/** Rechecks every revocable native precondition after the delay and before reacquiring capture. */
internal fun ConversationDictationController.resumeRecognitionAfterDelay(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (verifyRestartPreconditions(sessionId, target)) startRecognition(sessionId, target)
}

internal fun ConversationDictationController.cancelPendingRestart() {
    restart.cancel()
}
