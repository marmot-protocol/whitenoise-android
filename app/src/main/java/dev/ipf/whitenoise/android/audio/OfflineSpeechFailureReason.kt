package dev.ipf.whitenoise.android.audio

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/** Where verified Offline Speech to Text says why this app's latest request failed. It never holds text or audio. */
internal const val OFFLINE_SPEECH_FAILURE_AUTHORITY = "$OFFLINE_SPEECH_TO_TEXT_PACKAGE.failure"
internal const val OFFLINE_SPEECH_FAILURE_COLUMN_REASON = "reason"
internal const val OFFLINE_SPEECH_FAILURE_COLUMN_AGE_MILLIS = "age_ms"

/** The answer is local and tiny, so a provider that needs longer leaves the plain Android error in charge. */
internal const val OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS = 1_000L

/** Slack between the provider recording a failure and this app hearing about it. */
private const val FAILURE_DELIVERY_SLACK_MILLIS = 2_000L

/** Android errors that cover several causes. Every other code already names its own. */
private val ambiguousRecognizerErrors =
    setOf(
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
        SpeechRecognizer.ERROR_AUDIO,
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
    )

/**
 * A cause the provider documents, with the Android errors it may explain.
 *
 * [wire] names are the provider's stable contract. A name or pairing outside this list is ignored, so a newer or
 * mismatched reason never replaces the error Android reported.
 */
internal enum class OfflineSpeechFailureReason(
    val wire: String,
    val explains: Set<Int>,
) {
    NoModel("no_model", modelErrors),
    ModelLoadFailed("model_load_failed", modelErrors),
    LanguageNotSupported("language_not_supported", modelErrors),
    EngineFailed("engine_failed", setOf(SpeechRecognizer.ERROR_SERVER)),
    JobLost("job_lost", setOf(SpeechRecognizer.ERROR_SERVER)),
    ServiceStopped("service_stopped", setOf(SpeechRecognizer.ERROR_SERVER)),
    Busy("busy", setOf(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)),
    MicrophoneUnavailable("mic_unavailable", setOf(SpeechRecognizer.ERROR_AUDIO)),
    InputFailed("input_failed", setOf(SpeechRecognizer.ERROR_AUDIO)),
    ;

    /** The dictation failure whose recovery can clear this cause. */
    val dictationFailure: ConversationDictationFailure
        get() =
            when (this) {
                NoModel, ModelLoadFailed -> ConversationDictationFailure.SpeechModelNeeded
                LanguageNotSupported -> ConversationDictationFailure.SpeechLanguageUnsupported
                ServiceStopped -> ConversationDictationFailure.ProviderDisconnected
                Busy -> ConversationDictationFailure.RecognizerBusy
                MicrophoneUnavailable -> ConversationDictationFailure.MicrophoneInUse
                // The model is set up and the recording is kept, so trying the same audio again is the recovery.
                EngineFailed, JobLost, InputFailed -> ConversationDictationFailure.Unknown
            }

    /** The voice-note failure whose recovery can clear this cause. */
    val attachmentFailure: AttachmentSpeechFailure
        get() =
            when (this) {
                NoModel, ModelLoadFailed -> AttachmentSpeechFailure.MODEL_NEEDED
                LanguageNotSupported -> AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED
                ServiceStopped -> AttachmentSpeechFailure.PROVIDER_UNAVAILABLE
                Busy -> AttachmentSpeechFailure.PROVIDER_BUSY
                MicrophoneUnavailable, InputFailed -> AttachmentSpeechFailure.AUDIO_REJECTED
                EngineFailed, JobLost -> AttachmentSpeechFailure.RECOGNITION_FAILED
            }
}

/** Codes a missing or unusable model arrives with, including the coarse one older providers send. */
private val modelErrors: Set<Int>
    get() = setOf(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_SERVER)

/**
 * One recognition request to the offline provider, from its start until its error has been explained.
 *
 * The provider keeps only this app's latest failure. A request that shared any of its lifetime with another one is
 * [contested] for good, because the stored reason could belong to either.
 */
internal class OfflineSpeechRequest(
    val startedAtMillis: Long,
    @Volatile var contested: Boolean,
)

/** Every request this process has open with the offline provider, whether dictation or a voice note made it. */
internal class OfflineSpeechRequests {
    private val open = mutableSetOf<OfflineSpeechRequest>()

    /** Opens a request immediately before it is sent, marking it and any other open one as contested. */
    @Synchronized
    fun begin(startedAtMillis: Long = SystemClock.elapsedRealtime()): OfflineSpeechRequest {
        open.forEach { it.contested = true }
        return OfflineSpeechRequest(startedAtMillis, contested = open.isNotEmpty()).also(open::add)
    }

    /** Closes [request] once its outcome is known. */
    @Synchronized
    fun end(request: OfflineSpeechRequest) {
        open -= request
    }

    companion object {
        /** Dictation and voice-note transcription share the provider, so they share this record. */
        val process = OfflineSpeechRequests()
    }
}

/**
 * One row of the provider's answer. [wire] is untrusted until [offlineSpeechFailureReason] accepts it.
 *
 * The provider measures [ageMillis] at some point after it was asked at [askedAtMillis], which this app cannot see.
 */
internal data class OfflineSpeechFailureRow(
    val wire: String,
    val ageMillis: Long,
    val askedAtMillis: Long,
) {
    /** The earliest the failure can have been recorded, so a slow answer never makes an old one look recent. */
    val recordedAtMillis: Long
        get() = askedAtMillis - ageMillis
}

/**
 * Accepts [row] only as the explanation of [request]'s own [errorCode].
 *
 * The request must have been alone with the provider, the failure must have been recorded after it started and
 * about when its error arrived at [failedAtMillis], and the reason must be one that this Android error can mean.
 */
internal fun offlineSpeechFailureReason(
    row: OfflineSpeechFailureRow?,
    request: OfflineSpeechRequest,
    errorCode: Int,
    failedAtMillis: Long,
): OfflineSpeechFailureReason? {
    if (row == null) return null
    val oldest = maxOf(request.startedAtMillis, failedAtMillis - FAILURE_DELIVERY_SLACK_MILLIS)
    val fresh = row.ageMillis >= 0L && row.recordedAtMillis >= oldest
    return OfflineSpeechFailureReason.entries
        .firstOrNull { it.wire == row.wire }
        ?.takeIf { fresh && !request.contested && errorCode in it.explains }
}

/**
 * Asks the verified provider why [request] just failed with [errorCode], without blocking the main thread.
 *
 * [onAnswer] runs once on the main thread, with null whenever the plain Android error should stand. The returned
 * handle drops a late answer. Only a request to the verified provider may be asked about.
 */
internal fun askOfflineSpeechFailureReason(
    context: Context,
    request: OfflineSpeechRequest,
    errorCode: Int,
    onAnswer: (OfflineSpeechFailureReason?) -> Unit,
): ConversationDictationTimeoutHandle {
    if (errorCode !in ambiguousRecognizerErrors || request.contested) {
        onAnswer(null)
        return ConversationDictationTimeoutHandle {}
    }
    val failedAt = SystemClock.elapsedRealtime()
    val handler = Handler(Looper.getMainLooper())
    val settled = AtomicBoolean(false)
    val signal = CancellationSignal()

    /** Applies the first answer, whichever of the provider and the deadline produced it. */
    fun settle(reason: OfflineSpeechFailureReason?) {
        if (!settled.compareAndSet(false, true)) return
        handler.removeCallbacksAndMessages(null)
        conversationDictationDiagnostic("event=failure_reason code=$errorCode result=${reason?.name ?: "none"}")
        onAnswer(reason)
    }
    handler.postDelayed(
        {
            settle(null)
            signal.cancel()
        },
        OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS,
    )
    thread(name = "speech-failure-reason", isDaemon = true) {
        val row = runCatching { context.readOfflineSpeechFailure(signal) }.getOrNull()
        handler.post { settle(offlineSpeechFailureReason(row, request, errorCode, failedAt)) }
    }
    return ConversationDictationTimeoutHandle {
        settled.set(true)
        handler.removeCallbacksAndMessages(null)
        signal.cancel()
    }
}

/** Suspending form of [askOfflineSpeechFailureReason] for a caller that already runs on the main thread. */
internal suspend fun awaitOfflineSpeechFailureReason(
    context: Context,
    request: OfflineSpeechRequest,
    errorCode: Int,
): OfflineSpeechFailureReason? =
    suspendCancellableCoroutine { continuation ->
        val question = askOfflineSpeechFailureReason(context, request, errorCode) { continuation.resume(it) }
        continuation.invokeOnCancellation { question.cancel() }
    }

/**
 * Reads the one row, or null when the installed provider publishes none.
 *
 * The authority must belong to the signer-verified package, because an older provider leaves the name free for
 * another app to claim. The unstable client keeps a crashing provider from taking this process with it.
 */
private fun Context.readOfflineSpeechFailure(signal: CancellationSignal): OfflineSpeechFailureRow? {
    val owner = packageManager.resolveContentProvider(OFFLINE_SPEECH_FAILURE_AUTHORITY, 0)?.packageName
    val trusted = owner == OFFLINE_SPEECH_TO_TEXT_PACKAGE && packageManager.hasVerifiedOfflineSpeechProvider()
    if (!trusted) return null
    return contentResolver.acquireUnstableContentProviderClient(OFFLINE_SPEECH_FAILURE_AUTHORITY)?.use { client ->
        client.readOfflineSpeechFailure(signal)
    }
}

/** Asks for only the columns this app uses, and returns null when the provider has no failure to report. */
private fun ContentProviderClient.readOfflineSpeechFailure(signal: CancellationSignal): OfflineSpeechFailureRow? {
    val columns = arrayOf(OFFLINE_SPEECH_FAILURE_COLUMN_REASON, OFFLINE_SPEECH_FAILURE_COLUMN_AGE_MILLIS)
    val askedAt = SystemClock.elapsedRealtime()
    return query(offlineSpeechFailureUri, columns, null, null, null, signal)?.use { cursor ->
        if (cursor.moveToFirst()) {
            OfflineSpeechFailureRow(
                wire = cursor.getString(cursor.getColumnIndexOrThrow(OFFLINE_SPEECH_FAILURE_COLUMN_REASON)).orEmpty(),
                ageMillis = cursor.getLong(cursor.getColumnIndexOrThrow(OFFLINE_SPEECH_FAILURE_COLUMN_AGE_MILLIS)),
                askedAtMillis = askedAt,
            )
        } else {
            null
        }
    }
}

private val offlineSpeechFailureUri: Uri
    get() =
        Uri
            .Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(OFFLINE_SPEECH_FAILURE_AUTHORITY)
            .appendPath("last")
            .build()
