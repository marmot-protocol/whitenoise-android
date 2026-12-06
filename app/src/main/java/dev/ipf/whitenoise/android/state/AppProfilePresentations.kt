package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** App-state inputs the profile presentation cache reads at call time. */
internal interface AppProfilePresentationHost {
    val accounts: List<AccountSummaryFfi>
    val activeAccountRef: String?
    val profileScope: CoroutineScope
    val profileCacheLifetime: StalenessGuard

    fun marmot(): MarmotInterface

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T

    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    /** A changed presentation refreshes notification identities and private contact overrides. */
    fun onProfilePresentationChanged(
        accountIdHex: String,
        presentation: ProfilePresentation,
    )
}

/**
 * Profile names, avatars and npubs for presentation. Reads serve from account-scoped
 * caches so composition never crosses the FFI; misses materialize off-main and bump
 * [profileRevision] once resolved.
 */
@Suppress("TooManyFunctions") // AppState delegates each profile cache entry point here so callers are unchanged.
internal class AppProfilePresentations(
    internal val appContext: Context,
    registry: ScopedCacheRegistry,
    private val marmotIoDispatcher: CoroutineDispatcher,
    internal val accountIdHexResolver: (suspend (String) -> String?)?,
    private val profileReader: (suspend (String) -> UserProfileMetadataFfi?)?,
    private val profileDisplayNameReader: (suspend (String) -> String?)?,
    private val npubPresentationReader: (suspend (String) -> String?)?,
    private val profileRefreshRequest: (suspend (String) -> Unit)?,
    private val host: AppProfilePresentationHost,
) {
    internal val accounts: List<AccountSummaryFfi> get() = host.accounts
    private val activeAccountRef: String? get() = host.activeAccountRef
    private val profileScope: CoroutineScope get() = host.profileScope
    private val profileCacheLifetime: StalenessGuard get() = host.profileCacheLifetime

    internal fun marmot(): MarmotInterface = host.marmot()

    internal suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T = host.marmotIo(block)

    private suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T = host.marmotIo(traceSection, block)

    private fun beginHostPerformance(operation: HostPerformanceOperationFfi) = host.beginHostPerformance(operation)

    private val lock = Any()

    internal val npubs =
        BoundedNpubCache(
            registry = registry,
            maxEntries = BoundedNpubCache.DEFAULT_MAX_ENTRIES,
        )

    // staleness-exempt: observable profile versions invalidate narrowly keyed Compose projections.
    internal var profileRevision by mutableIntStateOf(0)
        private set
    private val profileAccountRevisions = ProfileAccountRevisions(MAX_PROFILE_PRESENTATION_CACHE_ENTRIES)

    internal fun profileAccountRevisionForCompose(accountIdHex: String) = profileAccountRevisions.revision(accountIdHex)

    internal fun bumpProfileAccountRevision(accountIdHex: String) = profileAccountRevisions.bump(accountIdHex)

    /** Invalidates every profile-keyed Compose projection after a cache or nickname reset. */
    internal fun resetProfileAccountRevisions() = profileAccountRevisions.reset()

    /** Advances the global revision so every profile-reading Compose projection recomposes. */
    internal fun bumpProfileRevision() {
        profileRevision += 1
    }

    /** Bumps the global revision and drops per-account revisions after cross-account cache invalidation. */
    internal fun invalidateProfileRevisions() {
        profileRevision += 1
        profileAccountRevisions.reset()
    }

    /** Test hook: seeds a cached presentation without a profile fetch or revision bump. */
    internal fun seedPresentationForTest(
        accountIdHex: String,
        presentation: ProfilePresentation,
    ) {
        synchronized(lock) { profilePresentations.put(accountIdHex, presentation) }
    }

    internal fun cachedAvatarUrl(accountIdHex: String): String? = synchronized(lock) { profilePresentations[accountIdHex]?.avatarUrl }

    internal fun cachedDisplayName(accountIdHex: String): String? = synchronized(lock) { profilePresentations[accountIdHex]?.displayName }

    internal fun hasCachedPresentation(accountIdHex: String): Boolean = synchronized(lock) { profilePresentations.containsKey(accountIdHex) }

    internal fun notificationDisplayNameHint(accountIdHex: String): String? = notificationDisplayNameHints[accountIdHex]

    /** Cached name for composition: the presentation name, else the notification hint, read under one lock. */
    internal fun cachedChatMemberName(accountIdHex: String): String? =
        synchronized(lock) {
            resolvedProfileDisplayName(
                profileDisplayName = profilePresentations[accountIdHex]?.displayName,
                notificationDisplayNameHint = notificationDisplayNameHints[accountIdHex],
            )
        }

    /**
     * Remembers a notification-provided name for a sender with no hydrated presentation name.
     * Returns whether the hint changed; the caller's revision bump follows on this owner.
     */
    internal fun recordNotificationDisplayNameHint(
        senderIdHex: String,
        hint: String,
    ): Boolean {
        val changed =
            synchronized(lock) {
                if (profilePresentations[senderIdHex]?.displayName != null) {
                    false
                } else {
                    notificationDisplayNameHints.put(senderIdHex, hint) != hint
                }
            }
        if (changed) {
            profileRevision += 1
            profileAccountRevisions.bump(senderIdHex)
        }
        return changed
    }

    private val profilePresentations =
        ScopedCache<String, ProfilePresentation>(
            registry = registry,
            name = "profile-presentations",
            maxEntries = MAX_PROFILE_PRESENTATION_CACHE_ENTRIES,
            lock = lock,
        )

    private val notificationDisplayNameHints =
        ScopedCache<String, String>(
            registry = registry,
            name = "notification-display-name-hints",
            maxEntries = MAX_PROFILE_PRESENTATION_CACHE_ENTRIES,
            lock = lock,
        )

    // Materialized profile metadata, populated off-main by [refreshProfile].
    // Read accessors serve from here so composition never crosses the FFI.
    private val userProfiles =
        ScopedCache<String, UserProfileMetadataFfi>(
            registry = registry,
            name = "user-profiles",
            maxEntries = MAX_USER_PROFILE_CACHE_ENTRIES,
            lock = lock,
        )

    // Profile ids whose avatar image was requested by a recent/live conversation
    // projection. Kept separate from general profile materialization so opening a
    // large roster does not trigger unsolicited image-host traffic.
    private val pendingAvatarPreWarmAccountIds =
        ScopedSet<String>(
            registry = registry,
            name = "pending-avatar-prewarms",
            maxEntries = MAX_PENDING_AVATAR_PREWARMS,
            lock = lock,
        )

    // Completion shared by lazy and awaited local materialization paths. Keeping
    // the reservation account-scoped prevents duplicate FFI reads while also
    // ensuring account switches cannot expose an old account's in-flight work.
    private val profileMaterializations =
        ScopedCache<String, CompletableDeferred<Unit>>(
            registry = registry,
            name = "profile-materializations",
            maxEntries = MAX_MATERIALIZING_PROFILES,
            lock = lock,
        )

    internal val nostrEntityAccountIds = NostrEntityAccountIdCache()

    internal val mentionProfileRequests =
        MentionProfileRequests(defer = { profileScope.launch(Dispatchers.Main) { it() } }, fetch = ::requestProfile)

    private val profileRefreshFanoutGate = Semaphore(PROFILE_REFRESH_FANOUT)

    private val profileRefreshGate = ProfileRefreshGate(PROFILE_REFRESH_RETRY_COOLDOWN_MILLIS)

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
    internal val profilePresentationEpochForCompose: Int get() = profileAccountRevisions.epoch

    /**
     * Start local profile materialization and image decoding without waiting for
     * either. Chat/message projections call this before notification delivery,
     * and [applyProfilePresentation] queues the image as soon as local storage (or
     * a relay refresh) yields a sanitized URL. The decode runs in [domain], the
     * caller's account's public profiles. Only the active account's caller queues
     * that later warm, which runs in the active account's worker.
     */
    internal fun preWarmProfileAvatar(
        accountIdHex: String,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain = AvatarImageLoader.publicProfiles(),
    ) {
        val id = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return
        val deferrable = domain == AvatarImageLoader.publicProfiles()
        val cachedAvatar =
            synchronized(lock) {
                val avatar = profilePresentations[id]?.avatarUrl
                if (avatar != null) {
                    pendingAvatarPreWarmAccountIds.remove(id)
                } else if (deferrable) {
                    // Reinsert to keep the set in recent-conversation order, so a
                    // live sender never sits behind old avatarless profiles.
                    pendingAvatarPreWarmAccountIds.remove(id)
                    pendingAvatarPreWarmAccountIds.add(id)
                }
                avatar
            }
        AvatarImageLoader.preWarm(cachedAvatar, domain)
        // Starts an ungated local materialization on a miss and observes its
        // revision; applyProfilePresentation consumes the pending warm above once
        // the URL lands. The relay refresh remains independently cooldown-gated.
        profilePresentation(id)
        requestProfile(id)
    }

    /** Starts a latest-wins profile refresh for one account presentation. */
    fun requestProfile(accountIdHex: String) {
        val id = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return
        // Always materialize the local SQLite record independently of relay freshness.
        // This only schedules off-main binding work; render/timeline callers stay non-blocking.
        ensureProfileMaterialized(id, includeMissingIdentity = true)
        if (!profileRefreshGate.tryStart(id, System.currentTimeMillis())) return
        // Snapshot the cache epoch now, before the job is queued. A switch or
        // sign-out can clear the caches in the gap before this coroutine starts,
        // so the staleness check must compare against the epoch at request time,
        // not whatever it has become by the time the body runs.
        val requestEpoch = profileCacheLifetime.capture()
        profileScope.launch {
            profileRefreshFanoutGate.withPermit {
                refreshProfile(id, requestEpoch)
            }
        }
    }

    fun requestProfiles(accountIdHexes: Iterable<String>) {
        accountIdHexes.forEach { requestProfile(it) }
    }

    /**
     * Eagerly materialize the *local* profile presentation (display name +
     * avatar URL) for each id from on-device storage, ahead of any row asking
     * for it. The lazy path ([profilePresentation] → [ensureProfileMaterialized])
     * only fires when a composable first reads `displayName`/`avatarUrl` during
     * its initial paint, so for a chat whose history is already on device the
     * sender name + avatar slot render empty for a few frames and then pop in
     * once the off-main local read lands and bumps [profileRevision] (#609).
     * This suspends until every sender's presentation is materialized into the
     * caches, so a caller that awaits it before publishing a timeline page
     * guarantees the first composition observes a populated presentation rather
     * than [ProfilePresentation.Empty] — closing the per-row hydration flicker
     * entirely (rather than just narrowing it, as a fire-and-forget warm would:
     * a launch-and-return warm races the synchronous publish and can still lose,
     * leaving rows blank on the first frame).
     *
     * The reads run off the main thread via [marmotIo]; only cache writes touch
     * the main thread. This is *not* a new Android-owned data cache: it reuses
     * the existing in-memory presentation materialization, just scheduled
     * proactively and awaited. The gated relay refresh for freshness stays the
     * job of [requestProfile]/[requestProfiles].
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

    /** Publishes refreshed profile data only inside the active account-cache lifetime. */
    suspend fun refreshProfile(
        accountIdHex: String,
        epoch: Long = profileCacheLifetime.capture(),
    ) {
        val profile =
            try {
                val result =
                    runCatching {
                        if (profileReader != null) {
                            profileRefreshRequest?.invoke(accountIdHex)
                            profileReader.invoke(accountIdHex)
                        } else {
                            marmotIo {
                                val activeAccountRelays =
                                    activeAccountRef
                                        ?.let { runCatchingCancellable { accountNip65Relays(it) }.getOrNull() }
                                        .orEmpty()
                                val relays =
                                    profileLookupRelays(
                                        bootstrapRelays = MarmotClient.bootstrapRelays,
                                        activeAccountRelays = activeAccountRelays,
                                    )
                                refreshProfile(accountIdHex, relays)
                                userProfile(accountIdHex)
                            }
                        }
                    }
                // Don't let runCatching swallow cancellation: rethrow so the
                // profileScope job actually stops. finish() still runs in finally,
                // so the refresh gate is released either way (no stuck in-flight).
                result.exceptionOrNull()?.let(::rethrowIfCancellation)
                result.getOrNull()
            } finally {
                profileRefreshGate.finish(accountIdHex, System.currentTimeMillis())
            }
        val rawDisplayName = readRefreshedProfileDisplayName(accountIdHex, profile)
        val canonicalNpub = readNpubPresentation(accountIdHex)
        val hasProfileData = profile != null || rawDisplayName != null
        if (hasProfileData || canonicalNpub != null) {
            // Drop the result if an account switch / sign-out cleared the caches
            // while this refresh was in flight, so we don't repopulate them with
            // the previous account's data.
            withContext(Dispatchers.Main.immediate) {
                if (profileCacheLifetime.isCurrent(epoch)) {
                    publishNpubPresentation(accountIdHex, canonicalNpub)
                    if (!hasProfileData) return@withContext
                    val current =
                        synchronized(lock) {
                            profilePresentations[accountIdHex] ?: ProfilePresentation.Empty
                        }
                    applyProfilePresentation(
                        accountIdHex = accountIdHex,
                        profile = profile,
                        presentation = refreshedProfilePresentation(current, profile, rawDisplayName),
                    )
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
        val localReadInFlight =
            synchronized(lock) { profileMaterializations.containsKey(accountIdHex) }
        return if (profile == null && localReadInFlight) {
            null // The shared local materialization owns this read.
        } else if (profileDisplayNameReader != null) {
            runCatchingCancellable { profileDisplayNameReader.invoke(accountIdHex) }.getOrNull()
        } else {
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

    internal fun warmProfile(accountIdHex: String) {
        userProfile(accountIdHex)
        requestProfile(accountIdHex)
    }

    @Suppress("MaxLineLength")
    internal fun cachedUserProfile(accountIdHex: String): UserProfileMetadataFfi? = synchronized(lock) { userProfiles[accountIdHex] }

    internal fun profilePresentation(accountIdHex: String): ProfilePresentation {
        profileRevision
        synchronized(lock) {
            profilePresentations[accountIdHex]?.let { return it }
        }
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
                completeProfileMaterialization(id, reservation.completion)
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
            val needsIdentity =
                includeMissingIdentity && npubs.get(id) == null && profilePresentations[id]?.displayName.isNullOrBlank()
            profileMaterializations[id]?.let { running ->
                ProfileMaterializationReservation(running, ownsRead = false)
            } ?: if (profilePresentations.containsKey(id) && !needsIdentity) {
                null
            } else {
                CompletableDeferred<Unit>().let { completion ->
                    profileMaterializations.put(id, completion)
                    ProfileMaterializationReservation(completion, ownsRead = true)
                }
            }
        }

    private suspend fun completeProfileMaterialization(
        id: String,
        completion: CompletableDeferred<Unit>,
    ) {
        try {
            materializeProfileLocally(id)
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
        val canonicalNpub = if (localName.isNullOrBlank()) readNpubPresentation(id) else null
        withContext(Dispatchers.Main.immediate) {
            if (profileCacheLifetime.isCurrent(epoch)) {
                publishNpubPresentation(id, canonicalNpub)
                seed?.let(::applyAccountSwitchProfileSeed)
            }
        }
    }

    /** Uses the existing materialization/refresh owners; identity encoding never runs in name composition. */
    private suspend fun readNpubPresentation(accountIdHex: String): String? =
        runCatchingCancellable {
            val cached = npubs.get(accountIdHex)
            val encoded =
                cached ?: if (npubPresentationReader != null) {
                    withContext(marmotIoDispatcher) { npubPresentationReader.invoke(accountIdHex) }
                } else {
                    marmotIo { this.npub(accountIdHex) }
                }
            npubPresentation(accountIdHex, encoded) { null }.takeIf(String::isNotEmpty)
        }.getOrNull()

    /** Canonical encoding is presentation-only; publish its revision behind the caller's lifetime fence. */
    private fun publishNpubPresentation(
        accountIdHex: String,
        canonicalNpub: String?,
    ) {
        if (canonicalNpub == null || npubs.get(accountIdHex) == canonicalNpub) return
        npubs.put(accountIdHex, canonicalNpub)
        profileRevision += 1
        profileAccountRevisions.bump(accountIdHex)
    }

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
        applyProfilePresentation(
            accountIdHex = seed.accountIdHex,
            profile = seed.profile,
            presentation =
                ProfilePresentation(
                    displayName = seed.displayName,
                    avatarUrl = seed.avatarUrl,
                ),
        )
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
        val (changed, shouldPreWarm) =
            synchronized(lock) {
                val profileChanged = profile?.let { userProfiles.put(accountIdHex, it) != it } ?: false
                val presentationChanged = profilePresentations.put(accountIdHex, presentation) != presentation
                val changed = profileChanged || presentationChanged
                if (presentation.displayName != null) notificationDisplayNameHints.remove(accountIdHex)
                val shouldPreWarm =
                    presentation.avatarUrl != null && pendingAvatarPreWarmAccountIds.remove(accountIdHex)
                changed to shouldPreWarm
            }
        if (shouldPreWarm) {
            AvatarImageLoader.preWarm(presentation.avatarUrl, AvatarImageLoader.publicProfiles())
        }
        if (changed) {
            profileRevision += 1
            profileAccountRevisions.bump(accountIdHex)
            host.onProfilePresentationChanged(accountIdHex, presentation)
        }
    }

    /** Drops every cached profile presentation so each surface re-reads identity from the engine. */
    internal fun notifyProfilesChanged() {
        assertMainThread { "notifyProfilesChanged" }
        synchronized(lock) {
            profilePresentations.clear()
            userProfiles.clear()
            pendingAvatarPreWarmAccountIds.clear()
            profileMaterializations.clear()
        }
        profileRevision += 1
        profileAccountRevisions.reset()
    }
}

private const val PROFILE_REFRESH_RETRY_COOLDOWN_MILLIS = 60_000L
private const val PROFILE_REFRESH_FANOUT = 6
private const val MAX_PROFILE_PRESENTATION_CACHE_ENTRIES = 4096
private const val MAX_USER_PROFILE_CACHE_ENTRIES = 4096
private const val MAX_PENDING_AVATAR_PREWARMS = 64
private const val MAX_MATERIALIZING_PROFILES = 4096
