@file:Suppress("TooManyFunctions") // The profile readers share one cache owner and its lookup rules.

package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer

// Name, npub, avatar and mention readers over the profile presentation cache. They read
// cached presentations only and leave misses to the owner's off-main materialization.

/** The account's published or local name, or a generated name before the short-npub fallback. */
internal fun AppProfilePresentations.networkDisplayName(accountIdHex: String): String {
    val name = networkDisplayNameOrNull(accountIdHex)
    return name ?: cachedDefaultPseudonym(accountIdHex) ?: shortNpub(accountIdHex)
}

/** The published or local account name for [accountIdHex], or null when only its public key could name it. */
internal fun AppProfilePresentations.networkDisplayNameOrNull(accountIdHex: String): String? {
    profileDisplayName(accountIdHex)?.let { return it }
    requestProfile(accountIdHex)
    return localAccountNameOrNull(accountIdHex)
}

// Pure read for use inside remember{}: returns the cached display name or null.
// Reads the presentation map directly (not profilePresentation(), whose lazy
// ensureProfileMaterialized is a side effect) and observes only this account's
// revision so unrelated profile updates never recompose this row.
internal fun AppProfilePresentations.chatMemberNameCached(accountIdHex: String): String? {
    profileAccountRevisionForCompose(accountIdHex)
    return cachedChatMemberName(accountIdHex)
}

/** Cached member name or generated fallback, with identity warming kept off the caller thread. */
internal fun AppProfilePresentations.chatMemberTitleCached(accountIdHex: String): String {
    val cachedName = chatMemberNameCached(accountIdHex)
    return cachedName ?: cachedUnnamedTitle(accountIdHex)
}

/**
 * Presentation-only account title for composition. Unlike [displayName],
 * this never performs a synchronous Marmot fallback when the npub cache is
 * cold; callers can request profile hydration from a side effect.
 */
internal fun AppProfilePresentations.accountDisplayNameCached(accountIdHex: String): String =
    accountDisplayNameCachedOrNull(accountIdHex) ?: cachedUnnamedTitle(accountIdHex)

/** [accountDisplayNameCached] without its generated or key fallback: a hinted, published or local account name. */
internal fun AppProfilePresentations.accountDisplayNameCachedOrNull(accountIdHex: String): String? =
    chatMemberNameCached(accountIdHex) ?: localAccountNameOrNull(accountIdHex)

/** Carries the display name source into a restorable recipient selection. */
internal data class AccountSelectionName(
    val text: String?,
    val fromNotification: Boolean = false,
)

/** Reads the published name before the transient notification hint, with the caller's normal lookup policy. */
internal fun AppProfilePresentations.accountSelectionName(
    accountIdHex: String,
    cachedOnly: Boolean,
): AccountSelectionName {
    val published = if (cachedOnly) cachedDisplayName(accountIdHex) else profilePresentation(accountIdHex).displayName
    ProfileSanitizer.displayName(published)?.let { return AccountSelectionName(it) }
    val rawHint = notificationDisplayNameHint(accountIdHex)
    val hint = notificationDisplayNameHint(rawHint)
    return if (hint != null) {
        AccountSelectionName(hint, fromNotification = true)
    } else {
        if (!cachedOnly) requestProfile(accountIdHex)
        AccountSelectionName(localAccountNameOrNull(accountIdHex))
    }
}

private fun AppProfilePresentations.localAccountNameOrNull(accountIdHex: String): String? {
    val accountLabel = accounts.firstOrNull { it.accountIdHex == accountIdHex }?.label
    return networkDisplayNameFallback(accountLabel, accountIdHex) { "" }.takeIf(String::isNotEmpty)
}

internal fun AppProfilePresentations.profileDisplayName(accountIdHex: String): String? =
    resolvedProfileDisplayName(
        profileDisplayName = profilePresentation(accountIdHex).displayName,
        notificationDisplayNameHint = notificationDisplayNameHint(accountIdHex),
    )

internal fun AppProfilePresentations.shortNpub(accountIdHex: String): String {
    val npub = npubForDisplay(accountIdHex)
    if (npub.isEmpty()) return ""
    return IdentityFormatter.short(npub, prefix = 10, suffix = 8)
}

/**
 * Main-thread presentation fallbacks may consult only the in-memory
 * encoding cache. A cold cache must not synchronously cross the
 * Marmot/UniFFI boundary; notification enrichment and UI side effects can
 * resolve the canonical identity later.
 */
internal fun AppProfilePresentations.cachedShortNpubOrUnknown(accountIdHex: String): String =
    npubs
        .get(accountIdHex)
        ?.takeIf(String::isNotBlank)
        ?.let { IdentityFormatter.short(it, prefix = 10, suffix = 8) }
        ?: appContext.getString(R.string.unknown)

internal fun AppProfilePresentations.cachedNpub(hex: String): String? = npubs.get(hex)?.takeIf(String::isNotBlank)

/**
 * Returns a cached canonical npub for presentation without crossing the FFI on the caller's thread.
 * Observes [accountIdHex]'s narrow revision and schedules one deduplicated off-main warm on a miss,
 * returning empty rather than exposing raw hex.
 */
internal fun AppProfilePresentations.npubForDisplay(accountIdHex: String): String {
    profileAccountRevisionForCompose(accountIdHex)
    val cached = npubs.get(accountIdHex)
    if (cached != null) return npubPresentation(accountIdHex, cached) { null }
    scheduleNpubWarm(accountIdHex)
    return ""
}

/**
 * Returns a non-empty operational identity reference. This intentionally
 * falls back to [accountIdHex] when encoding fails; UI must use
 * [npubForDisplay] or [shortNpub] instead.
 */
internal fun AppProfilePresentations.npub(accountIdHex: String): String {
    val cached = npubs.get(accountIdHex)
    val resolved =
        operationalNpub(accountIdHex, cached) {
            marmot().npub(accountIdHex)
        }
    if (cached == null && resolved.startsWith("npub1")) {
        npubs.put(accountIdHex, resolved)
    }
    return resolved
}

/** Resolves a bech32/hex profile reference off-main, preserving cancellation and test-seam errors. */
internal suspend fun AppProfilePresentations.accountIdHex(reference: String): String? {
    accountIdHexResolver?.invoke(reference)?.let { return it }
    return runCatchingCancellable { marmotIo { accountIdHex(reference) } }.getOrNull()
}

internal suspend fun AppProfilePresentations.resolveAccountIdHex(reference: String): String? {
    accountIdHexResolver?.invoke(reference)?.let { return it }
    return marmotIo { accountIdHex(reference) }
}

// Pure profile-record read for Compose remember blocks. The caller owns prefetching.
internal fun AppProfilePresentations.userProfileCached(accountIdHex: String): UserProfileMetadataFfi? {
    profileRevision
    return cachedUserProfile(accountIdHex)
}

internal fun AppProfilePresentations.userProfile(accountIdHex: String): UserProfileMetadataFfi? {
    // Observe profile cache invalidations for Compose callers.
    profileRevision
    return cachedUserProfile(accountIdHex) ?: run {
        ensureProfileMaterialized(accountIdHex)
        requestProfile(accountIdHex)
        null
    }
}

/** Public profile picture URL for display, requesting the profile once when no avatar is known yet. */
internal fun AppProfilePresentations.avatarUrl(accountIdHex: String): String? {
    val avatar = profilePresentation(accountIdHex).avatarUrl
    if (avatar == null) requestProfile(accountIdHex)
    return avatar
}

/** Distinguishes a pending local profile read from a resolved profile without a picture. */
internal fun AppProfilePresentations.isProfilePresentationUnresolved(id: String): Boolean = !hasCachedPresentation(id)

/** Mention (npub/nprofile) display name or null; reads only that account's revision. A miss defers a fetch. */
internal fun AppProfilePresentations.mentionDisplayName(
    bech32: String,
    localNickname: (String) -> String? = { null },
): String? {
    val accountIdHex = nostrEntityAccountIdHex(bech32) ?: return null
    profileAccountRevisionForCompose(accountIdHex)
    val resolved =
        Snapshot.withoutReadObservation {
            localNickname(accountIdHex) ?: profileDisplayName(accountIdHex)
        }
    if (resolved == null) mentionProfileRequests.request(accountIdHex)
    return resolved ?: peekDefaultPseudonym(accountIdHex)
}

/** Mention (npub/nprofile) display name for [accountRef], preferring that account's private nickname. */
internal fun WhiteNoiseAppState.mentionDisplayNameFor(
    accountRef: String?,
    bech32: String,
): String? =
    profiles.mentionDisplayName(bech32) { accountIdHex ->
        contactDetails.contactNicknameWithoutRevision(accountRef, accountIdHex)
    }

@Suppress("MaxLineLength")
internal fun AppProfilePresentations.mentionSpeechName(bech32: String): String? = mentionDisplayName(bech32) ?: unknownMentionSpeech

/**
 * Atomic cache-only bech32 (npub/nprofile) → hex lookup for composition and derived readers that
 * must distinguish a cached permanent miss from a cold miss that just triggered an off-main warm.
 */
internal fun AppProfilePresentations.lookupNostrEntityAccountIdForDisplay(bech32: String): NostrEntityAccountIdLookup {
    val trimmed = bech32.trim()
    if (trimmed.isEmpty()) return NostrEntityAccountIdLookup.Hit(null)
    revisions.forEntity(trimmed)
    return nostrEntityAccountIds.lookup(trimmed).also {
        if (it is NostrEntityAccountIdLookup.Miss) scheduleNostrEntityAccountIdWarm(trimmed)
    }
}

/**
 * Cache-only bech32 (npub/nprofile) → hex pubkey reader for composition and UI display paths.
 * Subscribes to that reference's narrow entity revision and triggers one deduplicated off-main
 * decode on a miss without crossing the FFI or blocking the caller's thread.
 */
internal fun AppProfilePresentations.nostrEntityAccountIdHex(bech32: String): String? =
    (lookupNostrEntityAccountIdForDisplay(bech32) as? NostrEntityAccountIdLookup.Hit)?.accountIdHex

/**
 * Cache-only bech32 (npub/nprofile) → hex pubkey reader for self-mention detection (#414).
 * Never crosses the FFI on the caller's thread; misses schedule an off-main decode and return
 * null until the entity revision advances.
 */
internal fun AppProfilePresentations.accountIdHexForMention(bech32: String): String? = nostrEntityAccountIdHex(bech32)

/**
 * Resolves a mention npub's display name strictly from lock-free warm in-memory snapshots without
 * scheduling warms, acquiring locks, mutating cache order, or opening encrypted storage (#5662).
 */
internal fun WhiteNoiseAppState.warmDraftMentionDisplayNameOrNull(
    accountRef: String?,
    npub: String,
    isValidCandidate: (String) -> Boolean = { true },
): String? {
    val hex = profiles.nostrEntityAccountIds.peekNonNull(npub) ?: return null
    return contactDetails.contactDisplayNameIfWarmOrNull(accountRef, hex, isValidCandidate)
}

/**
 * Resolves a decoded draft mention's display name for [accountRef], validating the private nickname
 * with [isValidCandidate] before falling back to the hydrated public profile name (#5662).
 */
internal fun WhiteNoiseAppState.draftMentionDisplayNameOrNull(
    accountRef: String?,
    accountIdHex: String,
    isValidCandidate: (String) -> Boolean,
): String? = contactDetails.contactDisplayNameCachedOrNull(accountRef, accountIdHex, isValidCandidate)

/**
 * Cache-only bech32 (npub/nprofile) → hex pubkey reader for profile surfaces (#1432).
 * Returns the cached hex immediately when warm or schedules one off-main decode on a miss;
 * callers that need guaranteed resolution should use [accountIdHex] off-main.
 */
@Suppress("MaxLineLength")
internal fun AppProfilePresentations.profileReferenceAccountIdHex(reference: String): String? = nostrEntityAccountIdHex(reference)

/**
 * Whether a mention/profile [bech32] (npub/nprofile) resolves from cache to an account
 * that is in [members] — the active group's roster snapshot for this message render.
 * Roster membership is separate from profile-name presentation: external profile references
 * use the same username styling. On a cold cache this returns false immediately and schedules
 * an off-main decode that recomposes this reader once settled.
 */
internal fun AppProfilePresentations.isRosterMember(
    bech32: String,
    members: List<AppGroupMemberRecordFfi>,
): Boolean {
    val hex = nostrEntityAccountIdHex(bech32)?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return members.any { it.memberIdHex.equals(hex, ignoreCase = true) }
}

/** Requests passive profile refreshes for distinct, non-blank [accountIdHexes]. */
internal fun AppProfilePresentations.requestProfiles(accountIdHexes: Iterable<String>) {
    accountIdHexes
        .asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .forEach(::requestProfile)
}

internal fun AppProfilePresentations.warmProfile(accountIdHex: String) {
    userProfile(accountIdHex)
    requestProfile(accountIdHex)
}

internal fun profilePresentationIdsNeedingWarm(
    accountIdHexes: Iterable<String>,
    hasCachedPresentation: (String) -> Boolean,
    hasMaterialization: (String) -> Boolean,
): List<String> =
    accountIdHexes
        .asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .filter { id -> !hasCachedPresentation(id) || hasMaterialization(id) }
        .toList()

/** Same authored-name precedence as a member row, without starting an individual relay lookup. */
internal fun WhiteNoiseAppState.cachedRosterNameOrNull(
    accountRef: String?,
    id: String,
): String? = contactNicknameFor(accountRef, id) ?: profiles.accountDisplayNameCachedOrNull(id)

/** Preserve the row's pseudonym and short-key fallbacks while the batch fills its cache. */
internal fun WhiteNoiseAppState.cachedRosterTitle(
    accountRef: String?,
    id: String,
): String = cachedRosterNameOrNull(accountRef, id) ?: defaultPseudonymOrNull(id) ?: shortNpub(id)
