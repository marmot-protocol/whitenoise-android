package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** What verified Offline Speech to Text says about its speech model before any audio is captured or decoded. */
internal enum class OfflineSpeechModelReadiness {
    Ready,

    /** No answer, or one that proves nothing, so the request runs and its own errors decide. */
    Unknown,
    SetupNeeded,
    DownloadPending,
    LanguageUnsupported,
}

/** A cold provider process still has to start, but a person waiting to speak must not wait for a silent one. */
internal const val OFFLINE_SPEECH_READINESS_TIMEOUT_MILLIS = 1_500L

/**
 * Reads the provider's documented answer for a request that names no language.
 *
 * An installed language means the selected model can serve it, a pending one is still downloading, and a merely
 * supported one needs the user to finish model setup. An empty answer establishes nothing.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun offlineSpeechModelReadiness(support: RecognitionSupport): OfflineSpeechModelReadiness =
    when {
        support.installedOnDeviceLanguages.isNotEmpty() -> OfflineSpeechModelReadiness.Ready
        support.pendingOnDeviceLanguages.isNotEmpty() -> OfflineSpeechModelReadiness.DownloadPending
        support.supportedOnDeviceLanguages.isNotEmpty() -> OfflineSpeechModelReadiness.SetupNeeded
        else -> OfflineSpeechModelReadiness.Unknown
    }

/** Only a refused language is an answer; every other support error leaves the model's state unknown. */
internal fun offlineSpeechModelReadiness(supportError: Int): OfflineSpeechModelReadiness =
    if (supportError == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) {
        OfflineSpeechModelReadiness.LanguageUnsupported
    } else {
        OfflineSpeechModelReadiness.Unknown
    }

/**
 * Asks this recognizer's provider about its model once, reporting on the main thread within a bounded time.
 *
 * The caller must already have verified that the provider is Offline Speech to Text, and must call from the main
 * thread. The question carries the plain recognition request, never preferred words or audio. The returned handle
 * drops a late answer and leaves the recognizer to its owner.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun SpeechRecognizer.askOfflineSpeechModelReadiness(
    context: Context,
    onAnswer: (OfflineSpeechModelReadiness) -> Unit,
): ConversationDictationTimeoutHandle {
    val handler = Handler(Looper.getMainLooper())
    var settled = false

    /** Applies the first answer, whichever of the provider and the deadline produced it. */
    fun settle(readiness: OfflineSpeechModelReadiness) {
        if (settled) return
        settled = true
        handler.removeCallbacksAndMessages(null)
        onAnswer(readiness)
    }
    handler.postDelayed({ settle(OfflineSpeechModelReadiness.Unknown) }, OFFLINE_SPEECH_READINESS_TIMEOUT_MILLIS)
    runCatching {
        checkRecognitionSupport(
            conversationDictationRecognitionIntent(),
            context.mainExecutor,
            object : RecognitionSupportCallback {
                /** Reads the provider's own list of languages. */
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    settle(offlineSpeechModelReadiness(recognitionSupport))
                }

                /** Reads the one support error that is an answer. */
                override fun onError(error: Int) = settle(offlineSpeechModelReadiness(error))
            },
        )
    }.onFailure { settle(OfflineSpeechModelReadiness.Unknown) }
    return ConversationDictationTimeoutHandle {
        settled = true
        handler.removeCallbacksAndMessages(null)
    }
}

/** Suspending form of [askOfflineSpeechModelReadiness] for a caller that already runs on the main thread. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal suspend fun SpeechRecognizer.offlineSpeechModelReadiness(context: Context): OfflineSpeechModelReadiness =
    suspendCancellableCoroutine { continuation ->
        val question = askOfflineSpeechModelReadiness(context) { continuation.resume(it) }
        continuation.invokeOnCancellation { question.cancel() }
    }

/**
 * Holds the recognizer that answered the readiness question until the session it was asked for takes it.
 *
 * Reusing it keeps one provider connection for the check and the recording. Destroying it first would unbind the
 * provider just before the session binds it again. Every call belongs on the main thread.
 */
internal class OfflineSpeechReadinessOwner(
    private val context: Context,
) {
    private var component: ComponentName? = null
    private var recognizer: SpeechRecognizer? = null

    /** Asks [service] about its model, keeping the connection only when the request may go ahead. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun ask(
        service: ComponentName,
        onAnswer: (OfflineSpeechModelReadiness) -> Unit,
    ): ConversationDictationTimeoutHandle {
        release()
        val created = SpeechRecognizer.createSpeechRecognizer(context, service)
        component = service
        recognizer = created
        return created.askOfflineSpeechModelReadiness(context) { readiness ->
            if (readiness.blocks) release()
            onAnswer(readiness)
        }
    }

    /** Hands the checked recognizer for [service] to its session, which owns it from then on. */
    fun take(service: ComponentName): SpeechRecognizer? {
        if (component != service) release()
        return recognizer.also {
            recognizer = null
            component = null
        }
    }

    /** Destroys a recognizer that no session took. */
    fun release() {
        runCatching { recognizer?.destroy() }
        recognizer = null
        component = null
    }
}

/** True when starting anyway could only fail, so the user should fix the model first. */
internal val OfflineSpeechModelReadiness.blocks: Boolean
    get() = this != OfflineSpeechModelReadiness.Ready && this != OfflineSpeechModelReadiness.Unknown

/** The dictation failure that explains a blocking answer, or null when recording may start. */
internal val OfflineSpeechModelReadiness.dictationFailure: ConversationDictationFailure?
    get() =
        when (this) {
            OfflineSpeechModelReadiness.Ready, OfflineSpeechModelReadiness.Unknown -> null
            OfflineSpeechModelReadiness.SetupNeeded -> ConversationDictationFailure.SpeechModelNeeded
            OfflineSpeechModelReadiness.DownloadPending -> ConversationDictationFailure.SpeechModelDownloading
            OfflineSpeechModelReadiness.LanguageUnsupported -> ConversationDictationFailure.SpeechLanguageUnsupported
        }

/** The voice-note failure that explains a blocking answer, or null when decoding may start. */
internal val OfflineSpeechModelReadiness.attachmentFailure: AttachmentSpeechFailure?
    get() =
        when (this) {
            OfflineSpeechModelReadiness.Ready, OfflineSpeechModelReadiness.Unknown -> null
            OfflineSpeechModelReadiness.SetupNeeded -> AttachmentSpeechFailure.MODEL_NEEDED
            OfflineSpeechModelReadiness.DownloadPending -> AttachmentSpeechFailure.MODEL_DOWNLOADING
            OfflineSpeechModelReadiness.LanguageUnsupported -> AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED
        }
