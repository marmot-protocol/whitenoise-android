package dev.ipf.whitenoise.android.ui.account

import dev.ipf.whitenoise.android.state.AppProfilePresentations
import dev.ipf.whitenoise.android.state.accountDisplayNameCached
import dev.ipf.whitenoise.android.state.accountDisplayNameCachedOrNull
import dev.ipf.whitenoise.android.state.avatarUrl
import dev.ipf.whitenoise.android.state.isProfilePresentationUnresolved
import dev.ipf.whitenoise.android.state.npubForDisplay
import dev.ipf.whitenoise.android.state.shortNpub

/**
 * The names, keys and pictures one open switcher has shown for this device's own profiles.
 *
 * A switch clears the profile caches while the sheet is still on screen, so its last frame would read "Unknown".
 * A row keeps what it showed until its cache entry is back. The sheet owns this and drops it when it closes.
 */
internal class ProfileSwitcherIdentities(
    private val profiles: AppProfilePresentations,
) {
    private val names = HashMap<String, String?>()
    private val shortKeys = HashMap<String, String?>()
    private val keys = HashMap<String, String?>()
    private val pictures = HashMap<String, String?>()

    /** The profile's name, or the one last shown while neither a profile nor a generated name is cached. */
    fun displayName(accountIdHex: String): String {
        val current = profiles.accountDisplayNameCached(accountIdHex)
        val named =
            profiles.accountDisplayNameCachedOrNull(accountIdHex) != null ||
                profiles.defaultPseudonyms.get(accountIdHex) != null
        return names.shown(accountIdHex, current, named && isLoaded(accountIdHex)).orEmpty()
    }

    /** The shortened public key, or the one last shown while its encoding is not cached. */
    fun shortNpub(accountIdHex: String): String {
        val current = profiles.shortNpub(accountIdHex)
        return shortKeys.shown(accountIdHex, current, current.isNotEmpty()).orEmpty()
    }

    /** The full public key behind the row's copy action, kept in step with [shortNpub]. */
    fun npub(accountIdHex: String): String {
        val current = profiles.npubForDisplay(accountIdHex)
        return keys.shown(accountIdHex, current, current.isNotEmpty()).orEmpty()
    }

    /** The picture URL, or the one last shown until the profile is loaded again; a removed picture stays removed. */
    fun avatarUrl(accountIdHex: String): String? {
        val current = profiles.avatarUrl(accountIdHex)
        return pictures.shown(accountIdHex, current, isLoaded(accountIdHex))
    }

    /** Whether the profile itself is cached, with or without a name and picture. */
    private fun isLoaded(accountIdHex: String) = !profiles.isProfilePresentationUnresolved(accountIdHex)

    /** Remembers a [current] value read from a filled cache; otherwise prefers the remembered one. */
    private fun HashMap<String, String?>.shown(
        accountIdHex: String,
        current: String?,
        cached: Boolean,
    ): String? {
        if (cached) this[accountIdHex] = current
        return if (accountIdHex in this) this[accountIdHex] else current
    }
}
