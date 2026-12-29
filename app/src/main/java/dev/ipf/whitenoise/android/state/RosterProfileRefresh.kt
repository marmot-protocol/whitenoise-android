package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.CachedIdentityProjectionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

private const val ROSTER_PAGE_SIZE = 100

/** Admit applied members and pending invitations through the same gate as individual profile lookups. */
internal fun WhiteNoiseAppState.requestRosterProfiles(
    account: String?,
    memberIds: Iterable<String>,
) {
    if (account == null || account != activeAccountRef) return
    val owner = ProfileRefreshOwner(account, profiles.profileCacheLifetime.capture())
    val reserved = linkedSetOf<String>()
    val now = System.currentTimeMillis()
    val distinct = memberIds.map(String::trim).filter(String::isNotEmpty).distinct()
    distinct.forEach { id ->
        profiles.ensureProfileMaterialized(id, includeMissingIdentity = true)
        if (profiles.profileRefreshGate.tryStart(id, now, owner)) reserved.add(id)
    }
    if (reserved.isEmpty()) return
    val pages = reserved.chunked(ROSTER_PAGE_SIZE)
    val pending = ConcurrentHashMap.newKeySet<String>().apply { addAll(reserved) }
    val job =
        profiles.profileScope.launch {
            val fallbacks = mutableListOf<RosterFallback>()
            for (page in pages) {
                if (!profiles.isCurrentRefresh(owner)) break
                val answers =
                    profiles.profileRefreshFanoutGate.withPermit {
                        profiles.requestRosterPage(account, owner, page)
                    }
                profiles.publishRosterPage(page, owner, answers, pending, fallbacks)
            }
            for (fallback in fallbacks) {
                if (!profiles.isCurrentRefresh(owner)) break
                launch { profiles.recoverRosterProfile(fallback, owner, pending) }
            }
        }
    // Also runs if the scope was cancelled before the coroutine got a turn.
    job.invokeOnCompletion {
        pending.forEach { id ->
            profiles.profileRefreshGate.finish(id, System.currentTimeMillis(), owner = owner, asked = false)
        }
    }
}

private class RosterPage(
    val hits: Map<String, UserProfileMetadataFfi> = emptyMap(),
    val extra: List<String> = emptyList(),
)

private class RosterFallback(
    val id: String,
    val hit: UserProfileMetadataFfi?,
    val extra: List<String>,
)

/** Paint shared-route answers before starting any slow single-ID work, including on the next page. */
private suspend fun AppProfilePresentations.publishRosterPage(
    ids: List<String>,
    owner: ProfileRefreshOwner,
    page: RosterPage,
    pending: MutableSet<String>,
    fallbacks: MutableList<RosterFallback>,
) = coroutineScope {
    ids.forEach { id ->
        val hit = page.hits[id]
        if (hit == null || page.extra.isNotEmpty()) {
            fallbacks.add(RosterFallback(id, hit, page.extra))
            if (hit != null) launch { publishRefresh(id, owner, hit) }
        } else {
            launch {
                pending.remove(id)
                refreshProfile(id, owner, hit)
            }
        }
    }
}

/** Missing rows need all routes. For a returned profile check only uncovered account relays. */
private suspend fun AppProfilePresentations.recoverRosterProfile(
    fallback: RosterFallback,
    owner: ProfileRefreshOwner,
    pending: MutableSet<String>,
) = profileRefreshFanoutGate.withPermit {
    val id = fallback.id
    val result =
        fallback.hit?.let { hit ->
            runCatchingCancellable {
                marmotIo {
                    if (isCurrentRefresh(owner)) refreshProfile(id, fallback.extra)
                    if (isCurrentRefresh(owner)) userProfile(id) else null
                }
            }.getOrNull() ?: hit
        }
    currentCoroutineContext().ensureActive()
    // From here refreshProfile's finally block owns release, even if publication is cancelled.
    pending.remove(id)
    refreshProfile(id, owner, result)
}

/** Leave failures and missing profiles for the original bounded single-profile lookup. */
private suspend fun AppProfilePresentations.requestRosterPage(
    account: String,
    owner: ProfileRefreshOwner,
    ids: List<String>,
): RosterPage =
    runCatchingCancellable {
        marmotIo {
            val current = { isCurrentRefresh(owner) }
            if (current()) rosterPage(account, ids, current) else RosterPage()
        }
    }.getOrDefault(RosterPage())

/**
 * MDK returns the winning cached projection. An unchanged profile is still usable after the shared
 * lookup, so never query those relays again just because the profile matches the previous value.
 */
private suspend fun MarmotInterface.rosterPage(
    account: String,
    ids: List<String>,
    current: () -> Boolean,
): RosterPage {
    val shared = profileLookupRelays(MarmotClient.bootstrapRelays, emptyList()).toSet()
    val accountRoutes = if (current()) accountNip65Relays(account) else emptyList()
    val extra = profileLookupRelays(MarmotClient.bootstrapRelays, accountRoutes) - shared
    if (!current()) return RosterPage()
    val batch = refreshProfiles(account, ids).byId()
    val resolved = mutableMapOf<String, UserProfileMetadataFfi>()
    for (id in ids) {
        val value = batch[id]?.profile ?: continue
        resolved[id] = value
    }
    return RosterPage(resolved, extra)
}

/** Never pair a skewed, invalid or truncated projection with a different roster member by position. */
private fun List<CachedIdentityProjectionFfi>.byId(): Map<String, CachedIdentityProjectionFfi> =
    filter { it.requestedId == it.accountIdHex }.associateBy { it.requestedId }
