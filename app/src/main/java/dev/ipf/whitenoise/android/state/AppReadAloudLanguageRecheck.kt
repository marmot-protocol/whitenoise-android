package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import java.util.Locale

/** True while a language recheck is pending or the attached engine was checked for another device language. */
internal fun AppReadAloud.ttsVoiceCheckIsStale(): Boolean {
    val checked = ttsResolution?.takeIf { it.handle != null }?.checkedLanguage
    return ttsLanguageRecheckPending || (checked != null && checked.language != Locale.getDefault().language)
}

/**
 * True when a discovery after a device language change got no connection. A still-current engine is retained;
 * otherwise the discovered availability is published without a handle. The next start rechecks. Engines that need
 * the user's choice ([choiceRequired]) are not a failure: Read Aloud settings can offer the choice.
 */
internal fun AppReadAloud.languageRecheckFailed(
    replacement: TtsResolutionResult,
    choiceRequired: Boolean,
): Boolean = replacement.handle == null && !choiceRequired && ttsVoiceCheckIsStale()
