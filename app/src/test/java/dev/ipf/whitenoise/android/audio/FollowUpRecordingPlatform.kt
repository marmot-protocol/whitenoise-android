package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/**
 * A platform that records for itself, so Continue and Dictate can record beside a dictation still being transcribed.
 *
 * Microphone access is read from [access] at every question, a recorder opens unless [captureOpens] says otherwise,
 * and the recorders and start cues asked for are counted.
 */
internal class FollowUpRecordingPlatform(
    private val captureOpens: Boolean = true,
    var access: () -> ConversationDictationMicrophoneAccess = { ConversationDictationMicrophoneAccess.Granted },
) : ConversationDictationPlatform {
    var listeningCues = 0
    var capturesBegun = 0

    /** The runtime permission is always held, so only [access] decides. */
    override fun hasRecordAudioPermission() = true

    /** Answers with what [access] says now. */
    override fun microphoneAccess() = access()

    /** A speech service is always there. */
    override fun recognitionAvailable() = true

    /** The app records for itself, which is what lets a second recording wait beside the first. */
    override fun followUpCaptureSupported() = true

    /** Counts the cue request and hands back a stop that does nothing. */
    override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? {
        listeningCues += 1
        return {}
    }

    /** Recorders that count each one asked for and close at once when told to. */
    override fun followUpCaptures() =
        object : ConversationDictationFollowUpCaptures {
            /** Counts the recorder and opens it unless the platform was built not to. */
            override fun beginFollowUp(sessionId: Long) = captureOpens.also { capturesBegun += 1 }

            /** Closes the recorder at once and keeps its audio. */
            override fun finishFollowUp(
                sessionId: Long,
                onClosed: () -> Unit,
            ): Boolean = true.also { onClosed() }

            /** Closes the recorder at once and drops its audio. */
            override fun discardFollowUp(
                sessionId: Long,
                onClosed: () -> Unit,
            ): Boolean = true.also { onClosed() }

            /** Every recording may take the session's place. */
            override fun adoptFollowUp(sessionId: Long) = true
        }

    /** A speech service session that does nothing, since these tests never reach recognition. */
    override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession =
        object : RecognitionSession {
            /** Starts nothing. */
            override fun start() = Unit

            /** Stops nothing. */
            override fun stop() = Unit

            /** Cancels nothing. */
            override fun cancel() = Unit

            /** Holds nothing to destroy. */
            override fun destroy() = Unit
        }
}

/**
 * Builds a controller whose first dictation, in the chat [accountRef] and [groupIdHex], is being transcribed, so
 * that Continue or a Dictate press records beside it.
 */
internal fun controllerTranscribingADictation(
    platform: ConversationDictationPlatform,
    accountRef: String,
    groupIdHex: String,
): ConversationDictationController {
    val target =
        ConversationDictationTarget(accountRef, groupIdHex, TextFieldValue(), 0L, ConversationDictationMode.InApp)
    return ConversationDictationController(
        platform = platform,
        readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0L) },
        writeDraft = { _, _, _, _ -> 0L },
        providerDisclosureAccepted = { true },
        markProviderDisclosureAccepted = {},
        scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
    ).apply {
        nextSessionId = 1L
        state = ConversationDictationState.Processing(1L, target)
        finishRequested = true
        foregroundMicrophoneRequired = false
    }
}
