package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import java.util.Locale

/** True when the attached engine's voices were checked for a language other than the device's current one. */
internal fun AppReadAloud.ttsVoiceCheckIsStale(): Boolean {
    val checked = ttsResolution?.takeIf { it.handle != null }?.checkedLanguage
    return checked != null && checked.language != Locale.getDefault().language
}

/**
 * True when a discovery after a device language change got no connection, so it keeps the working engine, publishes
 * nothing, and the next start rechecks. Engines that need the user's choice ([choiceRequired]) are not a failure: they
 * are published, so Read Aloud settings can offer the choice.
 */
internal fun AppReadAloud.languageRecheckFailed(
    replacement: TtsResolutionResult,
    choiceRequired: Boolean,
): Boolean = replacement.handle == null && !choiceRequired && ttsVoiceCheckIsStale()
