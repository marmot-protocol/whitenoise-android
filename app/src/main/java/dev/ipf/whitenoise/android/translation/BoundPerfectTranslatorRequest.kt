package dev.ipf.whitenoise.android.translation

import app.offlinetranslator.aidl.ITranslationCallback
import app.offlinetranslator.aidl.ITranslationService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicReference

private const val PERFECT_PROTOCOL_VERSION = 1
internal const val PERFECT_MAX_INPUT_CHARS = 8_000
private const val RETIRED_REQUEST = ""

/** Check the capability before handing over text, then accept the one response to this request. */
internal suspend fun translateOnBoundPerfectTranslator(
    service: ITranslationService,
    text: String,
    source: String,
    target: String,
    beforeTextSubmission: () -> Unit = {},
    prepareSubmission: suspend (CompletableDeferred<*>) -> Unit,
): String {
    if (text.length > PERFECT_MAX_INPUT_CHARS) throw TranslationException(TranslationFailure.INPUT_TOO_LONG)
    val noteSubmission = currentCoroutineContext()[PerfectTranslationDeadline]?.submissionObserver()
    val result = CompletableDeferred<PerfectTranslationResult>()
    val requestId = AtomicReference<String?>(null)
    var completed = false
    try {
        prepareSubmission(result)
        val from = perfectTranslatorCode(source)
        val to = perfectTranslatorCode(target)
        checkPerfectTranslatorReadiness(service, from, to)
        prepareSubmission(result)
        if (!result.isActive) result.await()
        val callback = perfectCallback(result)
        val id =
            runTranslatorBinderCall(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) {
                beforeTextSubmission()
                noteSubmission?.invoke()
                val submitted = perfectRequestId(service.translate(text, from, to, callback))
                // The caller can time out before this synchronous transaction returns its ID.
                if (!requestId.compareAndSet(null, submitted)) runCatching { service.cancel(submitted) }
                submitted
            }
        val reply = result.await()
        if (reply.requestId != id) throw TranslationException(TranslationFailure.ENGINE)
        completed = true
        return reply.text.getOrThrow()
    } finally {
        result.cancel()
        val id = requestId.getAndSet(RETIRED_REQUEST)
        if (!completed && id != null) {
            cancelTranslatorRequest(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) { service.cancel(id) }
        }
    }
}

/** A missing or malformed ID cannot be matched to a result or cancelled. */
private fun perfectRequestId(id: String?): String {
    if (id.isNullOrBlank()) throw TranslationException(TranslationFailure.ENGINE)
    return id
}

/** Check the bound service without submitting message text. */
private suspend fun checkPerfectTranslatorReadiness(
    service: ITranslationService,
    source: String,
    target: String,
) {
    val failure =
        runTranslatorBinderCall(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) {
            when {
                service.protocolVersion != PERFECT_PROTOCOL_VERSION -> TranslationFailure.INCOMPATIBLE_ENGINE
                !service.isModelInstalled -> TranslationFailure.MODEL_MISSING
                else -> {
                    val languages = service.supportedLanguages.orEmpty().toSet()
                    when {
                        target !in languages -> TranslationFailure.UNSUPPORTED_LANGUAGE
                        source.isNotEmpty() && source !in languages -> TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE
                        else -> null
                    }
                }
            }
        }
    if (failure != null) throw TranslationException(failure)
}

/** Only equivalent language codes are mapped; a distinct unsupported dialect is rejected. */
internal fun perfectTranslatorCode(code: String): String =
    when (code) {
        "nb" -> "no"
        "tl" -> "fil"
        "zh_hant" -> "zh-TW"
        else -> code
    }

private data class PerfectTranslationResult(
    val requestId: String?,
    val text: Result<String>,
)

/** Retain only validated text or a White Noise error code. Provider diagnostics may contain the input. */
private fun perfectCallback(result: CompletableDeferred<PerfectTranslationResult>): ITranslationCallback.Stub =
    object : ITranslationCallback.Stub() {
        /** Keep the callback ID and bounded text until the submission returns its matching ID. */
        override fun onTranslationResult(
            requestId: String?,
            translatedText: String?,
            detectedSourceLanguage: String?,
        ) {
            val text = translatedText?.takeIf { it.isNotBlank() && it.length <= MAX_TRANSLATION_TEXT }
            val outcome =
                text?.let { Result.success(it) }
                    ?: Result.failure(TranslationException(TranslationFailure.ENGINE))
            result.complete(PerfectTranslationResult(requestId, outcome))
        }

        /** Translate provider codes into local errors and discard diagnostics that could contain message text. */
        override fun onTranslationError(
            requestId: String?,
            errorCode: Int,
            errorMessage: String?,
        ) {
            val failure =
                when (errorCode) {
                    PERFECT_ERROR_EMPTY_INPUT -> TranslationFailure.INVALID_REQUEST
                    PERFECT_ERROR_INPUT_TOO_LONG -> TranslationFailure.INPUT_TOO_LONG
                    PERFECT_ERROR_UNSUPPORTED_LANGUAGE -> TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE
                    PERFECT_ERROR_MODEL_NOT_DOWNLOADED -> TranslationFailure.MODEL_MISSING
                    PERFECT_ERROR_BUSY -> TranslationFailure.ENGINE_BUSY
                    PERFECT_ERROR_TIMEOUT -> TranslationFailure.TIMEOUT
                    else -> TranslationFailure.ENGINE
                }
            result.complete(PerfectTranslationResult(requestId, Result.failure(TranslationException(failure))))
        }
    }

private const val PERFECT_ERROR_EMPTY_INPUT = 1
private const val PERFECT_ERROR_INPUT_TOO_LONG = 2
private const val PERFECT_ERROR_UNSUPPORTED_LANGUAGE = 3
private const val PERFECT_ERROR_MODEL_NOT_DOWNLOADED = 4
private const val PERFECT_ERROR_BUSY = 5
private const val PERFECT_ERROR_TIMEOUT = 7
