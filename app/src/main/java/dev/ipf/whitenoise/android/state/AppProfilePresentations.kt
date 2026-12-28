package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Profile names, avatars and npubs for presentation. Reads serve from account-scoped
 * caches so composition never crosses the FFI; misses materialize off-main and bump
 * [profileRevision] once resolved.
 */
@Suppress("TooManyFunctions") // AppState delegates each profile cache entry point here so callers are unchanged.
internal class AppProfilePresentations(
    internal val appContext: Context,
    registry: ScopedCacheRegistry,
    internal val marmotIoDispatcher: CoroutineDispatcher,
    internal val accountIdHexResolver: (suspend (String) -> String?)?,
    private val profileReader: (suspend (String) -> UserProfileMetadataFfi?)?,
    private val profileDisplayNameReader: (suspend (String) -> String?)?,
    internal val npubPresentationReader: (suspend (String) -> String?)?,
    private val profileRefreshRequest: (suspend (String) -> Unit)?,
    private val host: AppProfilePresentationHost,
) {
    internal val accounts: List<AccountSummaryFfi> get() = host.accounts
    internal val activeAccountRef: String? get() = host.activeAccountRef
    internal val profileScope: CoroutineScope get() = host.profileScope
    internal val profileCacheLifetime: StalenessGuard get() = host.profileCacheLifetime

    internal fun marmot(): MarmotInterface = host.marmot()

    /** True when the host currently owns a live native [AppMarmotRuntime] instance. */
    internal fun hasMarmotRuntime(): Boolean = host.hasMarmotRuntime()

    internal suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T = host.marmotIo(block)

    private suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T = host.marmotIo(traceSection, block)

    private fun beginHostPerformance(operation: HostPerformanceOperationFfi) = host.beginHostPerformance(operation)

    private val lock = Any()
    private val presentationObservers = mutableSetOf<(String, ProfilePresentation) -> Unit>()

    internal val npubs =
        BoundedNpubCache(
            registry = registry,
            maxEntries = BoundedNpubCache.DEFAULT_MAX_ENTRIES,
        )

    internal val defaultPseudonyms = DefaultPseudonymCache(registry)
    internal val revisions = ProfileRevisions(MAX_PROFILE_PRESENTATION_CACHE_ENTRIES)

    internal val profileRevision: Int get() = revisions.global

    internal fun profileAccountRevisionForCompose(accountIdHex: String) = revisions.forAccount(accountIdHex)

    /** Test hook: seeds a cached presentation without a profile fetch or revision bump. */
    internal fun seedPresentationForTest(
        accountIdHex: String,
        presentation: ProfilePresentation,
    ) {
        synchronized(lock) { profilePresentations.put(accountIdHex, presentation) }
    }

    /** Reads an already published presentation without scheduling work on a cache miss. */
    internal fun cachedPresentation(id: String): ProfilePresentation? = synchronized(lock) { profilePresentations[id] }

    internal fun cachedAvatarUrl(accountIdHex: String): String? = cachedPresentation(accountIdHex)?.avatarUrl

    internal fun cachedDisplayName(accountIdHex: String): String? = cachedPresentation(accountIdHex)?.displayName

    internal fun hasCachedPresentation(accountIdHex: String): Boolean = cachedPresentation(accountIdHex) != null

    /** Observes publications on Main for the lifetime of a screen that already owns local presentations. */
    internal fun observePublications(observer: (String, ProfilePresentation) -> Unit): () -> Unit {
        assertMainThread { "observePublications" }
        presentationObservers.add(observer)
        return { presentationObservers.remove(observer) }
    }

    internal fun notificationDisplayNameHint(accountIdHex: String): String? = notificationDisplayNameHints[accountIdHex]

    /** Lock-free, non-mutating warm display name lookup without acquiring profile or revision locks (#5662). */
    internal fun peekChatMemberNameOrNull(accountIdHex: String): String? =
        resolvedProfileDisplayName(
            profileDisplayName = profilePresentations.peek(accountIdHex)?.displayName,
            notificationDisplayNameHint = notificationDisplayNameHints.peek(accountIdHex),
        )

    /** Cached name for composition: the presentation name, else the notification hint, read under one lock. */
    internal fun cachedChatMemberName(accountIdHex: String): String? =
        synchronized(lock) {
            resolvedProfileDisplayName(
                profileDisplayName = profilePresentations[accountIdHex]?.displayName,
                notificationDisplayNameHint = notificationDisplayNameHints[accountIdHex],
            )
        }

    /** Remembers a notification-provided name for a sender with no hydrated presentation name. */
    internal fun recordNotificationDisplayNameHint(
        senderIdHex: String,
        hint: String,
    ) {
        val changed =
            synchronized(lock) {
                profilePresentations[senderIdHex]?.displayName == null &&
                    notificationDisplayNameHints.put(senderIdHex, hint) != hint
            }
        if (changed) revisions.bump(senderIdHex)
    }

    /** A scoped profile cache sharing this owner's lock. */
    private fun <V : Any> profileCache(
        registry: ScopedCacheRegistry,
        name: String,
        maxEntries: Int,
        lockFreePeek: Boolean = false,
    ): ScopedCache<String, V> = ScopedCache(registry, name, maxEntries, lock, lockFreePeek = lockFreePeek)

    // Store no pixels or trust decisions. Cleared alongside the other account-scoped presentations.
    internal val openedPeerAvatars =
        ScopedCache<String, OpenedPeerAvatar>(
            registry,
            "opened-peer-avatars",
            MAX_OPENED_AVATARS,
            lock,
            observable = true,
        )

    private val profilePresentations =
        profileCache<ProfilePresentation>(
            registry,
            "profile-presentations",
            MAX_PROFILE_PRESENTATION_CACHE_ENTRIES,
            lockFreePeek = true,
        )

    private val notificationDisplayNameHints =
        profileCache<String>(
            registry,
            "notification-display-name-hints",
            MAX_PROFILE_PRESENTATION_CACHE_ENTRIES,
            lockFreePeek = true,
        )

    // Materialized profile metadata, populated off-main by [refreshProfile].
    // Read accessors serve from here so composition never crosses the FFI.
    private val userProfiles =
        profileCache<UserProfileMetadataFfi>(registry, "user-profiles", MAX_USER_PROFILE_CACHE_ENTRIES)

    // Profile ids whose avatar image was requested by a recent/live conversation projection.
    private val pendingAvatarPreWarms =
        profileCache<PendingAvatarPreWarm>(registry, "pending-avatar-prewarms", MAX_PENDING_AVATAR_PREWARMS)

    // Completion shared by lazy and awaited local materialization paths. Keeping
    // the reservation account-scoped prevents duplicate FFI reads while also
    // ensuring account switches cannot expose an old account's in-flight work.
    private val profileMaterializations =
        profileCache<CompletableDeferred<Unit>>(registry, "profile-materializations", MAX_MATERIALIZING_PROFILES)

    internal val identityWarms = AppProfileIdentityWarms(registry)

    internal val nostrEntityAccountIds = NostrEntityAccountIdCache(registry = registry)

    internal val mentionProfileRequests =
        MentionProfileRequests(defer = { profileScope.launch(Dispatchers.Main) { it() } }, fetch = ::requestProfile)

    private val profileRefreshFanoutGate = Semaphore(PROFILE_REFRESH_FANOUT)

    // Bounds lazy local reads so a bind over hundreds of groups cannot park hundreds of FFI calls at once.
    internal val profileMaterializationGate = Semaphore(PROFILE_MATERIALIZATION_FANOUT)

    private val profileRefreshGate = ProfileRefreshPolicy.createGate(::isCurrentRefresh)

    suspend fun loadUserProfile(accountIdHex: String): UserProfileMetadataFfi? {
        val hostAttempt = beginHostPerformance(HostPerformanceOperationFfi.PROFILE_READ)
        val profile =
            try {
                runCatchingCancellable {
                    marmotIo(MarmotTraceSection.PROFILE_READ) { userProfile(accountIdHex) }
                }.fold(
                    onSuccess = { value ->
                        if (value == null) hostAttempt.unavailable() else hostAttempt.success()
                        value
                    },
                    onFailure = {
                        hostAttempt.failure()
                        null
                    },
                )
            } catch (cancel: CancellationException) {
                hostAttempt.cancel()
                throw cancel
            }
        if (profile == null) requestProfile(accountIdHex)
        return profile
    }

    /** Profile publication or account-cache reset invalidates last-drawn top-bar pixels. */
    internal val profilePresentationEpochForCompose: Int get() = revisions.epoch

    /**
     * Start local profile materialization and image decoding in [domain] when permitted by block state and
     * [isEligible]. Deferred warms keep their eligibility context and recheck it when the profile URL lands.
     */
    internal fun preWarmProfileAvatar(
        accountIdHex: String,
        domain: MediaTrustDomain = AvatarImageLoader.publicProfiles(),
        isEligible: () -> Boolean = { true },
    ) {
        val id = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return
        val account = (domain as? MediaTrustDomain.PublicProfiles)?.account ?: activeAccountRef
        val allowed = { !host.isProfileAvatarPreWarmBlocked(account, id) && isEligible() }
        if (!allowed()) return
        val deferrable = domain == AvatarImageLoader.publicProfiles()
        val cachedAvatar =
            synchronized(lock) {
                val avatar = profilePresentations[id]?.avatarUrl
                if (avatar != null) {
                    pendingAvatarPreWarms.remove(id)
                } else if (deferrable) {
                    pendingAvatarPreWarms.remove(id)
                    pendingAvatarPreWarms.put(id, PendingAvatarPreWarm(account, isEligible))
                }
                avatar
            }
        host.queueProfileAvatarPreWarm(cachedAvatar, domain, id, allowed)
        profilePresentation(id)
        requestProfile(id)
    }

    /** Starts a latest-wins profile refresh for one account presentation. */
    fun requestProfile(accountIdHex: String) {
        val id = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return
        // Always materialize the local SQLite record independently of relay freshness.
        // This only schedules off-main binding work; render/timeline callers stay non-blocking.
        ensureProfileMaterialized(id, includeMissingIdentity = true)
        // Captured before the job is queued: an account switch or sign-out before it starts makes it stale, and its
        // lookup must not reach the next account's relays.
        val owner = refreshOwner(profileCacheLifetime.capture())
        if (!profileRefreshGate.tryStart(id, System.currentTimeMillis(), owner)) return
        profileScope.launch {
            profileRefreshFanoutGate.withPermit { refreshProfile(id, owner) }
        }
    }

    /**
     * Materializes the local presentation (display name and avatar URL) for each id before a caller
     * publishes a timeline page. The lazy path ([profilePresentation] -> [ensureProfileMaterialized])
     * only starts on first read, so rows already on device would paint blank and then pop in (#609).
     * This suspends until every presentation is cached, so the first composition sees populated
     * names; a fire-and-forget warm would still race the publish. Reads run off-main via [marmotIo]
     * and reuse the existing materialization. It adds no new data cache, and relay freshness stays
     * with [requestProfile] and [requestProfiles].
     */
    suspend fun warmProfilePresentationsBlocking(accountIdHexes: Iterable<String>) {
        val ids =
            synchronized(lock) {
                profilePresentationIdsNeedingWarm(
                    accountIdHexes = accountIdHexes,
                    hasCachedPresentation = profilePresentations::containsKey,
                    hasMaterialization = profileMaterializations::containsKey,
                )
            }
        if (ids.isEmpty()) return
        val gate = Semaphore(WhiteNoiseAppState.PROFILE_PRESENTATION_WARM_FANOUT)
        coroutineScope {
            ids
                .map { id ->
                    async {
                        gate.withPermit {
                            val reservation = reserveProfileMaterialization(id) ?: return@withPermit
                            if (reservation.ownsRead) {
                                completeProfileMaterialization(id, reservation.completion)
                            } else {
                                reservation.completion.await()
                            }
                        }
                    }
                }.awaitAll()
        }
    }

    /** Asks [owner]'s relays, and only while it is current. Publishes only inside its account-cache lifetime. */
    suspend fun refreshProfile(
        accountIdHex: String,
        owner: ProfileRefreshOwner = refreshOwner(profileCacheLifetime.capture()),
    ) {
        var asked = isCurrentRefresh(owner)
        var hydrated = false
        var completedNormally = false
        val profile =
            try {
                if (!asked) return
                val result =
                    runCatching {
                        if (profileReader != null) {
                            profileRefreshRequest?.invoke(accountIdHex)
                            profileReader.invoke(accountIdHex)
                        } else {
                            marmotIo {
                                asked = refreshProfileFor(owner, accountIdHex) { isCurrentRefresh(owner) }
                                if (asked) userProfile(accountIdHex) else null
                            }
                        }
                    }
                result.exceptionOrNull()?.let(::rethrowIfCancellation)
                completedNormally = result.isSuccess
                result.getOrNull().also { loaded ->
                    hydrated = loaded != null || cachedDisplayName(accountIdHex) != null
                }
            } finally {
                profileRefreshGate.finish(
                    accountIdHex = accountIdHex,
                    nowMillis = System.currentTimeMillis(),
                    hydrated = hydrated,
                    failed = !completedNormally,
                    owner = owner,
                    asked = asked,
                )
            }
        if (!isCurrentRefresh(owner)) return
        val rawDisplayName = readRefreshedProfileDisplayName(accountIdHex, profile)
        val canonicalNpub = readRefreshedIdentityPresentation(accountIdHex, owner.epoch, rawDisplayName, profile)
        val hasProfileData = profile != null || rawDisplayName != null
        if (hasProfileData || canonicalNpub != null) {
            withContext(Dispatchers.Main.immediate) {
                if (isCurrentRefresh(owner)) {
                    publishNpubPresentation(accountIdHex, canonicalNpub)
                    if (hasProfileData) {
                        val current = cachedPresentation(accountIdHex) ?: ProfilePresentation.Empty
                        applyProfilePresentation(
                            accountIdHex = accountIdHex,
                            profile = profile,
                            presentation = refreshedProfilePresentation(current, profile, rawDisplayName),
                        )
                    }
                }
            }
        }
    }

    /** A missing relay result leaves the shared local materialization in charge of the name. */
    private suspend fun readRefreshedProfileDisplayName(
        accountIdHex: String,
        profile: UserProfileMetadataFfi?,
    ): String? {
        // A total miss is not an authoritative deletion and must not blank a
        // first-frame value while relay/local refresh is pending (#2094).
        val localReadInFlight = synchronized(lock) { profileMaterializations.containsKey(accountIdHex) }
        return when {
            profile == null && localReadInFlight -> null // The shared local materialization owns this read.
            profileDisplayNameReader != null ->
                runCatchingCancellable { profileDisplayNameReader.invoke(accountIdHex) }.getOrNull()
            else ->
                runCatchingCancellable {
                    marmotIo(MarmotTraceSection.DISPLAY_NAME_READ) { displayName(accountIdHex) }
                }.getOrNull()
        }
    }

    /**
     * Mention names for speech. A bubble can fall back to a shortened key
     * because it is readable, selectable, and tappable; read aloud, that key is
     * a minute of spelled base32. Naming the person generically keeps the
     * mention audible without reciting it, and keeps the sentence intact - an
     * omitted mention on a line of its own leaves nothing to speak.
     *
     * Both the speaking side and the bubble's projection must resolve names the
     * same way, or their projection ids differ and the highlight is dropped.
     */
    val unknownMentionSpeech: String by lazy { appContext.getString(R.string.group_system_someone) }

    @Suppress("MaxLineLength")
    internal fun cachedUserProfile(accountIdHex: String): UserProfileMetadataFfi? = synchronized(lock) { userProfiles[accountIdHex] }

    /** Reads the cached profile presentation for [accountIdHex], subscribing only to that account's revision. */
    internal fun profilePresentation(accountIdHex: String): ProfilePresentation {
        profileAccountRevisionForCompose(accountIdHex)
        cachedPresentation(accountIdHex)?.let { return it }
        // Cache miss: never cross the FFI on the caller's thread — these
        // accessors run during composition. Materialize from local storage
        // off-main (instant, ungated — survives an account-switch cache clear)
        // and return an empty presentation; it bumps [profileRevision] to
        // recompose once resolved. The relay refresh for freshness is the
        // wrappers' job (displayName/avatarUrl call requestProfile). See #4, #49.
        ensureProfileMaterialized(accountIdHex)
        return ProfilePresentation.Empty
    }

    /**
     * Populate the profile caches from *local* storage off the main thread.
     * `displayName`/`userProfile` are local reads (no relay/network), so this is
     * cheap and deliberately ungated — unlike the relay refresh, it must always
     * run after a cache clear (e.g. account switch) so names re-resolve at once
     * instead of waiting on a gated network round-trip.
     */
    internal fun ensureProfileMaterialized(
        accountIdHex: String,
        includeMissingIdentity: Boolean = false,
    ) {
        val id = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return
        val reservation = reserveProfileMaterialization(id, includeMissingIdentity)
        if (reservation?.ownsRead == true) {
            profileScope.launch {
                completeProfileMaterialization(id, reservation.completion, profileMaterializationGate)
            }
        }
    }

    /**
     * Join or own [id]'s in-flight local materialization. Both the lazy path and
     * the blocking first-frame warm use this reservation, so they perform at
     * most one user-profile/display-name read for an uncached id.
     */
    private fun reserveProfileMaterialization(
        id: String,
        includeMissingIdentity: Boolean = false,
    ): ProfileMaterializationReservation? =
        synchronized(lock) {
            val running = profileMaterializations[id]
            val needsIdentity =
                includeMissingIdentity &&
                    needsUnnamedIdentityWarm(id) &&
                    profilePresentations[id]?.displayName.isNullOrBlank()
            when {
                running != null -> ProfileMaterializationReservation(running, ownsRead = false)
                profilePresentations.containsKey(id) && !needsIdentity -> null
                else ->
                    CompletableDeferred<Unit>().let { completion ->
                        profileMaterializations.put(id, completion)
                        ProfileMaterializationReservation(completion, ownsRead = true)
                    }
            }
        }

    private suspend fun completeProfileMaterialization(
        id: String,
        completion: CompletableDeferred<Unit>,
        gate: Semaphore? = null,
    ) {
        try {
            if (gate == null) materializeProfileLocally(id) else gate.withPermit { materializeProfileLocally(id) }
        } finally {
            synchronized(lock) {
                if (profileMaterializations[id] === completion) {
                    profileMaterializations.remove(id)
                }
            }
            completion.complete(Unit)
        }
    }

    /**
     * Read the *local* presentation (display name + avatar URL) for [id] off the
     * main thread and publish it into the caches, dropping the result if an
     * account switch / sign-out cleared the caches mid-read (epoch guard).
     *
     * This is the single source of truth for the local materialization that both
     * the lazy async path ([ensureProfileMaterialized]) and the blocking warm
     * path ([warmProfilePresentationsBlocking]) run, so they can never diverge.
     * Reservation bookkeeping is owned by [completeProfileMaterialization], so
     * every caller shares the same in-flight local read.
     */
    private suspend fun materializeProfileLocally(id: String) {
        val epoch = profileCacheLifetime.capture()
        // Account-switch seeds can already own the profile while identity encoding is still cold.
        // Reuse the same flight without rereading or replacing that authoritative presentation.
        val hasProfile = synchronized(lock) { profilePresentations.containsKey(id) }
        val seed = if (hasProfile) null else loadAccountSwitchProfileSeed(id)
        val localName =
            seed?.displayName ?: synchronized(lock) { profilePresentations[id]?.displayName }
        val canonicalNpub = if (localName.isNullOrBlank()) readUnnamedIdentityPresentation(id, epoch) else null
        withContext(Dispatchers.Main.immediate) {
            if (profileCacheLifetime.isCurrent(epoch)) {
                publishNpubPresentation(id, canonicalNpub)
                if (seed != null && synchronized(lock) { !profilePresentations.containsKey(id) }) {
                    applyAccountSwitchProfileSeed(seed)
                }
            }
        }
    }

    /** Reads the canonical key off the UI thread on a cache miss, coalescing within [epoch]. */
    internal suspend fun readNpubPresentation(
        accountIdHex: String,
        epoch: Long = profileCacheLifetime.capture(),
    ): String? = readCoalescedNpubPresentation(accountIdHex, epoch)

    /** Read one persisted profile without mutating the active account caches. */
    internal suspend fun loadAccountSwitchProfileSeed(id: String): AccountSwitchProfileSeed =
        readLocalAccountProfileSeed(
            id = id,
            readProfile = profileReader ?: { marmotIo(MarmotTraceSection.PROFILE_READ) { userProfile(it) } },
            readDisplayName =
                profileDisplayNameReader ?: { marmotIo(MarmotTraceSection.DISPLAY_NAME_READ) { displayName(it) } },
        )

    /** Publishes sanitized authoritative metadata, including explicit profile-field removal. */
    internal fun applyAccountSwitchProfileSeed(seed: AccountSwitchProfileSeed) {
        val presentation =
            ProfilePresentation(
                displayName = seed.displayName,
                avatarUrl = seed.avatarUrl,
                avatarExplicitlyAbsent = seed.profile != null && seed.avatarUrl == null,
            )
        applyProfilePresentation(seed.accountIdHex, seed.profile, presentation)
    }

    /**
     * Store a freshly-resolved [presentation] and bump [profileRevision] if it
     * changed. Pure in-memory state work, no FFI — safe on the main thread.
     * The blocking FFI reads are the caller's job to run off-main (see
     * [refreshProfile]).
     */
    private fun applyProfilePresentation(
        accountIdHex: String,
        profile: UserProfileMetadataFfi?,
        presentation: ProfilePresentation,
    ) {
        assertMainThread { "applyProfilePresentation" }
        val (changed, pendingPreWarm) =
            synchronized(lock) {
                val profileChanged = profile?.let { userProfiles.put(accountIdHex, it) != it } ?: false
                val presentationChanged = profilePresentations.put(accountIdHex, presentation) != presentation
                val changed = profileChanged || presentationChanged
                if (presentation.displayName != null) notificationDisplayNameHints.remove(accountIdHex)
                val pending =
                    if (presentation.avatarUrl != null) pendingAvatarPreWarms.remove(accountIdHex) else null
                changed to pending
            }
        if (pendingPreWarm != null) {
            val allowed = {
                pendingPreWarm.accountRef == activeAccountRef &&
                    !host.isProfileAvatarPreWarmBlocked(activeAccountRef, accountIdHex) &&
                    pendingPreWarm.isEligible()
            }
            if (allowed()) {
                val domain = AvatarImageLoader.publicProfiles()
                host.queueProfileAvatarPreWarm(presentation.avatarUrl, domain, accountIdHex, allowed)
            }
        }
        if (changed) {
            presentationObservers.forEach { it(accountIdHex, presentation) }
            revisions.bump(accountIdHex)
            host.onProfilePresentationChanged(accountIdHex, presentation)
        }
    }

    /** Drops every cached profile presentation so each surface re-reads identity from the engine. */
    internal fun notifyProfilesChanged() {
        assertMainThread { "notifyProfilesChanged" }
        synchronized(lock) {
            openedPeerAvatars.clear()
            profilePresentations.clear()
            userProfiles.clear()
            pendingAvatarPreWarms.clear()
            profileMaterializations.clear()
        }
        revisions.invalidateAll()
    }
}

/** Identifies one profile picture loaded by the profile sheet during this viewer's current cache lifetime. */
internal data class OpenedPeerAvatar(
    val viewer: String,
    val url: String,
    val lifetime: Long,
)

private const val PROFILE_REFRESH_FANOUT = 6
internal const val PROFILE_MATERIALIZATION_FANOUT = 4
private const val MAX_OPENED_AVATARS = 64
private const val MAX_PROFILE_PRESENTATION_CACHE_ENTRIES = 4096
private const val MAX_USER_PROFILE_CACHE_ENTRIES = 4096
private const val MAX_PENDING_AVATAR_PREWARMS = 64
private const val MAX_MATERIALIZING_PROFILES = 4096
