package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.currentCoroutineContext

internal enum class TranslationTrust { LOCAL, NETWORK_CAPABLE }

internal enum class TranslationFailure {
    MISSING_ENGINE,
    UNVERIFIED_ENGINE,
    INCOMPATIBLE_ENGINE,
    CONNECTION,
    SERVICE_DIED,
    TIMEOUT,
    REQUEST_DEADLINE,
    DETECTION,
    SOURCE_MODEL,
    MODEL_MISSING,
    UNSUPPORTED_LANGUAGE,
    UNSUPPORTED_MESSAGE_LANGUAGE,
    UNSUPPORTED_REQUEST_LANGUAGE,
    INPUT_TOO_LONG,
    ENGINE_BUSY,
    ENGINE,
    ENGINE_UPDATE_REQUIRED,
    INVALID_REQUEST,
    CONSENT_REQUIRED,
}

internal class TranslationException(
    val failure: TranslationFailure,
) : Exception(failure.name)

internal data class TranslationEngineIdentity(
    val packageName: String,
    val signer: String,
    val version: Long,
)

internal interface TranslationEngine {
    val identity: TranslationEngineIdentity
    val trust: TranslationTrust

    suspend fun translate(
        text: String,
        source: String,
        target: String,
    ): String
}

internal suspend fun translateWithPrivacyGate(
    engine: TranslationEngine,
    text: String,
    source: String,
    target: String,
    acknowledgedIdentity: TranslationEngineIdentity? = null,
): String {
    validateTranslationInput(text, source, target)
    if (engine.trust == TranslationTrust.NETWORK_CAPABLE && acknowledgedIdentity != engine.identity) {
        throw TranslationException(TranslationFailure.CONSENT_REQUIRED)
    }
    val perfect = engine.identity.packageName == PERFECT_TRANSLATOR_PACKAGE
    val deadline =
        if (perfect && currentCoroutineContext()[PerfectTranslationDeadline] == null) {
            PerfectTranslationDeadline()
        } else {
            null
        }
    val translate: suspend () -> String = {
        val inputLimit = if (perfect) PERFECT_MAX_INPUT_CHARS else null
        translateKeepingProtectedSpans(text, inputLimit) { engine.translate(it, source, target) }
    }
    return (if (deadline == null) translate() else deadline.within(translate)).also {
        if (it.isBlank() || it.length > MAX_TRANSLATION_TEXT) throw TranslationException(TranslationFailure.ENGINE)
    }
}

/** Bounded text and an engine-catalog pair are required, so no unreviewed language code reaches any provider. */
private fun validateTranslationInput(
    text: String,
    source: String,
    target: String,
) {
    if (!text.isTranslatable() || !OfflineTranslatorLanguageCatalog.supportsRequest(source, target)) {
        throw TranslationException(TranslationFailure.INVALID_REQUEST)
    }
}

/** Whether the translator can be asked about this text: it is not blank and not longer than one request may be. */
internal fun String.isTranslatable(): Boolean = isNotBlank() && length <= MAX_TRANSLATION_TEXT

internal const val MAX_TRANSLATION_TEXT = 16_384
