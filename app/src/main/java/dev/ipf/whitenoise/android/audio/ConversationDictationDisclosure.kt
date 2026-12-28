package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.content.SharedPreferences

/**
 * Identity of a non-verified dictation provider for scoped disclosure consent.
 * Both [packageName] and [signerSha256] must be non-blank to record or match acceptance.
 */
internal data class DictationDisclosureIdentity(
    val packageName: String,
    val signerSha256: String,
) {
    /** Canonical entry persisted in the accepted-provider set. */
    fun toStorageKey(): String = "$packageName:$signerSha256"

    companion object {
        /** Builds a valid identity only when both package name and signer digest are non-blank. */
        fun of(
            packageName: String?,
            signerSha256: String?,
        ): DictationDisclosureIdentity? {
            val pkg = packageName?.takeIf(String::isNotBlank)
            val signer = signerSha256?.takeIf(String::isNotBlank)
            return if (pkg != null && signer != null) DictationDisclosureIdentity(pkg, signer) else null
        }
    }
}

/**
 * Persists non-verified dictation disclosure acceptances scoped to `(packageName, signerSha256)`.
 * Accepting one third-party speech provider never auto-accepts a different package or a re-signed
 * replacement of the same package, and a legacy install-wide boolean is never trusted.
 */
internal object ConversationDictationDisclosureStore {
    internal const val ACCEPTED_PROVIDERS_KEY = "composer_dictation_external_providers_disclosed_v3"

    /** True only when [identity] is present and was explicitly accepted for its package and signer. */
    fun isAccepted(
        context: Context,
        identity: DictationDisclosureIdentity?,
    ): Boolean = isAccepted(preferences(context), identity)

    /** True only when [identity] is present in [preferences] under the scoped provider set. */
    fun isAccepted(
        preferences: SharedPreferences,
        identity: DictationDisclosureIdentity?,
    ): Boolean {
        val key = identity?.toStorageKey() ?: return false
        return runCatching { preferences.getStringSet(ACCEPTED_PROVIDERS_KEY, emptySet()).orEmpty() }
            .getOrDefault(emptySet())
            .contains(key)
    }

    /** Records acceptance for [identity] and drops the retired install-wide disclosure key. */
    fun markAccepted(
        context: Context,
        identity: DictationDisclosureIdentity?,
    ) = markAccepted(preferences(context), identity)

    /** Records acceptance for [identity] in [preferences] without mutating Android's returned set. */
    fun markAccepted(
        preferences: SharedPreferences,
        identity: DictationDisclosureIdentity?,
    ) {
        val key = identity?.toStorageKey() ?: return
        val existing =
            runCatching { preferences.getStringSet(ACCEPTED_PROVIDERS_KEY, emptySet()).orEmpty() }
                .getOrDefault(emptySet())
        val updated = LinkedHashSet(existing).apply { add(key) }
        preferences
            .edit()
            .putStringSet(ACCEPTED_PROVIDERS_KEY, updated)
            .remove(ConversationDictationController.DISCLOSURE_ACCEPTED_KEY)
            .apply()
    }

    /** True once the user accepted the notice for verified on-device dictation. */
    fun isOfflineAccepted(context: Context): Boolean {
        val key = ConversationDictationController.OFFLINE_DISCLOSURE_ACCEPTED_KEY
        return preferences(context).getBoolean(key, false)
    }

    /** Records acceptance of the notice for verified on-device dictation. */
    fun markOfflineAccepted(context: Context) =
        preferences(context)
            .edit()
            .putBoolean(ConversationDictationController.OFFLINE_DISCLOSURE_ACCEPTED_KEY, true)
            .apply()

    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(CONVERSATION_DICTATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
}
