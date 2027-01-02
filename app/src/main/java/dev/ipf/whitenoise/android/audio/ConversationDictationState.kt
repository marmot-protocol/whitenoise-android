package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.translation.TranslationProviderInstallation
import dev.ipf.whitenoise.android.translation.TranslationProviderSelection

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
    /** The sent message whose open edit receives the text; the unsent draft is not involved. */
    val editingMessageId: String? = null,
    /** The person edited this chat's translation after the recording was queued, whatever choice it had captured. */
    val translationEditedSince: Boolean = false,
    /** Its reply closed or another one opened while the recording waited. The text joins the draft without a reply. */
    val replyChangedSince: Boolean = false,
) {
    /** Dictated text joins the original, which no longer matches a waiting edited translation, so Send must wait. */
    val waitsForTranslationChoice: Boolean
        get() = translationEditedSince || outgoingTranslation?.edited == true

    /** The choice for a recording that starts over from this target, which Translate is on for once it was edited. */
    val restartChoice: ConversationDictationTranslationChoice?
        get() =
            if (waitsForTranslationChoice) {
                (outgoingTranslation ?: ConversationDictationTranslationChoice(null)).copy(edited = true)
            } else {
                outgoingTranslation
            }

    /** Saving an edit stays a separate step, so its dictation only ever fills the field. */
    fun deliveryMode(requested: ConversationDictationDeliveryMode?): ConversationDictationDeliveryMode? =
        if (editingMessageId != null && requested != null) {
            ConversationDictationDeliveryMode.PasteIntoDraft
        } else {
            requested
        }

    /** Compares the stable account and group identifiers without changing the captured target. */
    fun matchesConversation(
        accountRef: String,
        groupIdHex: String,
    ): Boolean =
        this.accountRef.equals(accountRef, ignoreCase = true) &&
            this.groupIdHex.equals(groupIdHex, ignoreCase = true)

    /** A fresh in-app retry uses the current origin choice, including an explicit toggle off. */
    fun retryTranslation(binding: ConversationDictationTranslationBinding?): ConversationDictationTranslationChoice? {
        val followsOrigin = mode == ConversationDictationMode.InApp && editingMessageId == null
        val origin = binding?.takeIf { followsOrigin && it.matches(this) }
        return if (origin == null) outgoingTranslation else origin.resolve()?.choice
    }
}

/** A non-null choice requires translation, even while the target language is unset. */
internal data class ConversationDictationTranslationChoice(
    val target: String?,
    /** The person changed this translation, so dictated text joins the original and waits for their choice. */
    val edited: Boolean = false,
    val provider: ConversationDictationTranslationProvider? = null,
)

/** The provider choice and installation captured alongside the language when dictation starts. */
internal data class ConversationDictationTranslationProvider(
    val selection: TranslationProviderSelection,
    val installation: TranslationProviderInstallation?,
)

internal class ConversationDictationTranslationBinding(
    val key: ConversationDictationKey,
    val resolve: () -> ConversationDictationTranslation?,
) {
    /** Match the conversation that owns the captured translation choice. */
    fun matches(target: ConversationDictationTarget) = target.matchesConversation(key.accountRef, key.groupIdHex)

    /** True while the composer still shows [choice], even if it may not translate because the app is not in front. */
    fun keeps(choice: ConversationDictationTranslationChoice) = resolve()?.choice == choice
}

internal class ConversationDictationTranslation(
    val choice: ConversationDictationTranslationChoice,
    val currentEpoch: () -> Long?,
    val translate: suspend (String) -> String?,
)

/** Only the copied edit transfers the original recording's saved prefix along with its text. */
internal enum class EditDisposition { Closed, Deleted, Copied }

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
    /** This draft has a translation the person edited, which can return with a refused message while they speak. */
    val editedTranslationWaits: Boolean = false,
)

/** Immutable auto-send request that the app must compare with the origin draft again at commit time. */
internal data class ConversationDictationSendRequest(
    val accountRef: String,
    val groupIdHex: String,
    val expectedDraftRevision: Long,
    val expectedDraftText: String,
    val payload: String,
    val replyToMessageIdHex: String? = null,
    /** Takes the captured draft out of the composer's store; a recall before [beginDispatch] puts it back. */
    val reserveDispatch: () -> Boolean = { true },
    /** The exact empty write claimed before attachment preparation, independent of later composer edits. */
    val reservedRevision: () -> Long? = { expectedDraftRevision },
    /** Waits for any background App Lock probe before the final synchronous handover checks. */
    val awaitDispatchAdmission: suspend () -> Boolean = { true },
    /** Checks whether admission is still current after a suspending destination read. */
    val dispatchAdmissionIsCurrent: () -> Boolean = { true },
    /**
     * The handover, claimed once on the main thread in the frame the pending message is added, or before the
     * first MDK send call without a mounted chat. False means Paste, Cancel or another owner won: send nothing.
     */
    val beginDispatch: () -> Boolean = { true },
    /** Gives a reserved draft back when a check refuses the request. After [beginDispatch] it changes nothing. */
    val onDispatchRejectedBeforeTransport: () -> Unit = {},
    /** Called after the send is visibly pending or natively accepted, when dictation UI can release ownership. */
    val onPendingShown: () -> Unit = {},
    /** Reports durable acceptance or definite rejection from the text transport, even after handoff. */
    val onTextSendSettled: (durablyAccepted: Boolean) -> Unit = {},
    /** The words as dictated, kept only when [payload] is their translation. */
    val untranslated: String? = null,
    /** Transfers unsent words to a copyable notice once, without a pending message or draft rollback. */
    val takeForNotice: () -> Boolean = { true },
    /** Composer text and caret before reservation cleared the draft. Used if the mounted text transport rejects it. */
    val reservedDraft: TextFieldValue? = null,
    /** Called if the mounted transport writes recovered text into the composer after a rejection. */
    val onDraftRestored: () -> Unit = {},
) {
    /** What a refused send gives back to the draft: never a translation, which the next send would translate again. */
    val recoveryText: String get() = untranslated ?: payload

    /** This request with [outgoing] as the text to send, and the words as dictated kept for the draft. */
    fun translated(outgoing: String) = copy(payload = outgoing, untranslated = recoveryText)
}

internal enum class ConversationDictationFailure {
    ProviderUnavailable,

    /** Verified Offline Speech to Text has no usable speech model yet. */
    SpeechModelNeeded,

    /** Verified Offline Speech to Text is still downloading the model that can serve this request. */
    SpeechModelDownloading,

    /** The model selected in verified Offline Speech to Text cannot recognize its configured language. */
    SpeechLanguageUnsupported,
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
        val blockedSendNoticePublished: Boolean = false,
    ) : ConversationDictationState
}

/** Saved or submitted recovery leaves the ordinary composer in control, including during audio Retry. */
internal fun ConversationDictationState.requiresCompletionControls(recoveryHandedToComposer: Boolean = false): Boolean =
    this !is ConversationDictationState.Idle && !recoveryHandedToComposer
