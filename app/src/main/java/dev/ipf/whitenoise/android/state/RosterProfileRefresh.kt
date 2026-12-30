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
private const val MAX_VERIFICATIONS_PER_PAGE = 6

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
        if (profiles.profileRefreshGate.tryStart(id, now, owner, roster = true)) reserved.add(id)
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
    val unchanged: Set<String> = emptySet(),
)

private class RosterFallback(
    val id: String,
    val hit: UserProfileMetadataFfi?,
    val extra: List<String>,
    val unverified: Boolean,
)

/** Paint shared-route answers before starting any slow single-ID work, including on the next page. */
private suspend fun AppProfilePresentations.publishRosterPage(
    ids: List<String>,
    owner: ProfileRefreshOwner,
    page: RosterPage,
    pending: MutableSet<String>,
    fallbacks: MutableList<RosterFallback>,
) = coroutineScope {
    val verify = verificationCandidates(ids, page, owner)
    val now = System.currentTimeMillis()
    ids.forEach { id ->
        val hit = page.hits[id]
        val extra = page.extra - profileRefreshGate.checkedRoutes(id, owner, now).toSet()
        val unverified = id in page.unchanged
        when {
            hit == null || id in verify || extra.isNotEmpty() -> {
                fallbacks.add(RosterFallback(id, hit.takeUnless { id in verify }, extra, unverified))
                if (hit != null) launch { publishRefresh(id, owner, hit) }
            }
            unverified -> launch { deferRosterProfile(id, owner, hit, pending) }
            else ->
                launch {
                    pending.remove(id)
                    refreshProfile(id, owner, hit)
                }
        }
    }
}

/**
 * A partial update can hide a truncated reply behind cached rows. Probe a bounded subset immediately.
 * A wholly unchanged page stays batched. On a mixed page prioritize previously deferred rows.
 * No per-author receipt is exposed by MarmotKit, so an identical page gets one batched recheck.
 */
private fun AppProfilePresentations.verificationCandidates(
    ids: List<String>,
    page: RosterPage,
    owner: ProfileRefreshOwner,
): Set<String> {
    if (page.unchanged.size == ids.size) return emptySet()
    val (waiting, first) = page.unchanged.partition { profileRefreshGate.needsVerification(it, owner) }
    return (waiting + first).take(MAX_VERIFICATIONS_PER_PAGE).toSet()
}

/** Keep the cached presentation and use the short retry interval without counting a missing profile. */
private suspend fun AppProfilePresentations.deferRosterProfile(
    id: String,
    owner: ProfileRefreshOwner,
    hit: UserProfileMetadataFfi,
    pending: MutableSet<String>,
    checkedRoutes: List<String>? = null,
) {
    publishRefresh(id, owner, hit)
    profileRefreshGate.deferVerification(id, System.currentTimeMillis(), owner, checkedRoutes)
    pending.remove(id)
}

/** Missing rows and verification probes use all routes. Other hits need only uncovered account relays. */
private suspend fun AppProfilePresentations.recoverRosterProfile(
    fallback: RosterFallback,
    owner: ProfileRefreshOwner,
    pending: MutableSet<String>,
) = profileRefreshFanoutGate.withPermit {
    val id = fallback.id
    var checkedRoutes: List<String>? = null
    val result =
        fallback.hit?.let { hit ->
            runCatchingCancellable {
                marmotIo {
                    if (isCurrentRefresh(owner)) refreshProfile(id, fallback.extra)
                    checkedRoutes = fallback.extra
                    if (isCurrentRefresh(owner)) userProfile(id) else null
                }
            }.getOrNull() ?: hit
        }
    currentCoroutineContext().ensureActive()
    if (result != null && fallback.unverified && result == fallback.hit) {
        deferRosterProfile(id, owner, result, pending, checkedRoutes)
        return@withPermit
    }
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
 * The native batch uses the directory defaults followed by safe NIP-65 write relays, in order,
 * up to the same 16-route limit as profileLookupRelays. Preserve read-only and overflow routes
 * from the original lookup. A projection alone is not evidence that a multi-author reply was complete.
 */
private suspend fun MarmotInterface.rosterPage(
    account: String,
    ids: List<String>,
    current: () -> Boolean,
): RosterPage {
    val accountRoutes = accountNip65Relays(account)
    val writes = if (current()) accountRelayLists(account).nip65.relays else emptyList()
    val shared = profileLookupRelays(MarmotClient.bootstrapRelays, writes).toSet()
    val extra = profileLookupRelays(MarmotClient.bootstrapRelays, accountRoutes) - shared
    val before = if (ids.size > 1) cachedIdentityProjections(ids).byId() else emptyMap()
    if (!current()) return RosterPage()
    val batch = refreshProfiles(account, ids).byId()
    val resolved = mutableMapOf<String, UserProfileMetadataFfi>()
    val unchanged = mutableSetOf<String>()
    for (id in ids) {
        val value = batch[id]?.profile ?: continue
        resolved[id] = value
        if (value == before[id]?.profile) unchanged.add(id)
    }
    return RosterPage(resolved, extra, unchanged)
}

/** Never pair a skewed, invalid or truncated projection with a different roster member by position. */
private fun List<CachedIdentityProjectionFfi>.byId(): Map<String, CachedIdentityProjectionFfi> =
    filter { it.requestedId == it.accountIdHex }.associateBy { it.requestedId }
