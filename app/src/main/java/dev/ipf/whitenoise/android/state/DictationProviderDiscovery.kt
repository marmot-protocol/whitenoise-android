package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.audio.ConversationDictationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice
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
 * Re-matches the saved provider by stable identity so an app update keeps it, refreshing its stored
 * version and surfaces. Clears the choice only when that provider is gone. Returns the matched choice.
 */
internal fun reconcileSavedDictationProvider(
    preferences: ConversationDictationPreferences,
    choices: List<ConversationDictationProviderChoice>,
): ConversationDictationProviderChoice? {
    val stored = preferences.current().providerSelection ?: return null
    val matched = choices.firstOrNull(stored::sameComponent)
    when {
        matched == null -> preferences.setProviderSelection(null)
        matched != stored -> preferences.setProviderSelection(matched)
    }
    return matched
}
