package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.R

internal const val PERFECT_TRANSLATOR_PACKAGE = "app.offlinetranslator"
internal const val PERFECT_TRANSLATOR_ACTION = "app.offlinetranslator.action.TRANSLATE_SERVICE"
internal const val PERFECT_TRANSLATOR_DESCRIPTOR = "app.offlinetranslator.aidl.ITranslationService"
internal const val PERFECT_TRANSLATOR_SIGNER = "110a3c62e1f70810ff43ff3e689a2b7674eddcd6fea7ec6a4b7bc69681502860"
private const val OFFLINE_TRANSLATOR_TIMEOUT_MS = 30_000L

// Protocol v1 allows 120 seconds for inference. White Noise also budgets for queuing and binding.
private const val PERFECT_TRANSLATOR_TIMEOUT_MS = 150_000L

/** The supported services and the Android identities a request may bind to. */
internal enum class TranslationProvider(
    val packageName: String,
    val action: String,
    val signer: String,
    val descriptor: String,
    val requestTimeoutMs: Long,
) {
    OFFLINE_TRANSLATOR(
        OFFLINE_TRANSLATOR_PACKAGE,
        OFFLINE_TRANSLATOR_ACTION,
        OFFLINE_TRANSLATOR_SIGNER,
        OFFLINE_TRANSLATOR_ACTION,
        OFFLINE_TRANSLATOR_TIMEOUT_MS,
    ),
    PERFECT_OFFLINE_TRANSLATOR(
        PERFECT_TRANSLATOR_PACKAGE,
        PERFECT_TRANSLATOR_ACTION,
        PERFECT_TRANSLATOR_SIGNER,
        PERFECT_TRANSLATOR_DESCRIPTOR,
        PERFECT_TRANSLATOR_TIMEOUT_MS,
    ),
}

/** Recovery messages specific to Perfect's service and model catalog. */
internal fun perfectFailureResource(failure: TranslationFailure): Int? =
    when (failure) {
        TranslationFailure.MISSING_ENGINE -> R.string.translation_install_perfect
        TranslationFailure.INCOMPATIBLE_ENGINE -> R.string.translation_perfect_incompatible
        TranslationFailure.CONNECTION -> R.string.translation_perfect_connection_failed
        TranslationFailure.SERVICE_DIED, TranslationFailure.TIMEOUT -> R.string.translation_perfect_stopped
        TranslationFailure.MODEL_MISSING -> R.string.translation_perfect_model_missing
        TranslationFailure.UNSUPPORTED_LANGUAGE -> R.string.translation_perfect_unsupported_language
        TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE -> R.string.translation_perfect_unsupported_source
        TranslationFailure.UNSUPPORTED_REQUEST_LANGUAGE -> R.string.translation_perfect_unsupported_request_language
        TranslationFailure.INPUT_TOO_LONG -> R.string.translation_perfect_input_too_long
        TranslationFailure.ENGINE_BUSY, TranslationFailure.REQUEST_DEADLINE -> R.string.translation_perfect_busy
        else -> null
    }
