package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

internal enum class AttachmentSpeechFailure {
    ANDROID_VERSION,
    PROVIDER_MISSING,
    PROVIDER_OUTDATED,
    PROVIDER_UNAVAILABLE,
    PROVIDER_BUSY,
    MODEL_NEEDED,
    MODEL_DOWNLOADING,
    LANGUAGE_UNSUPPORTED,
    PERMISSION_DENIED,
    AUDIO_REJECTED,
    RECOGNITION_FAILED,
    TIMEOUT,
}

/** [recognizerError] is Android's own code when the provider ended the request, and null for every other cause. */
internal class AttachmentSpeechException(
    val failure: AttachmentSpeechFailure,
    val recognizerError: Int? = null,
) : Exception()

private const val PREPARATION_TIMEOUT_MS = 5L * 60L * 1_000L
private const val PROVIDER_READY_TIMEOUT_MS = 10_000L

// OSTT 0.21.0 documents caller-audio ingestion through EOF without microphone endpointing.
internal const val MIN_FILE_AUDIO_VERSION = 58L

/**
 * Uses only OSTT's explicit service and the supplied PCM; never requests microphone capture.
 *
 * The provider is asked about its speech model first, so a recording is not decoded for a model that is missing.
 * [preferredWords] may help it spell names, and reach it only when the verified build says it accepts them.
 */
internal suspend fun transcribeAttachment(
    context: Context,
    file: File,
    preferredWords: () -> Sequence<String> = { emptySequence() },
): String {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.ANDROID_VERSION)
    }
    val provider =
        withTimeoutOrNull(PREPARATION_TIMEOUT_MS) { withContext(Dispatchers.IO) { findAttachmentProvider(context) } }
            ?: throw AttachmentSpeechException(AttachmentSpeechFailure.TIMEOUT)
    // The whole lifetime, including finally after cancellation, belongs to the main looper.
    return withContext(Dispatchers.Main.immediate) {
        val recognizer = createAttachmentRecognizer(context.applicationContext)
        try {
            recognizer.requireSpeechModel(context)
            recognizeAttachment(context.applicationContext, recognizer, provider, file, preferredWords)
        } finally {
            runCatching { recognizer.destroy() }
        }
    }
}

/** Ends the request before its recording is decoded when the provider says its model cannot take it. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private suspend fun SpeechRecognizer.requireSpeechModel(context: Context) {
    offlineSpeechModelReadiness(context).attachmentFailure?.let { throw AttachmentSpeechException(it) }
}

/** Connects to the verified service only, reporting a refusal as this request's own failure. */
@Suppress("ThrowsCount") // A refused permission and an unusable service need different guidance.
private fun createAttachmentRecognizer(context: Context): SpeechRecognizer =
    try {
        SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService)
    } catch (_: SecurityException) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PERMISSION_DENIED)
    } catch (_: RuntimeException) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_UNAVAILABLE)
    }

@Suppress("ThrowsCount") // Distinguish missing, outdated and unusable providers before decoding.
private fun findAttachmentProvider(context: Context): SpeechProviderInstallation {
    val providers =
        try {
            discoverConversationDictationProviders(context)
        } catch (_: RuntimeException) {
            throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_UNAVAILABLE)
        }
    val provider =
        providers.singleOrNull { it.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE }
            ?: throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_MISSING)
    val choice =
        provider.choices.singleOrNull { it.service == offlineSpeechRecognitionService && it.verifiedOffline }
            ?: throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_UNAVAILABLE)
    if (choice.versionCode < MIN_FILE_AUDIO_VERSION) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_OUTDATED)
    }
    return checkNotNull(choice.offlineInstallation)
}

/** Transcribes [file] through [provider]'s [recognizer] over a pipe and returns the recognized text. */
@Suppress("ThrowsCount") // Every preparation or Binder failure terminates the complete descriptor lifetime.
private suspend fun recognizeAttachment(
    context: Context,
    recognizer: SpeechRecognizer,
    provider: SpeechProviderInstallation,
    file: File,
    preferredWords: () -> Sequence<String>,
): String {
    val pipe =
        try {
            ParcelFileDescriptor.createPipe()
        } catch (_: IOException) {
            throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
        }
    val feed = AttachmentPcmFeed(pipe[1])
    val format = CompletableDeferred<AttachmentPcmFormat>()
    val terminal = CompletableDeferred<String>()
    val listener = AttachmentResultListener(feed, terminal)
    try {
        return coroutineScope {
            val writer =
                launch(Dispatchers.IO) {
                    feedAttachment(file, feed, format, terminal) {
                        withTimeoutOrNull(PROVIDER_READY_TIMEOUT_MS) { listener.awaitReady() }
                            ?: throw AttachmentSpeechException(AttachmentSpeechFailure.TIMEOUT)
                        // The framework queues the bind. Release PCM only after readiness from this session.
                        requireCurrentAttachmentProvider(context, provider)
                    }
                }
            try {
                val pcmFormat =
                    withTimeoutOrNull(PREPARATION_TIMEOUT_MS) { format.await() }
                        ?: throw AttachmentSpeechException(AttachmentSpeechFailure.TIMEOUT)
                awaitAttachmentResult(
                    context = context,
                    limitMs = attachmentRecognitionTimeoutMs(pcmFormat.durationUs),
                    terminal = terminal,
                    prepare = {
                        val wordsLimit =
                            withContext(Dispatchers.IO) {
                                requireCurrentAttachmentProvider(context, provider)
                                context.packageManager.preferredWordsLimit(offlineSpeechRecognitionService)
                            }
                        attachmentSpeechIntent(pipe[0], pcmFormat)
                            .withPreferredWords(preferredSpeechWords(preferredWords(), wordsLimit))
                    },
                ) { intent ->
                    recognizer.setRecognitionListener(listener)
                    recognizer.startListening(intent)
                }
            } finally {
                writer.cancel()
            }
        }
    } finally {
        // coroutineScope has joined the nonblocking writer before either FD can be reused.
        listener.retire()
        runCatching { recognizer.cancel() }
        runCatching { recognizer.destroy() }
        feed.close()
        // startListening queues Binder marshalling; the original read FD must survive until here.
        runCatching { pipe[0].close() }
    }
}

/**
 * Sends the request [prepare] builds with [start] and waits for its text, or for the most specific reason it failed.
 *
 * [limitMs] bounds the wait for an outcome only. An outcome that arrived in time stands, and asking why it failed has
 * its own limit, so a known failure never turns into a timeout.
 */
internal suspend fun awaitAttachmentResult(
    context: Context,
    limitMs: Long,
    terminal: Deferred<String>,
    prepare: suspend () -> Intent,
    start: (Intent) -> Unit,
): String {
    var request: OfflineSpeechRequest? = null
    try {
        withTimeoutOrNull(limitMs) {
            val intent = prepare()
            request = OfflineSpeechRequests.process.begin()
            sendAttachmentRequest(intent, start)
            terminal.join()
        }
        // The outcome can arrive with the limit, before this resumes, so only a missing one is a timeout.
        if (!terminal.isCompleted) throw AttachmentSpeechException(AttachmentSpeechFailure.TIMEOUT)
        return terminal.await()
    } catch (failure: AttachmentSpeechException) {
        // The provider keeps only the latest failure, so ask before this request is torn down.
        throw failure.explained(context, request)
    } finally {
        request?.let(OfflineSpeechRequests.process::end)
    }
}

/** Hands [intent] to the recognizer with [start], reporting a refusal as this request's own failure. */
private fun sendAttachmentRequest(
    intent: Intent,
    start: (Intent) -> Unit,
) {
    try {
        start(intent)
    } catch (_: SecurityException) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PERMISSION_DENIED)
    } catch (_: RuntimeException) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_UNAVAILABLE)
    }
}

/** The provider's own cause of this failure when it names one within the lookup's limit, or this failure again. */
private suspend fun AttachmentSpeechException.explained(
    context: Context,
    request: OfflineSpeechRequest?,
): AttachmentSpeechException {
    if (request == null || recognizerError == null) return this
    val reason = awaitOfflineSpeechFailureReason(context, request, recognizerError)
    return reason?.let { AttachmentSpeechException(it.attachmentFailure) } ?: this
}

/** Fails when the installed provider is no longer the one this transcription verified. */
private fun requireCurrentAttachmentProvider(
    context: Context,
    expected: SpeechProviderInstallation,
) {
    if (findAttachmentProvider(context) != expected) {
        throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_UNAVAILABLE)
    }
}

private data class AttachmentPcmFormat(
    val sampleRateHz: Int,
    val channelCount: Int,
    val durationUs: Long,
)

/** Publishes the stream format, waits for the verified provider, then feeds PCM through decoder EOS. */
@Suppress("ThrowsCount", "TooGenericExceptionCaught") // Wake both waiters on failure; never accept partial audio.
private suspend fun feedAttachment(
    file: File,
    feed: AttachmentPcmFeed,
    format: CompletableDeferred<AttachmentPcmFormat>,
    terminal: CompletableDeferred<String>,
    awaitTrustedProvider: suspend () -> Unit,
) {
    try {
        var firstFormat: AttachmentPcmFormat? = null
        feed.prepare()
        decodeAttachmentPcm(file) { chunk ->
            val hasLayout = chunk.sampleRateHz > 0 && chunk.channelCount > 0
            if (!hasLayout ||
                chunk.bytes.isEmpty() ||
                chunk.bytes.size.toLong() % (chunk.channelCount.toLong() * 2L) != 0L
            ) {
                throw IOException("Invalid decoded attachment PCM format")
            }
            val expected = firstFormat
            if (expected == null) {
                val currentFormat = AttachmentPcmFormat(chunk.sampleRateHz, chunk.channelCount, chunk.durationUs)
                firstFormat = currentFormat
                format.complete(currentFormat)
                awaitTrustedProvider()
            } else if (expected.sampleRateHz != chunk.sampleRateHz || expected.channelCount != chunk.channelCount) {
                throw IOException("Attachment PCM format changed during decoding")
            }
            feed.write(chunk.bytes)
        }
        if (firstFormat == null) throw IOException("Attachment contains no decoded PCM")
        // Only successful decoder EOS may close a complete utterance; not an individual chunk.
        feed.finish()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Wake both the pre-first-chunk handshake and an already-started recognition session.
        format.completeExceptionally(failure)
        terminal.completeExceptionally(failure)
    } finally {
        feed.close()
    }
}

private fun attachmentSpeechIntent(
    source: ParcelFileDescriptor,
    format: AttachmentPcmFormat,
): Intent =
    conversationDictationRecognitionIntent().apply {
        // Offline preference is advisory; only the explicitly selected OSTT service receives this.
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, format.channelCount)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, format.sampleRateHz)
    }

private class AttachmentPcmFeed(
    private val sink: ParcelFileDescriptor,
) {
    private val lock = Any()
    private var closed = false
    private var complete = false
    private var started = false

    fun fullyFed(): Boolean = synchronized(lock) { complete }

    fun prepare() {
        try {
            val descriptor = sink.fileDescriptor
            val flags = Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0)
            Os.fcntlInt(descriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        } catch (_: ErrnoException) {
            throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
        }
    }

    /** Writes a decoded chunk, carrying the first accepted write across chunks. */
    @Suppress("ThrowsCount") // Preserve cancellation and distinguish blocked writes from rejected audio.
    suspend fun write(bytes: ByteArray) {
        try {
            val descriptor = sink.fileDescriptor
            writeAttachmentPcm(bytes.size, started) { offset, count ->
                try {
                    Os.write(descriptor, bytes, offset, count)
                } catch (failure: ErrnoException) {
                    if (failure.errno != OsConstants.EAGAIN && failure.errno != OsConstants.EINTR) throw failure
                    0
                }
            }
            started = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ErrnoException) {
            throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
        } catch (_: RuntimeException) {
            throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
        }
    }

    suspend fun finish() {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            // Serialize EOF and its completion marker with provider terminal callbacks.
            try {
                sink.close()
            } catch (_: IOException) {
                throw AttachmentSpeechException(AttachmentSpeechFailure.AUDIO_REJECTED)
            }
            closed = true
            complete = true
        }
    }

    fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                runCatching { sink.close() }
            }
        }
    }
}

@Suppress("TooManyFunctions") // RecognitionListener requires all callbacks, even unused ones.
private class AttachmentResultListener(
    private val feed: AttachmentPcmFeed,
    private val terminal: CompletableDeferred<String>,
) : RecognitionListener {
    private val ready = CompletableDeferred<Unit>()
    private var retired = false

    fun retire() {
        retired = true
    }

    suspend fun awaitReady() = ready.await()

    override fun onReadyForSpeech(params: Bundle?) {
        if (!retired) ready.complete(Unit)
    }

    override fun onBeginningOfSpeech() = Unit

    override fun onRmsChanged(rmsdB: Float) = Unit

    override fun onBufferReceived(buffer: ByteArray?) = Unit

    override fun onEndOfSpeech() = Unit

    override fun onPartialResults(partialResults: Bundle?) = Unit

    override fun onEvent(
        eventType: Int,
        params: Bundle?,
    ) = Unit

    override fun onResults(results: Bundle?) {
        if (retired) return
        if (!feed.fullyFed()) {
            fail(AttachmentSpeechFailure.AUDIO_REJECTED)
            return
        }
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }
        if (text == null) fail(AttachmentSpeechFailure.RECOGNITION_FAILED) else terminal.complete(text.trim())
    }

    /** Ends the request with what can be done about [error], asking the provider why when it may know more. */
    override fun onError(error: Int) {
        if (retired) return
        val failure =
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                ->
                    if (feed.fullyFed()) {
                        // OSTT documents no-match as unrecognized audio, not proof of silence.
                        AttachmentSpeechFailure.RECOGNITION_FAILED
                    } else {
                        AttachmentSpeechFailure.AUDIO_REJECTED
                    }
                SpeechRecognizer.ERROR_AUDIO,
                SpeechRecognizer.ERROR_CLIENT,
                -> AttachmentSpeechFailure.AUDIO_REJECTED
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> AttachmentSpeechFailure.PERMISSION_DENIED
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> AttachmentSpeechFailure.PROVIDER_BUSY
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> AttachmentSpeechFailure.PROVIDER_UNAVAILABLE
                else -> AttachmentSpeechFailure.RECOGNITION_FAILED
            }
        fail(failure, recognizerError = error)
    }

    /** Fails the transcription with [failure] unless this reader has retired. */
    private fun fail(
        failure: AttachmentSpeechFailure,
        recognizerError: Int? = null,
    ) {
        if (!retired) terminal.completeExceptionally(AttachmentSpeechException(failure, recognizerError))
    }
}
