// SPDX-License-Identifier: MIT
// Copyright (c) 2026 wilderko
// Perfect Offline Translator v1.7.1 interoperability declaration.
package app.offlinetranslator.aidl;

/**
 * Asynchronous callback delivered by Perfect Offline Translator's bound translation service.
 *
 * Typed errorCode values:
 *   1 = ERROR_EMPTY_INPUT
 *   2 = ERROR_INPUT_TOO_LONG
 *   3 = ERROR_UNSUPPORTED_LANGUAGE
 *   4 = ERROR_MODEL_NOT_DOWNLOADED
 *   5 = ERROR_BUSY
 *   6 = ERROR_CANCELLED
 *   7 = ERROR_TIMEOUT
 *   8 = ERROR_ENGINE_FAILURE
 */
oneway interface ITranslationCallback {
    void onTranslationResult(String requestId, String translatedText, String detectedSourceLanguage);
    void onTranslationError(String requestId, int errorCode, String errorMessage);
}
