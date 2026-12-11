package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.audio.ConversationDictationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_SIGNER
import dev.ipf.whitenoise.android.audio.discoverConversationDictationProviders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads installed Android speech services off Main and drops only a stale saved installation choice. */
internal suspend fun discoverDictationProvidersForSettings(
    context: Context,
    preferences: ConversationDictationPreferences,
): List<ConversationDictationProvider> {
    val providers = withContext(Dispatchers.IO) { discoverConversationDictationProviders(context) }
    reconcileSavedDictationProvider(preferences, providers.flatMap { it.choices })
    return providers
}

/** Settings discovery is lifecycle-local; protocol data never enters this platform snapshot. */
internal suspend fun WhiteNoiseAppState.discoverDictationProviders(): List<ConversationDictationProvider> =
    discoverDictationProvidersForSettings(appContext, conversationDictationPreferences)

/**
 * Re-matches the saved provider by stable component identity and signing certificate continuity so
 * an ordinary update keeps it, refreshing its stored version and surfaces. A legacy pre-digest
 * preference pins the currently installed signer once on upgrade (TOFU) when the same component is
 * still installed with a readable certificate and passes offline verification if it occupies
 * `app.offlinespeechtotext`; any signer mismatch, unreadable certificate, unverified offline
 * package, or removed provider clears the saved choice and returns null.
 */
internal fun reconcileSavedDictationProvider(
    preferences: ConversationDictationPreferences,
    choices: List<ConversationDictationProviderChoice>,
): ConversationDictationProviderChoice? {
    val stored = preferences.current().providerSelection ?: return null
    val candidate = choices.firstOrNull(stored::sameComponent)
    val matched = candidate?.takeIf { choice -> providerSignerContinues(stored, choice) }
    when {
        matched == null -> preferences.setProviderSelection(null)
        matched != stored -> preferences.setProviderSelection(matched)
    }
    return matched
}

/**
 * Checks whether [candidate] preserves the saved provider's signing certificate or safely migrates
 * a legacy pre-digest selection by pinning its installed signer once.
 */
private fun providerSignerContinues(
    stored: ConversationDictationProviderChoice,
    candidate: ConversationDictationProviderChoice,
): Boolean {
    val candidateSigner = candidate.signerSha256?.takeIf(String::isNotBlank) ?: return false
    val offlineValid =
        candidate.packageName != OFFLINE_SPEECH_TO_TEXT_PACKAGE ||
            (candidate.verifiedOffline && candidateSigner == OFFLINE_SPEECH_TO_TEXT_SIGNER)
    val storedSigner = stored.signerSha256?.takeIf(String::isNotBlank)
    return offlineValid && (storedSigner == null || candidateSigner == storedSigner)
}
