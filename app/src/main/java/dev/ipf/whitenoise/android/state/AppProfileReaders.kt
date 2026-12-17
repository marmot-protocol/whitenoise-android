@file:Suppress("TooManyFunctions") // The profile readers share one cache owner and its lookup rules.

package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import kotlinx.coroutines.runBlocking

// Name, npub, avatar and mention readers over the profile presentation cache. They read
// cached presentations only and leave misses to the owner's off-main materialization.

/** The account's published or local name, or its short npub when only the key can name it. */
internal fun AppProfilePresentations.networkDisplayName(accountIdHex: String): String {
    val name = networkDisplayNameOrNull(accountIdHex)
    return name ?: shortNpub(accountIdHex)
}

/** The published or local account name for [accountIdHex], or null when only its public key could name it. */
internal fun AppProfilePresentations.networkDisplayNameOrNull(accountIdHex: String): String? {
    profileDisplayName(accountIdHex)?.let { return it }
    requestProfile(accountIdHex)
    val accountLabel = accounts.firstOrNull { it.accountIdHex == accountIdHex }?.label
    return networkDisplayNameFallback(accountLabel, accountIdHex) { "" }.takeIf(String::isNotEmpty)
}

// Pure read for use inside remember{}: returns the cached display name or null.
// Reads the presentation map directly (not profilePresentation(), whose lazy
// ensureProfileMaterialized is a side effect) and observes only this account's
// revision so unrelated profile updates never recompose this row.
internal fun AppProfilePresentations.chatMemberNameCached(accountIdHex: String): String? {
    profileAccountRevisionForCompose(accountIdHex)
    return cachedChatMemberName(accountIdHex)
}

internal fun AppProfilePresentations.chatMemberTitleCached(accountIdHex: String): String {
    val cachedName = chatMemberNameCached(accountIdHex)
    return cachedName ?: cachedShortNpubOrUnknown(accountIdHex)
}

/**
 * Presentation-only account title for composition. Unlike [displayName],
 * this never performs a synchronous Marmot fallback when the npub cache is
 * cold; callers can request profile hydration from a side effect.
 */
internal fun AppProfilePresentations.accountDisplayNameCached(accountIdHex: String): String {
    chatMemberNameCached(accountIdHex)?.let { return it }
    val accountLabel = accounts.firstOrNull { it.accountIdHex == accountIdHex }?.label
    return networkDisplayNameFallback(accountLabel, accountIdHex, ::cachedShortNpubOrUnknown)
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

/** Returns a canonical npub for presentation, or empty rather than exposing raw hex. */
internal fun AppProfilePresentations.npubForDisplay(accountIdHex: String): String {
    val cached = npubs.get(accountIdHex)
    return npubPresentation(accountIdHex, cached) {
        marmot().npub(accountIdHex)
    }.also { resolved ->
        if (resolved.isNotEmpty() && cached == null) {
            npubs.put(accountIdHex, resolved)
        }
    }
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
    return resolved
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

internal fun AppProfilePresentations.nostrEntityAccountIdHex(bech32: String): String? =
    nostrEntityAccountIds.resolve(bech32.trim(), rememberMisses = accountIdHexResolver == null) { trimmed ->
        runCatching { marmot().accountIdHex(trimmed) }.getOrNull()
            ?: accountIdHexResolver?.let { resolve -> runBlocking { resolve(trimmed) } }
    }

/**
 * Public bech32 (npub/nprofile) → hex pubkey resolver for the renderer's
 * self-mention detection (#414). Pure FFI/local encoding (no storage read),
 * so it's safe to call from the receiver-bubble path; returns null when the
 * reference doesn't normalize to a pubkey.
 */
internal fun AppProfilePresentations.accountIdHexForMention(bech32: String): String? = nostrEntityAccountIdHex(bech32)

/**
 * Same pure decode for surfaces that must know the identity on their first
 * composed frame. The profile sheet uses it so its height is settled before
 * the open animation starts (#1432); callers still need [accountIdHex] for
 * references this can't normalize locally.
 */
@Suppress("MaxLineLength")
internal fun AppProfilePresentations.profileReferenceAccountIdHex(reference: String): String? = nostrEntityAccountIdHex(reference)

/**
 * Whether a mention/profile [bech32] (npub/nprofile) resolves to an account
 * that is in [members] — the active group's roster snapshot for this
 * message render. Roster membership is separate from profile-name
 * presentation: external profile references use the same username styling.
 * Pure FFI/local encoding + roster comparison (case-insensitive, as hex
 * casing round-trips through the FFI); an unresolvable reference is never a
 * member.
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
