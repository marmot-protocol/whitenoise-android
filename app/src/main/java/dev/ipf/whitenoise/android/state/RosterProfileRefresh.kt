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
            for (page in pages) {
                if (!profiles.isCurrentRefresh(owner)) break
                val answers =
                    profiles.profileRefreshFanoutGate.withPermit {
                        profiles.requestRosterPage(account, owner, page)
                    }
                profiles.completeRosterPage(page, owner, answers, pending)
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

/** Release the batch permit before reserving any individual permits. Never wait on a slow member to paint peers. */
private suspend fun AppProfilePresentations.completeRosterPage(
    ids: List<String>,
    owner: ProfileRefreshOwner,
    page: RosterPage,
    pending: MutableSet<String>,
) = coroutineScope {
    ids.forEach { id ->
        launch {
            val hit = page.hits[id]
            if (hit != null && page.extra.isNotEmpty()) publishRefresh(id, owner, hit)
            profileRefreshFanoutGate.withPermit {
                val result =
                    if (hit != null && page.extra.isNotEmpty() && isCurrentRefresh(owner)) {
                        runCatchingCancellable {
                            marmotIo {
                                if (isCurrentRefresh(owner)) refreshProfile(id, page.extra)
                                if (isCurrentRefresh(owner)) userProfile(id) else null
                            }
                        }.getOrNull() ?: hit
                    } else {
                        hit
                    }
                currentCoroutineContext().ensureActive()
                // From here refreshProfile's finally block owns release, even if publication is cancelled.
                pending.remove(id)
                refreshProfile(id, owner, result)
            }
        }
    }
}

/** Leave failures and uncertain cached answers for the original bounded single-profile lookup. */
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
 * The batch may return an old cached row, even for a relay miss. Only a changed projection proves fresh
 * data. Account read-only relays outside the shared routes can have a newer event even for a cold hit.
 * Visit them separately under the existing fanout limit and read the winning profile.
 */
private suspend fun MarmotInterface.rosterPage(
    account: String,
    ids: List<String>,
    current: () -> Boolean,
): RosterPage {
    val before = cachedIdentityProjections(ids).byId()
    val shared = profileLookupRelays(MarmotClient.bootstrapRelays, emptyList()).toSet()
    val accountRoutes = if (current()) accountNip65Relays(account) else emptyList()
    val extra = profileLookupRelays(MarmotClient.bootstrapRelays, accountRoutes) - shared
    if (!current()) return RosterPage()
    val batch = refreshProfiles(account, ids).byId()
    val fresh = mutableMapOf<String, UserProfileMetadataFfi>()
    for (id in ids) {
        val value = batch[id]?.profile ?: continue
        if (id in before && before[id]?.profile != value) fresh[id] = value
    }
    return RosterPage(fresh, extra)
}

/** Never pair a skewed, invalid or truncated projection with a different roster member by position. */
private fun List<CachedIdentityProjectionFfi>.byId(): Map<String, CachedIdentityProjectionFfi> =
    filter { it.requestedId == it.accountIdHex }.associateBy { it.requestedId }
