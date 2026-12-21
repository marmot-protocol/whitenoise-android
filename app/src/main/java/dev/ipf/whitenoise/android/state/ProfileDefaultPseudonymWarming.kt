package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext

/** Reads a validated default name off-main. The flight owns publication, lifetime fencing and revision bumps. */
internal suspend fun AppProfilePresentations.readDefaultPseudonymOffMain(accountIdHex: String): String? {
    val canonical = canonicalAccountIdHexOrNull(accountIdHex) ?: return null
    return defaultPseudonyms.get(canonical) ?: if (hasMarmotRuntime()) readNativeDefaultPseudonym(canonical) else null
}

/** Calls MDK for [canonical]'s generated name on the IO dispatcher and keeps only a sanitized display name. */
private suspend fun AppProfilePresentations.readNativeDefaultPseudonym(canonical: String): String? =
    runCatchingCancellable {
        withContext(marmotIoDispatcher) { marmot().defaultProfilePseudonym(canonical) }
    }.getOrNull()?.let(ProfileSanitizer::displayName)

/**
 * Reads and caches the generated name when the owner [wanted] it or a reader joined later asking for it, then
 * releases the flight once no request remains. True when a changed name was published for [epoch].
 */
internal suspend fun AppProfilePresentations.settleDefaultPseudonym(
    accountIdHex: String,
    epoch: Long,
    completion: CompletableDeferred<String?>,
    wanted: Boolean,
): Boolean {
    var wantsName = wanted
    var pseudonym: String? = null
    var published = false
    do {
        if (wantsName && pseudonym == null) {
            pseudonym = readDefaultPseudonymOffMain(accountIdHex)
            val changed =
                pseudonym?.let { name ->
                    defaultPseudonyms.putIfCurrent(accountIdHex, name) { profileCacheLifetime.isCurrent(epoch) }
                } == true
            if (changed) identityWarms.markPendingNpubBump(accountIdHex)
            published = published || changed
        }
        wantsName = identityWarms.takeDefaultPseudonymRequestOrReleaseNpub(accountIdHex, completion)
    } while (wantsName)
    return published
}
