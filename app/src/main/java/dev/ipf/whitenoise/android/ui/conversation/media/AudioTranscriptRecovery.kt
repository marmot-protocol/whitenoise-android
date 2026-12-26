package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure

/** Explains [failure] in the words of the recording that could not be transcribed. */
internal fun transcriptionFailureText(failure: AttachmentSpeechFailure): Int =
    when (failure) {
        AttachmentSpeechFailure.ANDROID_VERSION -> R.string.audio_transcription_android_version
        AttachmentSpeechFailure.PROVIDER_MISSING -> R.string.audio_transcription_provider_missing
        AttachmentSpeechFailure.PROVIDER_OUTDATED -> R.string.audio_transcription_provider_outdated
        AttachmentSpeechFailure.PROVIDER_UNAVAILABLE -> R.string.audio_transcription_provider_unavailable
        AttachmentSpeechFailure.PROVIDER_BUSY -> R.string.dictation_recognizer_busy
        AttachmentSpeechFailure.MODEL_NEEDED -> R.string.speech_model_needed
        AttachmentSpeechFailure.MODEL_DOWNLOADING -> R.string.speech_model_downloading
        AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED -> R.string.speech_language_unsupported
        AttachmentSpeechFailure.PERMISSION_DENIED -> R.string.audio_transcription_permission_denied
        AttachmentSpeechFailure.AUDIO_REJECTED -> R.string.audio_transcription_audio_rejected
        AttachmentSpeechFailure.RECOGNITION_FAILED -> R.string.audio_transcription_failed
        AttachmentSpeechFailure.TIMEOUT -> R.string.audio_transcription_timeout
    }

/** The recoveries a failed recording can offer. Each failure shows at most one of them. */
internal class AudioTranscriptActions(
    val onRetry: () -> Unit,
    val onGetProvider: () -> Unit,
    val onOpenProvider: () -> Unit,
)

/** The label and handler that can clear [failure], or null when nothing on this device can. */
internal fun AudioTranscriptActions.recoveryFor(failure: AttachmentSpeechFailure): Pair<Int, () -> Unit>? =
    when (failure) {
        AttachmentSpeechFailure.ANDROID_VERSION -> null
        AttachmentSpeechFailure.PROVIDER_MISSING,
        AttachmentSpeechFailure.PROVIDER_OUTDATED,
        -> R.string.dictation_ostt_recommendation_title to onGetProvider
        AttachmentSpeechFailure.MODEL_NEEDED,
        AttachmentSpeechFailure.MODEL_DOWNLOADING,
        AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED,
        -> R.string.dictation_open_speech_service to onOpenProvider
        else -> R.string.retry to onRetry
    }
