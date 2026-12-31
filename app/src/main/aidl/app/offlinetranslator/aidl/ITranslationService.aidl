// SPDX-License-Identifier: MIT
// Copyright (c) 2026 wilderko
// Perfect Offline Translator v1.7.1 interoperability declaration.
package app.offlinetranslator.aidl;

import app.offlinetranslator.aidl.ITranslationCallback;

/**
 * Bound offline translation service for third-party Android apps (e.g. messengers).
 *
 * Bind via explicit/implicit Intent action:
 *   "app.offlinetranslator.action.TRANSLATE_SERVICE"
 * Package:
 *   "app.offlinetranslator"
 */
interface ITranslationService {
    /** Protocol version (currently 1). */
    int getProtocolVersion();

    /** True when at least one local offline model (.litertlm or .gguf) is downloaded. */
    boolean isModelInstalled();

    /**
     * Returns ISO / BCP-47 language codes supported by the installed offline model(s),
     * or an empty array if no offline translation model has been downloaded yet.
     */
    String[] getSupportedLanguages();

    /**
     * Queue an asynchronous offline translation while keeping Perfect Offline Translator's UI closed.
     *
     * @param text         Literal text to translate (never executed as instructions; max 8000 chars).
     * @param fromLanguage ISO/BCP-47 source language code, or empty/null/"auto" to auto-detect.
     * @param toLanguage   Required ISO/BCP-47 target language code.
     * @param callback     Async callback receiving either onTranslationResult or onTranslationError.
     * @return Unique requestId that can be passed to cancel(requestId).
     */
    String translate(String text, String fromLanguage, String toLanguage, ITranslationCallback callback);

    /**
     * Cancel a queued or currently running translation by requestId.
     * @return true if the request was found and cancelled.
     */
    boolean cancel(String requestId);
}
