package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftWrite
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationProvider
import dev.ipf.whitenoise.android.audio.DictationProviderRecoveryGuidance
import dev.ipf.whitenoise.android.audio.MicrophoneCaptureCoordinator
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.dictationProviderRecoveryGuidance
import dev.ipf.whitenoise.android.audio.endMessageEditDictation
import dev.ipf.whitenoise.android.audio.keepQueuedWordsInDraft
import dev.ipf.whitenoise.android.audio.lostTheChatOf
import dev.ipf.whitenoise.android.audio.noteMountedOriginDetaching
import dev.ipf.whitenoise.android.audio.speechProviderInstallation
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.media.editor.CoalescingMessageDraftWriter
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.translation.DictationTranslationOrigin
import dev.ipf.whitenoise.android.translation.OfflineTranslatorClient
import dev.ipf.whitenoise.android.translation.OfflineTranslatorLanguageCatalog
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationProviderSelection
import dev.ipf.whitenoise.android.translation.isTranslationProviderNoticeAccepted
import dev.ipf.whitenoise.android.translation.translateWithPrivacyGate
import dev.ipf.whitenoise.android.translation.translationProviderInstallation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import dev.ipf.whitenoise.android.audio.ConversationDictationTargetValidation as TargetValidation

/** App state that conversation dictation reads at call time. Nothing here is read while it is constructed. */
internal interface AppConversationDictationHost {
    val canUseAccount: (String) -> Boolean
    val mutationsScope: CoroutineScope
    val appInForeground: Boolean
    val dictationAppLock: AppLockController
    val appLockScreenVisible: Boolean get() = dictationAppLock.screenVisible
    val appLockEvaluationPending: Boolean get() = dictationAppLock.evaluationPending
    val currentRuntimeGeneration: Int

    val draftWriter: CoalescingMessageDraftWriter
    val draftStore: DraftStore
    val composerDraftExpansionBridge: ComposerDraftExpansionBridge

    /** Paired pause and resume hooks around dictation capture; resolved when the controller is first built. */
    val conversationDictationMediaHandoff: ConversationDictationMediaHandoff

    /** Newest mounted controller for the conversation, read under the controller lock. */
    fun newestMatchingController(
        accountRef: String,
        groupIdHex: String,
    ): ConversationController?

    /** One atomic view of the mounted reply composer, taken under the controller lock. */
    fun replyTargetResolution(
        accountRef: String,
        groupIdHex: String,
        replyToMessageIdHex: String?,
    ): ConversationDictationReplyTargetResolution

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    /** Names and titles already in memory for this chat, which may help spell what is dictated into it. */
    fun preferredSpeechWords(target: ConversationDictationTarget): Sequence<String>

    /** Sends [request] as an ordinary text message of the mounted [controller], reporting through its callbacks. */
    suspend fun sendConversationText(
        controller: ConversationController,
        request: ConversationDictationSendRequest,
    ): Boolean

    suspend fun sendDetachedDictationText(request: ConversationDictationSendRequest): Boolean

    fun presentMessageTooLong()

    /** The app's top notices, for what dictation has to say outside the chat it belongs to. */
    val notices: TransientNotices
}

/**
 * Conversation dictation: the lazily built process-wide controller, its draft and reply-target reads and
 * writes, and the transcript send that must still address the origin it was dictated into.
 */
@Suppress("TooManyFunctions") // AppState delegates each dictation entry point here so callers are unchanged.
internal class AppConversationDictation(
    private val appContext: Context,
    private val preferences: () -> ConversationDictationPreferences,
    private val microphoneCaptureCoordinator: MicrophoneCaptureCoordinator,
    private val host: AppConversationDictationHost,
) {
    private val microphoneOwner = Any()
    private var initialized by mutableStateOf<ConversationDictationController?>(null)
    internal val controller: ConversationDictationController
        get() = owner.value

    /** Lifecycle checks and the chat list observe dictation without creating a controller in an idle process. */
    internal fun initializedController(): ConversationDictationController? = initialized

    /** True while words wait whose chat this person can no longer write in. */
    private val chatGone: Boolean get() = initialized?.draftTargetRemoved == true

    /** Says that a dictated message a send had taken was not sent after all, as a refused one says it. */
    internal fun presentNotSent() = host.presentDictationSendBlocked(appContext, cause = null)

    /**
     * Notifies an active dictation before a conversation screen detaches so reply/edit mismatches stay latched.
     * A reply to a message that the chat knows to be gone counts as closed too, as nobody can ask the chat later.
     */
    internal fun noteConversationControllerDetaching(controller: ConversationController) {
        val reply = controller.replyingTo?.messageIdHex
        for (shown in if (controller.lostReplyTarget(reply)) listOf(reply, null) else listOf(reply)) {
            initialized?.noteMountedOriginDetaching(
                accountRef = controller.boundAccountRef,
                groupIdHex = controller.group.groupIdHex,
                replyToMessageIdHex = shown,
                editingMessageId = controller.editingMessageId,
            )
        }
    }

    private val owner =
        lazy {
            ConversationDictationController(
                context = appContext,
                microphoneRecoveryAllowed = {
                    host.appInForeground && !host.appLockScreenVisible && !host.appLockEvaluationPending
                },
                readDraft = ::conversationDictationDraftSnapshot,
                writeDraft = ::setConversationDictationDraftIfCurrent,
                completionWrite = ::writeCompletedDictationDraft,
                mountedEdits = { account, group -> host.newestMatchingController(account, group)?.unsavedEdits },
                // Chat rows are a refreshable projection, not proof that the immutable origin was removed.
                targetAvailable = { accountRef, _ -> host.canUseAccount(accountRef) },
                targetReplyAvailable = { account, group, reply ->
                    host.replyTargetResolution(account, group, reply).available
                },
                targetValidator = { account, group ->
                    val cached = host.newestMatchingController(account, group)
                    when {
                        !host.canUseAccount(account) -> TargetValidation.DefinitelyRemoved
                        cached?.membersVerified == true && cached.isSelfMember -> TargetValidation.Available
                        cached?.membersVerified == true -> TargetValidation.DefinitelyRemoved
                        else ->
                            runCatchingCancellable {
                                host.marmotIo {
                                    val member =
                                        groupDetails(account, group).group.selfMembership ==
                                            SelfMembershipFfi.MEMBER
                                    if (member) TargetValidation.Available else TargetValidation.DefinitelyRemoved
                                }
                            }.getOrDefault(TargetValidation.Indeterminate)
                    }
                },
                targetValidationScope = host.mutationsScope,
                onBeforeRecognition = host.conversationDictationMediaHandoff::beforeRecognition,
                onAfterAudioCapture = host.conversationDictationMediaHandoff::afterAudioCapture,
                tryAcquireMicrophone = { microphoneCaptureCoordinator.tryAcquire(microphoneOwner) },
                releaseMicrophone = { microphoneCaptureCoordinator.release(microphoneOwner) },
                finishAfterSilenceMillis = {
                    preferences().current().finishAfterSilenceMillis
                },
                pauseOtherAudio = { preferences().current().pauseOtherAudio },
                silenceDeliveryMode = {
                    preferences().current().silenceDeliveryMode
                },
                sendTranscriptIfOriginUnchanged = ::sendDictationTranscriptIfOriginUnchanged,
                detachedTranslation = { target, choice -> detachedDictationTranslation(target, choice) },
                translationAppLock = translationAppLock,
                preferredWords = host::preferredSpeechWords,
                onSendBlocked = { failure ->
                    val cause = failure?.let { AppText.Resource(dictationFailureLabelResource(appContext, it)) }
                    host.presentDictationSendBlocked(appContext, cause, chatGone)
                },
                onRecoveryElsewhere = {
                    host.presentDictationRecoveryElsewhere(chatGone = initialized?.lostTheChatOf(it) == true)
                },
            ).also {
                it.followUp.captureTranslationProvider = ::captureDictationTranslationProvider
                initialized = it
            }
        }

    internal val translationAppLock by lazy { AppLockDictationTranslation(host.dictationAppLock) }

    /** A new take keeps its language and captures the provider installed when Continue is pressed. */
    private fun captureDictationTranslationProvider(): ConversationDictationTranslationProvider {
        val selection = TranslationPreferences(appContext).providerSelection()
        val installation = appContext.translationProviderInstallation(selection.provider)
        return ConversationDictationTranslationProvider(selection, installation)
    }

    /** Translates a detached Send only while its account, runtime and provider privacy notice remain valid. */
    internal fun detachedDictationTranslation(
        target: ConversationDictationTarget,
        choice: ConversationDictationTranslationChoice,
        createEngine: suspend (TranslationProviderSelection) -> TranslationEngine = { provider ->
            withContext(Dispatchers.IO) { OfflineTranslatorClient(appContext, provider) }
        },
    ): ConversationDictationTranslation? {
        val targetLanguage = choice.target?.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget) ?: return null
        val runtime = host.currentRuntimeGeneration
        val lockGeneration = translationAppLock.admittedGeneration()

        val preferences = TranslationPreferences(appContext)
        val captured = choice.provider ?: return null
        val provider = captured.selection

        /** The original account, runtime and provider must also own the translation at dispatch. */
        fun originValid(): Boolean =
            preferences.providerSelection() == provider &&
                host.currentRuntimeGeneration == runtime &&
                isTranslationProviderNoticeAccepted(appContext) &&
                host.canUseAccount(target.accountRef) &&
                lockGeneration != null &&
                translationAppLock.admittedGeneration() == lockGeneration &&
                appContext.translationProviderInstallation(provider.provider) == captured.installation &&
                translationAppLock.admittedGeneration() == lockGeneration
        return ConversationDictationTranslation(
            choice = choice,
            currentEpoch = { runtime.toLong().takeIf { originValid() } },
            translate = translate@{ text ->
                if (!originValid()) return@translate null
                runCatchingCancellable {
                    val engine = createEngine(provider)
                    val origin = currentCoroutineContext()[DictationTranslationOrigin]
                    if (origin?.awaitCurrent() == false || !originValid()) return@runCatchingCancellable null
                    translateWithPrivacyGate(engine, text, "", targetLanguage)
                }.getOrNull()
            },
        )
    }

    /** The draft of one chat as dictation reads it before it pastes or sends. */
    internal fun conversationDictationDraftSnapshot(
        accountRef: String,
        groupIdHex: String,
    ): ConversationDictationDraftSnapshot {
        // A worker can advance the generation while the main thread reads the cached draft. Sample the generation
        // before and after the read and retry once. The conditional write still rejects a later mutation.
        repeat(2) {
            val before = host.draftWriter.generation(accountRef, groupIdHex)
            val value = host.draftStore.getDraft(accountRef, groupIdHex)?.textFieldValue ?: TextFieldValue("")
            val after = host.draftWriter.generation(accountRef, groupIdHex)
            if (before == after) return snapshot(accountRef, groupIdHex, value, after.value)
        }
        val latest = host.draftWriter.generation(accountRef, groupIdHex)
        val value = host.draftStore.getDraft(accountRef, groupIdHex)?.textFieldValue ?: TextFieldValue("")
        return snapshot(accountRef, groupIdHex, value, latest.value)
    }

    /** The draft [value] at [revision], and whether an edited translation waits with it. */
    private fun snapshot(
        accountRef: String,
        groupIdHex: String,
        value: TextFieldValue,
        revision: Long,
    ): ConversationDictationDraftSnapshot {
        val translation = host.composerDraftExpansionBridge.translations.of(accountRef, groupIdHex)
        return ConversationDictationDraftSnapshot(value, revision, translation.waitsWith(value.text))
    }

    /** A committed Paste still belongs to the original draft while the app is in the background. */
    internal fun writeCompletedDictationDraft(
        accountRef: String,
        groupIdHex: String,
        expectedRevision: Long,
        value: TextFieldValue,
    ): ConversationDictationDraftWrite =
        if (host.appLockScreenVisible || host.appLockEvaluationPending) {
            ConversationDictationDraftWrite.DeferredByHost
        } else {
            host.composerDraftExpansionBridge
                .writeDraftIfCurrent(accountRef, groupIdHex, expectedRevision, value)
                ?.let(ConversationDictationDraftWrite::Written)
                ?: ConversationDictationDraftWrite.Refused
        }

    /** Reserving an already-empty field leaves an earlier pending send's recovery current. */
    internal fun setConversationDictationDraftIfCurrent(
        accountRef: String,
        groupIdHex: String,
        expectedRevision: Long,
        value: TextFieldValue,
    ): Long? =
        writeConversationDictationDraftWhenUnlocked(host.appLockScreenVisible, host.appLockEvaluationPending) {
            val current = host.draftStore.getDraft(accountRef, groupIdHex)?.textFieldValue
            if (value.text.isEmpty() && current?.text.isNullOrEmpty()) {
                val expected = MessageDraftGeneration(expectedRevision)
                expectedRevision.takeIf { host.draftWriter.isCurrent(accountRef, groupIdHex, expected) }
            } else {
                host.composerDraftExpansionBridge.writeDraftIfCurrent(accountRef, groupIdHex, expectedRevision, value)
            }
        }

    /**
     * Runs on the process mutationsScope's main dispatcher, as do composer mode changes.
     * The draft is reserved with origin resolution. Mounted admission rechecks the route after native reads.
     * Each transport claims [ConversationDictationSendRequest.beginDispatch] itself, right before it publishes, and
     * that claim asks once more for the reply target, because preparing a message takes time.
     * Failed or unknown sends preserve their captured text instead of borrowing another editor's state.
     */
    internal suspend fun sendDictationTranscriptIfOriginUnchanged(admitted: ConversationDictationSendRequest): Boolean {
        val opened = host.newestMatchingController(admitted.accountRef, admitted.groupIdHex)
        warmAgentTargetNpub(opened)
        val reply = admitted.replyToMessageIdHex
        // The event ID is fixed here, as the row that maps a send token to it can be gone when the send publishes.
        val replyNames = setOfNotNull(reply, reply?.let { opened?.confirmedReplyTarget(it) })
        val claim = { !replyLost(admitted, opened, replyNames) && admitted.beginDispatch() }
        val request = reserveDictationDispatch(admitted.copy(beginDispatch = claim)) ?: return false
        return if (OutgoingSecretDetector.detect(request.payload) != null) {
            // Dictation cannot show the composer's confirmation dialog; refuse before transport
            // so the text stays in the draft under the inline warning banner.
            host.presentDictationSendBlocked(appContext, cause = null)
            rejectDictationDispatchBeforeTransport(request)
        } else {
            when (
                val liveReply =
                    host.replyTargetResolution(
                        request.accountRef,
                        request.groupIdHex,
                        request.replyToMessageIdHex,
                    )
            ) {
                ConversationDictationReplyTargetResolution.Detached -> sendDetachedDictationChecked(request)
                ConversationDictationReplyTargetResolution.Mismatch -> rejectDictationDispatchBeforeTransport(request)
                is ConversationDictationReplyTargetResolution.Mounted ->
                    sendDictationThroughMountedController(liveReply.controller, request)
            }
        }
    }

    /**
     * Verifies the draft revision, the reply origin and that no edited translation returned, then reserves the captured
     * draft before any send checks run. A plain mounted send can restore the pre-reservation field on rejection.
     */
    private fun reserveDictationDispatch(request: ConversationDictationSendRequest): ConversationDictationSendRequest? {
        val current = conversationDictationDraftSnapshot(request.accountRef, request.groupIdHex)
        val initialReply =
            host.replyTargetResolution(
                request.accountRef,
                request.groupIdHex,
                request.replyToMessageIdHex,
            )
        val draftMatches =
            current.revision == request.expectedDraftRevision &&
                current.value.text == request.expectedDraftText
        val replyOriginAvailable =
            when (initialReply) {
                ConversationDictationReplyTargetResolution.Detached ->
                    request.replyToMessageIdHex == null || isPublishableReplyTarget(request.replyToMessageIdHex)
                ConversationDictationReplyTargetResolution.Mismatch -> false
                is ConversationDictationReplyTargetResolution.Mounted ->
                    !initialReply.controller.agentAnswerWrites().inProgress &&
                        !initialReply.controller.lostReplyTarget(request.replyToMessageIdHex)
            }
        val admitted = draftMatches && replyOriginAvailable && !current.editedTranslationWaits
        if (!admitted || !request.reserveDispatch()) return null
        val reservedDraft = current.value.takeIf { request.untranslated == null && it.text.isNotBlank() }
        return request.copy(reservedDraft = reservedDraft)
    }

    private suspend fun sendDetachedDictationChecked(request: ConversationDictationSendRequest): Boolean =
        when {
            request.replyToMessageIdHex != null && !isPublishableReplyTarget(request.replyToMessageIdHex) ->
                rejectDictationDispatchBeforeTransport(request)
            // No composer is mounted to refuse it, and this path sends straight to MDK.
            exceedsOutgoingMessageLimit(request.payload.trim()) -> {
                host.presentMessageTooLong()
                rejectDictationDispatchBeforeTransport(request)
            }
            else -> host.sendDetachedDictationText(request)
        }

    private fun rejectDictationDispatchBeforeTransport(request: ConversationDictationSendRequest): Boolean {
        request.onDispatchRejectedBeforeTransport()
        return false
    }

    /**
     * Whether the replied-to message is known to be deleted when the message is about to be published. The chat can be
     * opened, closed or replaced after Send began, so both the [opened] one and the one that is open now are asked.
     */
    private fun replyLost(
        request: ConversationDictationSendRequest,
        opened: ConversationController?,
        replyNames: Set<String>,
    ): Boolean =
        listOfNotNull(opened, host.newestMatchingController(request.accountRef, request.groupIdHex))
            .any { replyNames.any(it::lostReplyTarget) }

    /** Sends through the mounted composer: with its staged attachments when it holds any, else as plain text. */
    private suspend fun sendDictationThroughMountedController(
        controller: ConversationController,
        request: ConversationDictationSendRequest,
    ): Boolean {
        controller.stagedAttachmentSender
            ?.takeIf(StagedAttachmentSender::hasStagedAttachments)
            ?.let { staged -> return sendDictationWithStagedAttachments(staged, request) }
        val finishReply = controller.captureReplyRollback()
        var pendingShown = false
        var durablyAccepted = false
        return try {
            durablyAccepted =
                host.sendConversationText(
                    controller,
                    request.copy(
                        onPendingShown = {
                            pendingShown = true
                            request.onPendingShown()
                        },
                    ),
                )
            if (!durablyAccepted && !pendingShown) rejectDictationDispatchBeforeTransport(request) else durablyAccepted
        } finally {
            finishReply(!durablyAccepted && pendingShown)
        }
    }

    /**
     * Sends the dictated text together with the composer's staged attachments, as an ordinary Send would.
     *
     * A refusal publishes nothing and releases the reserved draft, so the transcript returns to the draft
     * with the attachments still staged instead of leaving as a text-only message.
     */
    private suspend fun sendDictationWithStagedAttachments(
        staged: StagedAttachmentSender,
        request: ConversationDictationSendRequest,
    ): Boolean {
        if (staged.sendDictation(request)) return true
        return rejectDictationDispatchBeforeTransport(request)
    }
}

/** Publishes a visually unchanged information notice with the cause available to accessibility services. */
internal fun TransientNotices.publishDictationSendBlocked(cause: AppText?) {
    publish(
        title = AppText.Resource(R.string.dictation_send_blocked),
        detail = null,
        kind = TransientNoticeKind.Information,
        announcementDetail = cause,
    )
}

/**
 * Maps terminal recognition failures to actionable, localized status text.
 *
 * NoSpeech and NoMatch share "No speech was recognized"; the label does not claim the PCM was silent.
 * Their internal distinction controls retry policy and diagnostics without changing recovery copy.
 */
@StringRes
@Suppress("CyclomaticComplexMethod") // Exhaustive enum-to-resource mapping is intentionally flat.
internal fun dictationFailureLabelResource(
    context: Context,
    reason: ConversationDictationFailure,
): Int =
    when (reason) {
        ConversationDictationFailure.ProviderUnavailable -> dictationProviderUnavailableResource(context)
        ConversationDictationFailure.ProviderAccessRejected -> R.string.dictation_provider_access_rejected
        ConversationDictationFailure.SpeechModelNeeded -> R.string.speech_model_needed
        ConversationDictationFailure.SpeechModelDownloading -> R.string.speech_model_downloading
        ConversationDictationFailure.SpeechLanguageUnsupported -> R.string.speech_language_unsupported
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
    }

/** Uses the selected provider to choose the existing unavailable-provider guidance. */
@StringRes
private fun dictationProviderUnavailableResource(context: Context): Int {
    // OSTT advice applies only when OSTT is the provider in use; another chosen provider gets generic copy.
    val chosenPackage = ConversationDictationPreferences(context).current().providerSelection?.packageName
    val offlineInstallation =
        if (chosenPackage == null || chosenPackage == OFFLINE_SPEECH_TO_TEXT_PACKAGE) {
            context.packageManager.speechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_PACKAGE)
        } else {
            null
        }
    return when (dictationProviderRecoveryGuidance(chosenPackage, offlineInstallation)) {
        DictationProviderRecoveryGuidance.MissingOfflineProvider -> R.string.dictation_provider_missing
        DictationProviderRecoveryGuidance.VerifiedOfflineSetupNeeded -> R.string.dictation_provider_setup_needed
        DictationProviderRecoveryGuidance.GenericUnavailable -> R.string.dictation_provider_unavailable
    }
}

/**
 * Whether in-app dictation is using the speech service or a follow-up is still recording for it, read live from
 * snapshot state. A finished, cancelled or failed dictation no longer counts, whichever account started it.
 */
internal val WhiteNoiseAppState.dictatingInApp: Boolean
    get() = initializedConversationDictation()?.run { inActiveRecognitionState || followUp.capturing } == true

/** Advances the stale-send fence without a text change, so a send already under way leaves this draft alone. */
private fun WhiteNoiseAppState.keepDraftFromEarlierSends(
    accountRef: String,
    groupIdHex: String,
) {
    val draft = draftStore.getDraft(accountRef, groupIdHex) ?: return
    composerDraftExpansionBridge.setDraft(accountRef, groupIdHex, draft.textFieldValue, textChanged = true)
}

/**
 * The conversation's unsaved edits. When a message edit ends, a dictation meant for it ends too. A changed translation
 * keeps its original from being cleared by an earlier send, and keeps waiting recordings from being sent without it.
 */
internal fun ConversationController.dictationAwareUnsavedEdits() =
    ConversationUnsavedEdits(
        translations = {
            val drafts = appState.composerDraftExpansionBridge.translations
            boundAccountRef?.let { drafts.of(it, group.groupIdHex) } ?: ComposerTranslationDraft()
        },
        onTranslationChanged = {
            boundAccountRef?.let { account ->
                appState.keepDraftFromEarlierSends(account, group.groupIdHex)
                appState.dictation.initializedController()?.keepQueuedWordsInDraft(account, group.groupIdHex)
            }
        },
        isMessageDeleted = ::editedMessageDeleted,
        captureDraftText = ::captureDraftText,
    ) { edit ->
        val deleted = edit.removed || editedMessageDeleted(edit.messageId)
        appState.dictation
            .initializedController()
            ?.endMessageEditDictation(
                boundAccountRef,
                group.groupIdHex,
                edit.messageId,
                endedByUser = !deleted,
                messageDeleted = deleted,
                copiedToDraft = edit.copiedToDraft,
            )
    }

/** Attachment preparation can advance the draft without replacing the caption an edit started above. */
private fun ConversationController.captureDraftText(): () -> Boolean {
    val account = boundAccountRef ?: return { false }
    val groupId = group.groupIdHex
    val drafts = appState.messageDraftRepository.coordinated
    val generation = drafts.generation(account, groupId)
    return { drafts.isTextCurrent(account, groupId, generation) }
}

/**
 * Whether the edited message [id] is known to be deleted or expired. A row that merely left the loaded window is not.
 */
private fun ConversationController.editedMessageDeleted(id: String) = lostReplyTarget(id) || isRetainedRowGone(id)

/** Whether the captured dictation account still exists and is not being removed. */
internal fun WhiteNoiseAppState.canUseDictationAccount(accountRef: String): Boolean =
    accounts.any { it.label == accountRef && it.signedOut != true } && !isContactRefBeingCleared(accountRef)

/** Closes the edit with its conversation. Nobody chose to drop what was dictated for it, so that speech is kept. */
internal fun ConversationController.leaveMessageEdit() {
    val controller = appState.dictation.initializedController()
    editingMessageId?.let {
        controller?.endMessageEditDictation(
            boundAccountRef,
            group.groupIdHex,
            it,
            endedByUser = false,
            messageDeleted = editedMessageDeleted(it),
        )
    }
    cancelMessageEdit()
}
