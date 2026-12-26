package dev.ipf.whitenoise.android.state

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Resolves a canonical npub off-main without blocking Main, returning empty if encoding fails. */
@Suppress("MaxLineLength")
internal suspend fun WhiteNoiseAppState.resolveNpubForDisplay(accountIdHex: String): String = profiles.resolveNpubForDisplay(accountIdHex)

/** Resolves a bech32/hex profile reference off-main without blocking Main. */
@Suppress("MaxLineLength")
internal suspend fun WhiteNoiseAppState.resolveNostrEntityAccountIdHex(bech32: String): String? = profiles.resolveNostrEntityAccountIdHex(bech32)

/** Pre-warms canonical npubs off-main for every uncached account id. */
internal fun WhiteNoiseAppState.preWarmNpubs(accountIdHexes: Iterable<String>) {
    profiles.preWarmNpubs(accountIdHexes)
}

/** Suspends while pre-warming canonical npubs off-main for every uncached account id. */
internal suspend fun WhiteNoiseAppState.warmNpubsBlocking(accountIdHexes: Iterable<String>) {
    profiles.warmNpubsBlocking(accountIdHexes)
}

/** Pre-warms bech32 -> hex account IDs off-main for every uncached mention/profile reference. */
internal fun WhiteNoiseAppState.preWarmNostrEntityAccountIds(references: Iterable<String>) {
    profiles.preWarmNostrEntityAccountIds(references)
}

/** Suspends while pre-warming bech32 -> hex account IDs off-main for every uncached reference. */
internal suspend fun WhiteNoiseAppState.warmNostrEntityAccountIdsBlocking(references: Iterable<String>) {
    profiles.warmNostrEntityAccountIdsBlocking(references)
}

/**
 * Opens an in-app profile sheet for a tapped Nostr profile entity without crossing the FFI on Main.
 * Hits the warm cache synchronously; on a cold cache decodes and encodes off-main behind a
 * latest-wins presentation token, the active account-cache lifetime, and runtime generation.
 */
internal fun WhiteNoiseAppState.presentNostrProfileAsync(
    bech32: String,
    origin: Rect? = null,
) {
    val trimmed = bech32.trim()
    if (trimmed.isEmpty()) return
    val token = profiles.identityWarms.nextProfilePresentationToken()
    val cachedHex =
        if (isHexAccountId(trimmed)) {
            trimmed.lowercase(Locale.ROOT)
        } else {
            (profiles.nostrEntityAccountIds.lookup(trimmed) as? NostrEntityAccountIdLookup.Hit)?.accountIdHex
        }
    val cachedNpub = cachedHex?.let(profiles::cachedNpub)
    if (cachedHex != null && cachedNpub != null) {
        presentProfile(cachedNpub, origin = origin)
        return
    }
    val presentationId = pendingProfilePresentationId
    val invite = pendingProfileSheet.openingInvite
    val epoch = profileCacheLifetime.capture()
    val runtime = runtimeGeneration
    profileScope.launch {
        val hex = cachedHex ?: resolveNostrEntityAccountIdHex(trimmed) ?: return@launch
        val npub = resolveNpubForDisplay(hex).ifBlank { hex }
        withContext(Dispatchers.Main.immediate) {
            if (isProfilePresentationCurrent(token, presentationId, epoch, runtime)) {
                pendingProfileSheet.openedFrom(invite) { presentProfile(npub, origin = origin) }
            }
        }
    }
}

/**
 * Resolves a known [accountIdHex] to its canonical npub without crossing the FFI on Main and
 * delivers it to [onResolved] only while this remains the latest profile presentation request
 * inside the active account-cache lifetime and runtime generation. A late delivery still belongs to the invitation
 * this call was made from ([PendingProfileSheet.openedFrom]).
 */
internal fun WhiteNoiseAppState.openAccountProfileWith(
    accountIdHex: String,
    onResolved: (String) -> Unit,
) {
    val trimmed = accountIdHex.trim()
    if (trimmed.isEmpty()) return
    val token = profiles.identityWarms.nextProfilePresentationToken()
    val cachedNpub = profiles.cachedNpub(trimmed)
    if (cachedNpub != null) {
        onResolved(cachedNpub)
        return
    }
    val presentationId = pendingProfilePresentationId
    val invite = pendingProfileSheet.openingInvite
    val epoch = profileCacheLifetime.capture()
    val runtime = runtimeGeneration
    profileScope.launch {
        val npub = resolveNpubForDisplay(trimmed).ifBlank { trimmed }
        withContext(Dispatchers.Main.immediate) {
            if (isProfilePresentationCurrent(token, presentationId, epoch, runtime)) {
                pendingProfileSheet.openedFrom(invite) { onResolved(npub) }
            }
        }
    }
}

/** True when an async profile presentation request is still the latest and owns the active account/runtime. */
private fun WhiteNoiseAppState.isProfilePresentationCurrent(
    token: Long,
    presentationId: Long,
    epoch: Long,
    runtime: Int,
): Boolean {
    val latest =
        profiles.identityWarms.isLatestProfilePresentationToken(token) &&
            pendingProfilePresentationId == presentationId
    return latest && profileCacheLifetime.isCurrent(epoch) && runtimeGeneration == runtime
}

/**
 * Opens an in-app profile sheet for a known account hex id without crossing the FFI on Main.
 * Uses the cached canonical npub when warm, otherwise encodes off-main behind the latest-wins
 * profile presentation token, [pendingProfilePresentationId], and active account-cache lifetime.
 */
internal fun WhiteNoiseAppState.presentAccountProfileAsync(
    accountIdHex: String,
    origin: Rect? = null,
) {
    openAccountProfileWith(accountIdHex) { npub -> presentProfile(npub, origin = origin) }
}
