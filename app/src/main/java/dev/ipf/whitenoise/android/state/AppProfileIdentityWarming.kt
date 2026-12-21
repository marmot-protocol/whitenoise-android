@file:Suppress("TooManyFunctions") // Identity warm scheduling, off-main resolution, and publication share one owner.

package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val IDENTITY_WARM_FANOUT = 4
private const val MAX_IN_FLIGHT_IDENTITY_WARMS = 4096

/** Sentinel default for the test constructor so tests with a live runtime still exercise MarmotKit's encoder. */
internal val DefaultTestNpubPresentationReader: suspend (String) -> String? = { null }

/** Drops the test no-op sentinel when a fixture injects a real or mocked [AppMarmotRuntime]. */
internal fun resolveDefaultNpubPresentationReader(
    reader: (suspend (String) -> String?)?,
    initialMarmotRuntime: AppMarmotRuntime?,
): (suspend (String) -> String?)? =
    if (reader === DefaultTestNpubPresentationReader && initialMarmotRuntime != null) {
        null
    } else {
        reader
    }

/** True when [value] is already a 64-character lowercase/uppercase hexadecimal Nostr public key. */
internal fun isHexAccountId(value: String): Boolean = canonicalAccountIdHexOrNull(value) != null

/** Result of attempting to reserve one deduplicated off-main hex -> npub or bech32 -> hex warm. */
internal sealed interface IdentityWarmReservation {
    /** The requested key is already present in cache. */
    data object Cached : IdentityWarmReservation

    /** The caller's [StalenessGuard] epoch has already been superseded, so no flight was inserted. */
    data object Stale : IdentityWarmReservation

    /** Either owns the single off-main flight ([ownsRead] = true) or joins an active flight ([ownsRead] = false). */
    data class Active(
        val completion: CompletableDeferred<String?>,
        val ownsRead: Boolean,
    ) : IdentityWarmReservation
}

/** Account-scoped in-flight coalescing tables and concurrency gate for off-main identity encoding/decoding. */
internal class AppProfileIdentityWarms(
    registry: ScopedCacheRegistry,
) {
    private val lock = Any()

    private val inFlightNpubs =
        ScopedCache<String, CompletableDeferred<String?>>(
            registry = registry,
            name = "npub-identity-warms",
            maxEntries = MAX_IN_FLIGHT_IDENTITY_WARMS,
            lock = lock,
        )

    private val inFlightEntities =
        ScopedCache<String, CompletableDeferred<String?>>(
            registry = registry,
            name = "nostr-entity-id-warms",
            maxEntries = MAX_IN_FLIGHT_IDENTITY_WARMS,
            lock = lock,
        )

    private val pendingNpubBumps =
        ScopedCache<String, Boolean>(
            registry = registry,
            name = "npub-pending-revision-bumps",
            maxEntries = MAX_IN_FLIGHT_IDENTITY_WARMS,
            lock = lock,
        )

    private val pendingEntityBumps =
        ScopedCache<String, Boolean>(
            registry = registry,
            name = "entity-pending-revision-bumps",
            maxEntries = MAX_IN_FLIGHT_IDENTITY_WARMS,
            lock = lock,
        )

    private val defaultPseudonymRequests =
        ScopedCache<String, Boolean>(registry, "default-pseudonym-warm-requests", MAX_IN_FLIGHT_IDENTITY_WARMS)

    /** Lets a name reader upgrade a pending key flight before its native read completes. */
    fun requestDefaultPseudonym(id: String) = defaultPseudonymRequests.put(id, true)

    /** Consumes the name-read request; key-only flights otherwise skip default-name work. */
    fun takeDefaultPseudonymRequest(id: String): Boolean = defaultPseudonymRequests.remove(id) == true

    /** Marks [accountIdHex] as needing one main-thread account revision bump. */
    fun markPendingNpubBump(accountIdHex: String) {
        synchronized(lock) { pendingNpubBumps.put(accountIdHex, true) }
    }

    /** Consumes [id]'s pending account revision bump so Main bumps at most once. */
    fun takePendingNpubBump(id: String): Boolean = synchronized(lock) { pendingNpubBumps.remove(id) == true }

    /** Marks [reference] as needing one main-thread entity revision bump. */
    fun markPendingEntityBump(reference: String) {
        synchronized(lock) { pendingEntityBumps.put(reference, true) }
    }

    /** Consumes [key]'s pending entity revision bump so Main bumps at most once. */
    fun takePendingEntityBump(key: String): Boolean = synchronized(lock) { pendingEntityBumps.remove(key) == true }

    /** Bounds concurrent native FFI identity encodes/decodes; only flight owners acquire permits. */
    val gate = Semaphore(IDENTITY_WARM_FANOUT)

    /** Monotonic token generator so late async profile taps never replace a newer profile sheet. */
    private val profilePresentationSequence = AtomicLong(0L)

    /** Issues the next latest-wins profile presentation token. */
    fun nextProfilePresentationToken(): Long = profilePresentationSequence.incrementAndGet()

    /** True when [token] is still the most recent profile presentation request. */
    fun isLatestProfilePresentationToken(token: Long): Boolean = profilePresentationSequence.get() == token

    /** Joins or claims the single in-flight off-main hex -> npub warm while [isCurrent] holds. */
    fun reserveNpub(
        accountIdHex: String,
        isCurrent: () -> Boolean,
        isCached: () -> Boolean,
    ): IdentityWarmReservation = reserve(inFlightNpubs, accountIdHex, isCurrent, isCached)

    /** Releases [accountIdHex]'s reservation only if [completion] still owns the active slot. */
    fun releaseNpub(
        accountIdHex: String,
        completion: CompletableDeferred<String?>,
    ) = release(inFlightNpubs, accountIdHex, completion)

    /** Joins or claims the single in-flight off-main bech32 -> hex warm while [isCurrent] holds. */
    fun reserveEntity(
        reference: String,
        isCurrent: () -> Boolean,
        isCached: () -> Boolean,
    ): IdentityWarmReservation = reserve(inFlightEntities, reference, isCurrent, isCached)

    /** Releases [reference]'s reservation only if [completion] still owns the active slot. */
    fun releaseEntity(
        reference: String,
        completion: CompletableDeferred<String?>,
    ) = release(inFlightEntities, reference, completion)

    /** Atomically verifies lifetime freshness and cache state before inserting or joining a flight. */
    private fun reserve(
        table: ScopedCache<String, CompletableDeferred<String?>>,
        key: String,
        isCurrent: () -> Boolean,
        isCached: () -> Boolean,
    ): IdentityWarmReservation =
        synchronized(lock) {
            when {
                !isCurrent() -> IdentityWarmReservation.Stale
                isCached() -> IdentityWarmReservation.Cached
                else ->
                    table[key]?.let { existing ->
                        IdentityWarmReservation.Active(existing, ownsRead = false)
                    } ?: CompletableDeferred<String?>().let { created ->
                        table.put(key, created)
                        IdentityWarmReservation.Active(created, ownsRead = true)
                    }
            }
        }

    /** Removes [key] from [table] only while [completion] still identifies the stored flight. */
    private fun release(
        table: ScopedCache<String, CompletableDeferred<String?>>,
        key: String,
        completion: CompletableDeferred<String?>,
    ) {
        synchronized(lock) {
            if (table[key] === completion) {
                table.remove(key)
            }
        }
    }
}

/** Reads the canonical npub off the UI thread on a cache miss. The caller owns publication and lifetime. */
internal suspend fun AppProfilePresentations.readNpubPresentationOffMain(accountIdHex: String): String? =
    runCatchingCancellable {
        val cached = npubs.get(accountIdHex)
        val encoded =
            cached ?: when {
                npubPresentationReader == null -> marmotIo { this.npub(accountIdHex) }
                npubPresentationReader === DefaultTestNpubPresentationReader ->
                    if (hasMarmotRuntime()) marmotIo { this.npub(accountIdHex) } else null
                else -> withContext(marmotIoDispatcher) { npubPresentationReader.invoke(accountIdHex) }
            }
        npubPresentation(accountIdHex, encoded) { null }.takeIf(String::isNotEmpty)
    }.getOrNull()

/**
 * Publishes a canonical npub behind the caller's lifetime fence, bumping [accountIdHex]'s revision
 * and reverse-seeding the bech32 entity cache through [publishNostrEntityAccountId] so waiting
 * mention readers also observe the entity revision bump.
 */
internal fun AppProfilePresentations.publishNpubPresentation(
    accountIdHex: String,
    canonicalNpub: String?,
) {
    if (canonicalNpub == null) return
    val inserted = npubs.get(accountIdHex) != canonicalNpub
    if (inserted) npubs.put(accountIdHex, canonicalNpub)
    val pendingBump = identityWarms.takePendingNpubBump(accountIdHex)
    if (accountIdHexResolver == null && accountIdHex.isNotBlank()) {
        publishNostrEntityAccountId(canonicalNpub, accountIdHex.trim().lowercase(Locale.ROOT))
    }
    if (inserted || pendingBump) revisions.bump(accountIdHex)
}

/** Reads a validated default name off-main. The flight owns publication, lifetime fencing and revision bumps. */
internal suspend fun AppProfilePresentations.readDefaultPseudonymOffMain(accountIdHex: String): String? {
    val canonical = canonicalAccountIdHexOrNull(accountIdHex) ?: return null
    defaultPseudonyms.get(canonical)?.let { return it }
    if (!hasMarmotRuntime()) return null
    return runCatchingCancellable {
        withContext(marmotIoDispatcher) { marmot().defaultProfilePseudonym(canonical) }
    }.getOrNull()?.let(ProfileSanitizer::displayName)
}

/** Whether the requested identity presentation is complete; key-only paths never depend on default names. */
private fun AppProfilePresentations.identityPresentationIsCached(
    id: String,
    includeDefaultPseudonym: Boolean,
): Boolean =
    npubs.get(id) != null &&
        (!includeDefaultPseudonym || !hasMarmotRuntime() || defaultPseudonyms.get(id) != null)

/** Schedules one shared identity warm; only name readers opt into computing a default pseudonym. */
internal fun AppProfilePresentations.scheduleNpubWarm(
    accountIdHex: String,
    includeDefaultPseudonym: Boolean = false,
) {
    val id = if (includeDefaultPseudonym) canonicalAccountIdHexOrNull(accountIdHex) ?: return else accountIdHex
    if (id.isBlank() || identityPresentationIsCached(id, includeDefaultPseudonym)) return
    if (includeDefaultPseudonym) identityWarms.requestDefaultPseudonym(id)
    val epoch = profileCacheLifetime.capture()
    val reservation =
        identityWarms.reserveNpub(
            accountIdHex = id,
            isCurrent = { profileCacheLifetime.isCurrent(epoch) },
            isCached = { identityPresentationIsCached(id, includeDefaultPseudonym) },
        )
    if (reservation is IdentityWarmReservation.Active && reservation.ownsRead) {
        launchSharedNpubWarm(id, epoch, reservation.completion, includeDefaultPseudonym)
    }
}

/** Schedules bounded off-main npub warms for every distinct uncached id in [accountIdHexes]. */
internal fun AppProfilePresentations.preWarmNpubs(accountIdHexes: Iterable<String>) {
    accountIdHexes
        .asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .forEach { scheduleNpubWarm(it, includeDefaultPseudonym = true) }
}

/**
 * Resolves a canonical npub off-main, sharing any in-flight warm and publishing behind [profileCacheLifetime].
 * Never holds [AppProfileIdentityWarms.gate] while awaiting a shared flight, and runs the native lookup on
 * [profileScope] so cancelling one caller does not fail surviving joiners.
 */
internal suspend fun AppProfilePresentations.resolveNpubForDisplay(accountIdHex: String): String {
    if (accountIdHex.isBlank()) return ""
    val resolved = readCoalescedNpubPresentation(accountIdHex, profileCacheLifetime.capture())
    return npubPresentation(accountIdHex, resolved) { null }
}

/** Suspends until every distinct uncached id in [accountIdHexes] has been warmed off-main. */
internal suspend fun AppProfilePresentations.warmNpubsBlocking(accountIdHexes: Iterable<String>) {
    val ids =
        accountIdHexes
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .mapNotNull(::canonicalAccountIdHexOrNull)
            .filter { !identityPresentationIsCached(it, includeDefaultPseudonym = true) }
            .toList()
    if (ids.isEmpty()) return
    coroutineScope {
        ids.map { id -> async { readCoalescedNpubPresentation(id, includeDefaultPseudonym = true) } }.awaitAll()
    }
}

/**
 * Reads the canonical npub off-main while coalescing concurrent encodes via [identityWarms].
 * Rejects stale [epoch] reservations before touching the active registry and runs the native
 * lookup on [profileScope] so consumer cancellation cannot abort a flight shared with other callers.
 */
internal suspend fun AppProfilePresentations.readCoalescedNpubPresentation(
    accountIdHex: String,
    epoch: Long = profileCacheLifetime.capture(),
    includeDefaultPseudonym: Boolean = false,
): String? {
    val id = if (includeDefaultPseudonym) canonicalAccountIdHexOrNull(accountIdHex) ?: return null else accountIdHex
    return when {
        id.isBlank() || !profileCacheLifetime.isCurrent(epoch) -> null
        else -> {
            val cached = npubs.get(id)
            if (cached != null && identityPresentationIsCached(id, includeDefaultPseudonym)) {
                npubPresentation(id, cached) { null }.takeIf(String::isNotEmpty)
            } else {
                if (includeDefaultPseudonym) identityWarms.requestDefaultPseudonym(id)
                val reservation =
                    identityWarms.reserveNpub(
                        accountIdHex = id,
                        isCurrent = { profileCacheLifetime.isCurrent(epoch) },
                        isCached = { identityPresentationIsCached(id, includeDefaultPseudonym) },
                    )
                when (reservation) {
                    IdentityWarmReservation.Stale -> null
                    IdentityWarmReservation.Cached ->
                        npubs
                            .get(id)
                            ?.let { npubPresentation(id, it) { null }.takeIf(String::isNotEmpty) }
                    is IdentityWarmReservation.Active -> {
                        if (reservation.ownsRead) {
                            launchSharedNpubWarm(id, epoch, reservation.completion, includeDefaultPseudonym)
                        }
                        reservation.completion.await()
                    }
                }
            }
        }
    }
}

/** Runs the single owned off-main npub lookup on [profileScope] under [AppProfileIdentityWarms.gate]. */
private fun AppProfilePresentations.launchSharedNpubWarm(
    accountIdHex: String,
    epoch: Long,
    completion: CompletableDeferred<String?>,
    includeDefaultPseudonym: Boolean,
) {
    profileScope.launch(marmotIoDispatcher) {
        var resolved: String? = null
        var published = false
        var reverseSeeded = false
        try {
            val pseudonym =
                identityWarms.gate.withPermit {
                    resolved = readNpubPresentationOffMain(accountIdHex)
                    val wantsName = identityWarms.takeDefaultPseudonymRequest(accountIdHex) || includeDefaultPseudonym
                    if (resolved != null && wantsName) readDefaultPseudonymOffMain(accountIdHex) else null
                }
            val namePublished =
                pseudonym != null &&
                    defaultPseudonyms.putIfCurrent(accountIdHex, pseudonym) {
                        profileCacheLifetime.isCurrent(epoch)
                    }
            if (namePublished) identityWarms.markPendingNpubBump(accountIdHex)
            val outcome = storeWarmedNpubIfCurrent(accountIdHex, resolved, epoch)
            published = outcome.first || namePublished
            reverseSeeded = outcome.second
        } finally {
            identityWarms.releaseNpub(accountIdHex, completion)
            completion.complete(resolved)
        }
        if (published) {
            revisions.postToMain {
                bumpWarmedNpubRevisionsOnMain(accountIdHex, resolved, epoch, reverseSeeded)
            }
        }
    }
}

/** Atomically stores a warmed npub (and optional reverse entity seed) while [epoch] stays current. */
private fun AppProfilePresentations.storeWarmedNpubIfCurrent(
    accountIdHex: String,
    canonicalNpub: String?,
    epoch: Long,
): Pair<Boolean, Boolean> {
    val published =
        canonicalNpub != null &&
            npubs.putIfCurrent(accountIdHex, canonicalNpub) { profileCacheLifetime.isCurrent(epoch) }
    val reverseSeeded =
        if (published) {
            val npub = checkNotNull(canonicalNpub)
            identityWarms.markPendingNpubBump(accountIdHex)
            if (accountIdHexResolver == null && accountIdHex.isNotBlank()) {
                nostrEntityAccountIds
                    .putIfCurrent(
                        key = npub,
                        value = accountIdHex.trim().lowercase(Locale.ROOT),
                        rememberMisses = false,
                    ) { profileCacheLifetime.isCurrent(epoch) }
                    .also { if (it) identityWarms.markPendingEntityBump(npub) }
            } else {
                false
            }
        } else {
            false
        }
    return published to reverseSeeded
}

/** Bumps account and reverse-seeded entity revisions once on Main while [epoch] stays current. */
private fun AppProfilePresentations.bumpWarmedNpubRevisionsOnMain(
    accountIdHex: String,
    canonicalNpub: String?,
    epoch: Long,
    reverseSeeded: Boolean,
) {
    if (!profileCacheLifetime.isCurrent(epoch)) return
    if (reverseSeeded && canonicalNpub != null && identityWarms.takePendingEntityBump(canonicalNpub)) {
        revisions.bumpEntity(canonicalNpub)
    }
    if (identityWarms.takePendingNpubBump(accountIdHex)) revisions.bump(accountIdHex)
}

/** Decodes [trimmed] (npub/nprofile/hex) to hex off the UI thread via the test seam or MarmotKit. */
internal suspend fun AppProfilePresentations.readNostrEntityAccountIdHexOffMain(trimmed: String): String? =
    runCatchingCancellable {
        withContext(marmotIoDispatcher) {
            val resolver = accountIdHexResolver
            if (resolver != null) {
                resolver.invoke(trimmed) ?: if (hasMarmotRuntime()) marmot().accountIdHex(trimmed) else null
            } else {
                marmot().accountIdHex(trimmed)
            }
        }
    }.getOrNull()

/**
 * Publishes one decoded entity id behind the caller's lifetime fence and bumps [trimmed]'s
 * entity revision whenever a previously missing or null mapping becomes a resolved account id.
 */
internal fun AppProfilePresentations.publishNostrEntityAccountId(
    trimmed: String,
    accountIdHex: String?,
) {
    val previousHex = (nostrEntityAccountIds.lookup(trimmed) as? NostrEntityAccountIdLookup.Hit)?.accountIdHex
    nostrEntityAccountIds.put(trimmed, accountIdHex, rememberMisses = accountIdHexResolver == null)
    val pendingBump = identityWarms.takePendingEntityBump(trimmed)
    if (accountIdHex != null && (previousHex != accountIdHex || pendingBump)) {
        revisions.bumpEntity(trimmed)
    }
}

/** Schedules at most one bounded off-main bech32 -> hex decode for [trimmed] behind [profileCacheLifetime]. */
internal fun AppProfilePresentations.scheduleNostrEntityAccountIdWarm(trimmed: String) {
    if (trimmed.isEmpty() || nostrEntityAccountIds.lookup(trimmed) is NostrEntityAccountIdLookup.Hit) return
    val epoch = profileCacheLifetime.capture()
    val reservation =
        identityWarms.reserveEntity(
            reference = trimmed,
            isCurrent = { profileCacheLifetime.isCurrent(epoch) },
            isCached = { nostrEntityAccountIds.lookup(trimmed) is NostrEntityAccountIdLookup.Hit },
        )
    if (reservation is IdentityWarmReservation.Active && reservation.ownsRead) {
        launchSharedEntityWarm(trimmed, epoch, reservation.completion)
    }
}

/** Schedules bounded off-main bech32 -> hex decodes for every distinct uncached reference in [references]. */
internal fun AppProfilePresentations.preWarmNostrEntityAccountIds(references: Iterable<String>) {
    references
        .asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .forEach(::scheduleNostrEntityAccountIdWarm)
}

/**
 * Resolves a bech32/hex profile reference off-main, sharing any in-flight warm and publishing behind lifetime.
 * Never holds [AppProfileIdentityWarms.gate] while awaiting a shared flight, and runs the native decode on
 * [profileScope] so consumer cancellation does not poison surviving joiners.
 */
internal suspend fun AppProfilePresentations.resolveNostrEntityAccountIdHex(reference: String): String? {
    val trimmed = reference.trim()
    val existing = if (trimmed.isEmpty()) null else nostrEntityAccountIds.lookup(trimmed)
    return when {
        trimmed.isEmpty() -> null
        existing is NostrEntityAccountIdLookup.Hit -> existing.accountIdHex
        else -> {
            val epoch = profileCacheLifetime.capture()
            val reservation =
                identityWarms.reserveEntity(
                    reference = trimmed,
                    isCurrent = { profileCacheLifetime.isCurrent(epoch) },
                    isCached = { nostrEntityAccountIds.lookup(trimmed) is NostrEntityAccountIdLookup.Hit },
                )
            when (reservation) {
                IdentityWarmReservation.Stale -> null
                IdentityWarmReservation.Cached ->
                    (nostrEntityAccountIds.lookup(trimmed) as? NostrEntityAccountIdLookup.Hit)?.accountIdHex
                is IdentityWarmReservation.Active -> {
                    if (reservation.ownsRead) {
                        launchSharedEntityWarm(trimmed, epoch, reservation.completion)
                    }
                    reservation.completion.await()
                }
            }
        }
    }
}

/** Suspends until every distinct uncached reference in [references] has been decoded off-main. */
internal suspend fun AppProfilePresentations.warmNostrEntityAccountIdsBlocking(references: Iterable<String>) {
    val pending =
        references
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .filter { nostrEntityAccountIds.lookup(it) !is NostrEntityAccountIdLookup.Hit }
            .toList()
    if (pending.isEmpty()) return
    coroutineScope {
        pending.map { reference -> async { resolveNostrEntityAccountIdHex(reference) } }.awaitAll()
    }
}

/** Runs the single owned off-main entity decode on [profileScope] under [AppProfileIdentityWarms.gate]. */
private fun AppProfilePresentations.launchSharedEntityWarm(
    trimmed: String,
    epoch: Long,
    completion: CompletableDeferred<String?>,
) {
    profileScope.launch(marmotIoDispatcher) {
        var resolved: String? = null
        var published = false
        try {
            resolved = identityWarms.gate.withPermit { readNostrEntityAccountIdHexOffMain(trimmed) }
            published =
                nostrEntityAccountIds.putIfCurrent(
                    key = trimmed,
                    value = resolved,
                    rememberMisses = accountIdHexResolver == null,
                ) { profileCacheLifetime.isCurrent(epoch) }
            if (published) identityWarms.markPendingEntityBump(trimmed)
        } finally {
            identityWarms.releaseEntity(trimmed, completion)
            completion.complete(resolved)
        }
        if (published) {
            revisions.postToMain {
                if (profileCacheLifetime.isCurrent(epoch) && identityWarms.takePendingEntityBump(trimmed)) {
                    revisions.bumpEntity(trimmed)
                }
            }
        }
    }
}
