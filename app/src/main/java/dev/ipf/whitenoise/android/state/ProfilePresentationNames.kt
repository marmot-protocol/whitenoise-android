package dev.ipf.whitenoise.android.state

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.createStateForRunningScreens
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.Locale

internal data class ProfilePresentationRevision(
    val profiles: Int,
    val contactNicknames: Int,
)

internal data class ProfileAccountRevision(
    val epoch: Int,
    val account: Int,
)

/** Returns the storage owner when the contact is a different identity from that owner. */
internal fun contactNicknameAccountRefForAccess(
    accountRef: String?,
    accounts: List<AccountSummaryFfi>,
    contactPubkeyHex: String,
): String? {
    val account = accountRef ?: return null
    val isSelf = accounts.any { it.label == account && it.accountIdHex.equals(contactPubkeyHex, ignoreCase = true) }
    if (isSelf) return null
    return account
}

internal fun isLocalContactAccount(
    accounts: List<AccountSummaryFfi>,
    accountIdHex: String,
): Boolean = accounts.any { it.accountIdHex.equals(accountIdHex, ignoreCase = true) }

/**
 * MDK's cached display name when it is a real name. Without a profile MDK falls back to the account label, which
 * is the raw public key for signer accounts; that is dropped so the short npub is shown instead.
 */
internal fun mdkFallbackDisplayName(raw: String?): String? {
    val name = ProfileSanitizer.displayName(raw)
    return name?.takeUnless(IdentityFormatter::isNostrIdentityFallback)
}

internal fun networkDisplayNameFallback(
    accountLabel: String?,
    accountIdHex: String,
    shortNpub: (String) -> String,
): String {
    val label = accountLabel?.takeIf { it.isNotBlank() }
    if (label != null && !IdentityFormatter.isNostrIdentityFallback(label)) {
        return label
    }
    return shortNpub(accountIdHex)
}

/** The cached or freshly encoded npub for [accountIdHex], or empty rather than a non-npub or the raw hex. */
internal fun npubPresentation(
    accountIdHex: String,
    cachedNpub: String?,
    encode: (String) -> String?,
): String {
    val candidate = cachedNpub ?: runCatching { encode(accountIdHex) }.getOrNull()
    return candidate
        ?.takeIf { it.startsWith("npub1") && !it.equals(accountIdHex, ignoreCase = true) }
        .orEmpty()
}

/**
 * Fail-closed npub for visible/copy profile and message surfaces. Keeps an
 * already-canonical [reference] when it is not the raw account hex, lowercasing an
 * all-uppercase key; otherwise derives through [npubForDisplay] from [resolvedAccountIdHex].
 */
internal fun presentationNpubFromReference(
    reference: String,
    resolvedAccountIdHex: String?,
    npubForDisplay: (String) -> String,
): String {
    if (
        reference.startsWith("npub1", ignoreCase = true) &&
        resolvedAccountIdHex?.equals(reference, ignoreCase = true) != true
    ) {
        // Bech32 allows one case; an all-uppercase key is the same key, so show and copy its canonical lowercase.
        return if (reference == reference.uppercase(Locale.ROOT)) reference.lowercase(Locale.ROOT) else reference
    }
    return resolvedAccountIdHex?.let(npubForDisplay).orEmpty()
}

internal fun operationalNpub(
    accountIdHex: String,
    cachedNpub: String?,
    encode: (String) -> String?,
): String = cachedNpub ?: runCatching { encode(accountIdHex) }.getOrNull() ?: accountIdHex

/** Owns bounded Compose invalidations for individual profile presentations. */
internal class ProfileAccountRevisions(
    private val maxEntries: Int,
) {
    private val lock = Any()

    // staleness-exempt: observable profile version, not an async publication guard.
    private var profileAccountRevisionEpoch by mutableIntStateOf(0)

    // staleness-exempt: bounded per-account ordering value, not an async publication guard.
    private var profileAccountRevisionSequence = 0
    private val bumpedStates = LinkedHashMap<String, MutableIntState>()
    private val observedStates = HashMap<String, ObservedStateRef>()
    private val observedQueue = ReferenceQueue<MutableIntState>()
    private var hasUnpublishedState = true

    val epoch: Int get() = profileAccountRevisionEpoch

    fun revision(accountIdHex: String): ProfileAccountRevision {
        val normalized = accountIdHex.trim().lowercase(Locale.ROOT)
        val account = if (normalized.isEmpty()) 0 else stateForRead(normalized).intValue
        return ProfileAccountRevision(
            epoch = profileAccountRevisionEpoch,
            account = account,
        )
    }

    fun bump(accountIdHex: String) {
        val normalized = accountIdHex.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return
        val sequence: Int
        val state: MutableIntState
        val evictedState: MutableIntState?
        val shouldNotifyInitialized: Boolean
        synchronized(lock) {
            drainClearedObservedLocked()
            profileAccountRevisionSequence += 1
            sequence = profileAccountRevisionSequence
            state =
                bumpedStates.remove(normalized)
                    ?: observedStates.remove(normalized)?.get()
                    ?: createStateForRunningScreens { mutableIntStateOf(0) }.also { hasUnpublishedState = true }
            bumpedStates[normalized] = state
            evictedState = evictOldestIfOverCapacityLocked()
            shouldNotifyInitialized = hasUnpublishedState
            hasUnpublishedState = false
        }
        if (shouldNotifyInitialized) Snapshot.notifyObjectsInitialized()
        state.intValue = sequence
        evictedState?.intValue = 0
    }

    fun reset() {
        val shouldNotifyInitialized: Boolean
        val cleared =
            synchronized(lock) {
                drainClearedObservedLocked()
                profileAccountRevisionSequence = 0
                val old = bumpedStates.entries.toList()
                bumpedStates.clear()
                for ((key, state) in old) {
                    observedStates[key] = ObservedStateRef(key, state, observedQueue)
                }
                shouldNotifyInitialized = hasUnpublishedState
                hasUnpublishedState = false
                old
            }
        if (shouldNotifyInitialized) Snapshot.notifyObjectsInitialized()
        for ((_, state) in cleared) {
            state.intValue = 0
        }
        profileAccountRevisionEpoch += 1
    }

    private fun stateForRead(normalized: String): MutableIntState =
        synchronized(lock) {
            drainClearedObservedLocked()
            bumpedStates[normalized]
                ?: observedStates[normalized]?.get()
                ?: createStateForRunningScreens { mutableIntStateOf(0) }.also { created ->
                    observedStates[normalized] = ObservedStateRef(normalized, created, observedQueue)
                    hasUnpublishedState = true
                }
        }

    private fun evictOldestIfOverCapacityLocked(): MutableIntState? {
        if (bumpedStates.size <= maxEntries) return null
        val oldest = bumpedStates.entries.iterator().next()
        bumpedStates.remove(oldest.key)
        observedStates[oldest.key] = ObservedStateRef(oldest.key, oldest.value, observedQueue)
        return oldest.value
    }

    private fun drainClearedObservedLocked() {
        while (true) {
            val cleared = observedQueue.poll() as? ObservedStateRef ?: break
            if (observedStates[cleared.key] === cleared) {
                observedStates.remove(cleared.key)
            }
        }
    }

    private class ObservedStateRef(
        val key: String,
        state: MutableIntState,
        queue: ReferenceQueue<MutableIntState>,
    ) : WeakReference<MutableIntState>(state, queue)
}

/**
 * Global and per-account profile revisions that Compose reads to invalidate profile projections.
 *
 * [bump] is main-thread confined. The first bump of a burst advances [global] at once; later bumps in the same
 * main-looper turn only mark it pending, and one posted flush applies a single trailing increment. A burst of N
 * hydration completions therefore recomposes global readers O(1) times and the final state always advances after
 * the last completion. Per-account revisions are never deferred, so narrowly keyed readers update immediately.
 */
internal class ProfileRevisions(
    maxAccounts: Int,
    private val postToMain: (Runnable) -> Unit = MainLooperPost,
) {
    private var burstOpen = false
    private var trailingPending = false
    private val flushBurst =
        Runnable {
            burstOpen = false
            if (trailingPending) {
                trailingPending = false
                global += 1
            }
        }

    // staleness-exempt: observable profile versions invalidate narrowly keyed Compose projections.
    var global by mutableIntStateOf(0)
        private set

    // staleness-exempt: advances only on non-interactive profile/account resets so top-bar avatars skip switch churn.
    var retainedAvatarResetEpoch by mutableIntStateOf(0)
        private set
    private val accounts = ProfileAccountRevisions(maxAccounts)
    private val entities = ProfileAccountRevisions(maxAccounts)

    val epoch: Int get() = accounts.epoch

    fun forAccount(accountIdHex: String): ProfileAccountRevision = accounts.revision(accountIdHex)

    /** Observes only [reference]'s narrow bech32-to-hex revision without subscribing to global updates. */
    fun forEntity(reference: String): ProfileAccountRevision = entities.revision(reference)

    /** Advances the global revision so every profile-reading projection recomposes. */
    fun bumpGlobal() {
        global += 1
    }

    fun bumpAccount(accountIdHex: String) = accounts.bump(accountIdHex)

    /** Advances only [reference]'s entity revision so readers of other mentions do not recompose. */
    fun bumpEntity(reference: String) = entities.bump(reference)

    /** One profile changed: advances the global revision and that account's revision. */
    fun bump(accountIdHex: String) {
        accounts.bump(accountIdHex)
        if (burstOpen) {
            trailingPending = true
            return
        }
        global += 1
        burstOpen = true
        postToMain(flushBurst)
    }

    /** Invalidates every profile-keyed projection after a cache or nickname reset. */
    fun resetAccounts() = accounts.reset()

    /** Posts [block] to the main looper without touching kotlinx [Dispatchers.Main] test hooks. */
    fun postToMain(block: () -> Unit) = postToMain(Runnable(block))

    /** Cross-account cache invalidation: advances the global revision and drops per-account and entity revisions. */
    fun invalidateAll(resetRetainedAvatars: Boolean = true) {
        global += 1
        accounts.reset()
        entities.reset()
        if (resetRetainedAvatars) retainedAvatarResetEpoch += 1
    }
}

private val MainLooperPost: (Runnable) -> Unit by lazy {
    val handler = Handler(Looper.getMainLooper())
    ({ task -> handler.post(task) })
}
