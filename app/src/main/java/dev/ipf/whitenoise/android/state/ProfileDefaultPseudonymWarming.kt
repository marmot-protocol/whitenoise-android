package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext

/** True when an unnamed materialized profile still needs its npub or default pseudonym warmed. */
internal fun AppProfilePresentations.needsUnnamedIdentityWarm(id: String): Boolean =
    !identityPresentationIsCached(id, includeDefaultPseudonym = canonicalAccountIdHexOrNull(id) != null)

/** Reads the canonical npub and default pseudonym (for valid hex keys) of an unnamed profile behind [epoch]. */
internal suspend fun AppProfilePresentations.readUnnamedIdentityPresentation(
    accountIdHex: String,
    epoch: Long,
): String? =
    readCoalescedNpubPresentation(
        accountIdHex = accountIdHex,
        epoch = epoch,
        includeDefaultPseudonym = canonicalAccountIdHexOrNull(accountIdHex) != null,
    )

/** Reads the canonical npub after a profile refresh, also warming a default pseudonym when no authored name exists. */
internal suspend fun AppProfilePresentations.readRefreshedIdentityPresentation(
    accountIdHex: String,
    epoch: Long,
    rawDisplayName: String?,
    profile: UserProfileMetadataFfi?,
): String? {
    val hasAuthoredName =
        !rawDisplayName.isNullOrBlank() ||
            ProfileSanitizer.displayName(profile?.displayName) != null ||
            ProfileSanitizer.displayName(profile?.name) != null
    return readCoalescedNpubPresentation(
        accountIdHex = accountIdHex,
        epoch = epoch,
        includeDefaultPseudonym = !hasAuthoredName && canonicalAccountIdHexOrNull(accountIdHex) != null,
    )
}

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
