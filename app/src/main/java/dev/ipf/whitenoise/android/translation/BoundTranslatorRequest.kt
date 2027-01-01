package dev.ipf.whitenoise.android.translation

import dev.davidv.translator.ErrorType
import dev.davidv.translator.ITranslationCallback
import dev.davidv.translator.ITranslationService
import dev.davidv.translator.TranslationError
import kotlinx.coroutines.CompletableDeferred

/**
 * Check the selected direction against the known catalog for [engineVersion] before sending text. The
 * legacy readiness probe stays on the verified binding and shares the request's deadline.
 */
@Suppress("LongParameterList") // The engine version travels with the request it gates, not with the binding.
internal suspend fun translateOnBoundTranslator(
    service: ITranslationService,
    engineVersion: String,
    text: String,
    source: String,
    target: String,
    beforeTextSubmission: () -> Unit = {},
    prepareSubmission: suspend (CompletableDeferred<String>) -> Unit,
): String {
    OfflineTranslatorLanguageCatalog.requestFailure(engineVersion, source, target)?.let { failure ->
        throw TranslationException(failure)
    }
    if (OfflineTranslatorLanguageCatalog.needsCatalogProbe(engineVersion)) {
        awaitLegacyCatalog(service, prepareSubmission)
    }
    val result = CompletableDeferred<String>()
    try {
        prepareSubmission(result)
        val callback = translationCallback(result)
        runTranslatorBinderCall(TranslationProvider.OFFLINE_TRANSLATOR) {
            beforeTextSubmission()
            service.translate(text, source, target, callback)
        }
        return result.await()
    } finally {
        result.cancel()
    }
}

/** Wait for the legacy service to finish loading its catalog before submitting message text. */
private suspend fun awaitLegacyCatalog(
    service: ITranslationService,
    prepareSubmission: suspend (CompletableDeferred<String>) -> Unit,
) {
    val ready = CompletableDeferred<String>()
    try {
        prepareSubmission(ready)
        // Legacy services resolve language codes before waiting for their catalog. Wait for
        // the empty request's callback before sending message text on the same binding.
        runTranslatorBinderCall(TranslationProvider.OFFLINE_TRANSLATOR) {
            service.translate("", "", "", catalogReadyCallback(ready))
        }
        ready.await()
    } finally {
        ready.cancel()
    }
}

private fun catalogReadyCallback(ready: CompletableDeferred<String>): ITranslationCallback.Stub =
    object : ITranslationCallback.Stub() {
        override fun onTranslationResult(translatedText: String?) {
            if (translatedText == "") {
                ready.complete("")
            } else {
                ready.completeExceptionally(TranslationException(TranslationFailure.ENGINE))
            }
        }

        override fun onTranslationError(error: TranslationError?) {
            // Empty input normally cannot be detected. These callbacks occur only after
            // the engine's language-availability check finishes; neither is user output.
            when (error?.type) {
                ErrorType.COULD_NOT_DETECT_LANGUAGE, ErrorType.DETECTED_BUT_UNAVAILABLE -> ready.complete("")
                else -> ready.completeExceptionally(TranslationException(TranslationFailure.ENGINE))
            }
        }
    }

private fun translationCallback(result: CompletableDeferred<String>): ITranslationCallback.Stub =
    object : ITranslationCallback.Stub() {
        override fun onTranslationResult(translatedText: String?) {
            val text = translatedText?.takeIf { it.isNotBlank() && it.length <= MAX_TRANSLATION_TEXT }
            if (text == null) {
                result.completeExceptionally(TranslationException(TranslationFailure.ENGINE))
            } else {
                result.complete(text)
            }
        }

        override fun onTranslationError(error: TranslationError?) {
            val failure =
                when (error?.type) {
                    ErrorType.COULD_NOT_DETECT_LANGUAGE -> TranslationFailure.DETECTION
                    ErrorType.DETECTED_BUT_UNAVAILABLE -> TranslationFailure.SOURCE_MODEL
                    else -> TranslationFailure.ENGINE
                }
            // Engine message/language payloads are never retained, displayed or logged.
            result.completeExceptionally(TranslationException(failure))
        }
    }
