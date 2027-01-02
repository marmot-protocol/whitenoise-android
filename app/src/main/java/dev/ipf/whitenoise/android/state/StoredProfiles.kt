package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Far below what the profile cache holds, so these profiles cannot push each other out of it. */
internal const val MAX_STORED_PROFILES = 1_000

/** How many profiles are published together. Each publication builds again what depends on any profile. */
private const val STORED_PROFILE_BATCH = 64

/**
 * Reads the profiles this device has stored for the bounded list of [people] and the app has not read
 * yet, never asking relays. The caller owns the work: it stops with the caller, reads one profile at a time and takes
 * none of the places in which the profiles on screen are read. Someone whose name could not be read stays unread, so
 * the next caller tries again.
 */
internal suspend fun AppProfilePresentations.readStoredProfiles(people: List<String>) {
    val epoch = profileCacheLifetime.capture()
    val unread = people.filter { cachedPresentation(it) == null }
    unread.chunked(STORED_PROFILE_BATCH).forEach { batch ->
        val stored = batch.map { loadAccountSwitchProfileSeed(it) }
        withContext(Dispatchers.Main.immediate) {
            // A profile that arrived in the meantime is newer than the stored one.
            val wanted = stored.filter { cachedPresentation(it.accountIdHex) == null }
            if (profileCacheLifetime.isCurrent(epoch)) wanted.forEach(::applyAccountSwitchProfileSeed)
        }
    }
}
