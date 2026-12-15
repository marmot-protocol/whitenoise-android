package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationState.Failed
import dev.ipf.whitenoise.android.audio.tts.TtsState

/** A displayed recovery action is a receipt, never permission to replace a later session. */
internal data class ConversationDictationComposerAccess(
    val sessionId: Long?,
    val actionGeneration: Long,
    val phase: ConversationDictationComposerPhase,
    val failure: ConversationDictationFailure? = null,
)

internal enum class ConversationDictationComposerPhase {
    Ready,
    RemainingAudio,
    Transcribing,
    ClosingMicrophone,
    AudioStateUnavailable,
    Protected,
    TargetUnavailable,
    OtherConversation,
}

/** No queued restart: resolution only makes the next explicit Dictate gesture eligible. */
internal fun ConversationDictationController.requestComposerStart(
    accountRef: String,
    groupIdHex: String,
    draft: TextFieldValue,
    replyToMessageIdHex: String?,
    outgoingTranslation: ConversationDictationTranslationChoice? = null,
): ConversationDictationComposerAccess {
    expireRetainedRecoveryIfDue()
    val access = composerAccess(accountRef, groupIdHex)
    if (access.phase != ConversationDictationComposerPhase.Ready) return access
    val started = requestStart(accountRef, groupIdHex, draft, replyToMessageIdHex, outgoingTranslation)
    val rejected = composerAccess(accountRef, groupIdHex)
    return when {
        started -> access
        rejected.phase == ConversationDictationComposerPhase.Ready ->
            rejected.copy(
                phase = ConversationDictationComposerPhase.Protected,
                failure = ConversationDictationFailure.Unknown,
            )
        else -> rejected
    }
}

internal fun ConversationDictationController.parkedComposerAccess(
    accountRef: String,
    groupIdHex: String,
): ConversationDictationComposerAccess? =
    parkedRecoveries[ConversationDictationKey.from(accountRef, groupIdHex)]?.let { parked ->
        ConversationDictationComposerAccess(
            parked.failure.sessionId,
            parked.actionGeneration,
            ConversationDictationComposerPhase.RemainingAudio,
            parked.failure.cause ?: parked.failure.reason,
        )
    }

internal fun ConversationDictationController.failedComposerPhase(failed: Failed): ConversationDictationComposerPhase =
    when {
        foregroundMicrophoneRequired -> ConversationDictationComposerPhase.ClosingMicrophone
        failed.reason == ConversationDictationFailure.DeliveryUnknown || hasUnrecoveredTranscript ->
            ConversationDictationComposerPhase.Protected
        !runCatching { targetAvailable(failed.target) }.getOrDefault(false) ->
            ConversationDictationComposerPhase.TargetUnavailable
        else ->
            when (runCatching(platform::callerAudioHasPending).getOrNull()) {
                null -> ConversationDictationComposerPhase.AudioStateUnavailable
                true -> ConversationDictationComposerPhase.RemainingAudio
                false -> ConversationDictationComposerPhase.Ready
            }
    }

@Suppress("ReturnCount") // A refused restore leaves the original recording in its slot.
internal fun ConversationDictationController.restoreParkedRecovery(
    access: ConversationDictationComposerAccess,
): Boolean {
    if (state !is ConversationDictationState.Idle || foregroundMicrophoneRequired) return false
    val entry =
        parkedRecoveries.entries.firstOrNull {
            it.value.failure.sessionId == access.sessionId && it.value.actionGeneration == access.actionGeneration
        } ?: return false
    val parked = entry.value
    val restored =
        runCatching { targetAvailable(parked.failure.target) && parked.audio.restore() }.getOrDefault(false)
    if (!restored) return false
    parkedRecoveries.remove(entry.key)
    draftTargetRemoved = false
    captureClosureGeneration += 1L
    notificationActionGeneration += 1L
    completion.restoreDraftRecovery(parked.draft)
    recognition.restore(parked.recognition)
    retainedAudioFailure = parked.failure.cause ?: parked.failure.reason
    finishRequested = true
    // Keep for later is explicit local retention; resuming it never sends an old message automatically.
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    recoveryHandedToComposer = true
    state = parked.failure
    return true
}

internal fun ConversationDictationController.composerRecovery(access: ConversationDictationComposerAccess): Failed? {
    val owned =
        access.sessionId == state.sessionId &&
            access.actionGeneration == notificationActionGeneration &&
            access.phase == ConversationDictationComposerPhase.RemainingAudio
    val failed = (state as? ConversationDictationState.Failed)?.takeIf { owned }
    return failed?.takeIf {
        composerAccess(it.target.accountRef, it.target.groupIdHex).phase ==
            ConversationDictationComposerPhase.RemainingAudio
    }
}

/**
 * Recordings started while an earlier dictation is still being transcribed, oldest first.
 *
 * Each one owns captured PCM only, for its own conversation. None owns a recognizer generation: the
 * speech service accepts one caller-audio request at a time, so each recording waits until the
 * dictations ahead of it have delivered and is then promoted into the ordinary session slot. Only the
 * newest can still be recording; the microphone has one owner.
 */
internal class ConversationDictationFollowUpOwner {
    internal enum class Phase {
        /** Accepted, waiting for the previous recorder to release the microphone. */
        Arming,

        /** Recording into its own bounded buffer. */
        Capturing,

        /** Recording ended; the buffered audio waits for the dictations ahead of it. */
        Sealed,
    }

    internal data class Pending(
        val sessionId: Long,
        /** This recording's conversation; the draft is captured again at promotion. */
        val target: ConversationDictationTarget,
        val phase: Phase,
        /** Null until the user chooses, or when recording ended without a choice. */
        val mode: ConversationDictationDeliveryMode? = null,
    ) {
        val key: ConversationDictationKey
            get() = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    }

    var queue: List<Pending> by mutableStateOf(emptyList())

    /** Discarded recorders whose native closure has not been acknowledged yet. */
    var discardsClosing by mutableIntStateOf(0)

    val discardClosing: Boolean
        get() = discardsClosing > 0

    /** The newest recording: the one the controls show and Paste, Send and Cancel act on. */
    val pending: Pending?
        get() = queue.lastOrNull()

    /** The next recording to promote. */
    val head: Pending?
        get() = queue.firstOrNull()

    /** A queued Send whose conversation lost an earlier dictation must not send on its own. */
    var blockedSendSessionId: Long? = null

    /** The conversation of the dictation currently ahead of the queue. */
    var drainingKey: ConversationDictationKey? = null

    /** Conversations where an earlier dictation in this chain ended without delivering. */
    val undelivered = mutableSetOf<ConversationDictationKey>()

    val capturing: Boolean
        get() = queue.any { it.phase == Phase.Capturing }

    /** Null when no follow-up owns the completion commands. */
    val acceptsCompletion: Boolean?
        get() = pending?.let { it.phase == Phase.Capturing }

    /** The command that shows progress once the newest recording itself has been finished. */
    val processingMode: ConversationDictationDeliveryMode?
        get() =
            pending
                ?.takeIf { it.phase == Phase.Sealed }
                ?.let { it.mode ?: ConversationDictationDeliveryMode.PasteIntoDraft }

    fun replaceNewest(updated: Pending) {
        queue = queue.dropLast(1) + updated
    }

    fun removeNewest() {
        queue = queue.dropLast(1)
        if (queue.isEmpty()) resetChain()
    }

    fun resetChain() {
        drainingKey = null
        undelivered.clear()
    }

    internal companion object {
        /** Four waiting recordings of at most 90 seconds each stay near 11.5 MB of PCM. */
        const val MAX_QUEUED = 4
    }
}

/** A transient playback owner used only to return the shell to its currently playing source. */
internal interface PlaybackConversationDestination {
    val accountRef: String
    val groupIdHex: String
    val messageIdHex: String
    val sessionId: Long
    val ttsFocusSessionId: Long?
    val navigationFocusMessageId: String? get() = messageIdHex
}

/** One voice player's source metadata; it is never persisted or used as a protocol-data cache. */
data class VoicePlaybackSource(
    val accountRef: String,
    val groupIdHex: String,
    val messageIdHex: String,
    val title: String,
    /** Pending local clips have no native message anchor; their source opens the conversation only. */
    val focusMessage: Boolean = true,
    /** Unsent voice review drafts stay account-bound without exposing a source-return click target. */
    val navigable: Boolean = true,
)

/** Voice sessions use a separate sign domain so an old speech request cannot adopt a voice player. */
internal data class VoiceConversationDestination(
    val source: VoicePlaybackSource,
    val playerSessionId: Long,
) : PlaybackConversationDestination {
    override val accountRef: String get() = source.accountRef
    override val groupIdHex: String get() = source.groupIdHex
    override val messageIdHex: String get() = source.messageIdHex
    override val sessionId: Long get() = -playerSessionId
    override val ttsFocusSessionId: Long? get() = null
    override val navigationFocusMessageId: String? get() = messageIdHex.takeIf { source.focusMessage }
}

/** A continuing speech queue may advance passages while a dirty-draft confirmation is open. */
internal fun PlaybackConversationDestination.matchesPlaybackSession(other: PlaybackConversationDestination?): Boolean =
    other != null && sessionId == other.sessionId && accountRef == other.accountRef && groupIdHex == other.groupIdHex

/** Canonical attachment owner captured before speech preparation; it never participates in history paging. */
internal data class AttachmentSpeechOwner(
    val accountRef: String,
    val groupIdHex: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
)

/** Navigation-only identity for an accepted attachment speech session, retained after its reader closes. */
internal data class AttachmentSpeechDestination(
    val owner: AttachmentSpeechOwner,
    override val sessionId: Long,
) : PlaybackConversationDestination {
    override val accountRef: String get() = owner.accountRef
    override val groupIdHex: String get() = owner.groupIdHex
    override val messageIdHex: String get() = owner.messageIdHex
    override val ttsFocusSessionId: Long? get() = null

    /** Synthetic attachment passage IDs identify the queue only; the shell always opens the canonical parent. */
    fun current(state: TtsState): AttachmentSpeechDestination? =
        takeIf {
            (state is TtsState.Speaking || state is TtsState.Paused) &&
                state.sessionId == sessionId &&
                state.passage?.messageIdHex == "attachment:${owner.messageIdHex}:${owner.attachmentIndex}"
        }
}
