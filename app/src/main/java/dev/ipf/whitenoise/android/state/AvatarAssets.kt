package dev.ipf.whitenoise.android.state

import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX
import dev.ipf.whitenoise.android.media.DisplayAvatarKey

/**
 * Byte budget for one batched read, MarmotKit's documented maximum. The engine already validated and
 * stored the bytes, and returns an entry only when it fits the budget; anything larger stays deferred
 * and renders a placeholder until MDK supplies a usable asset. No separate URL acquisition is started.
 */
internal const val DURABLE_AVATAR_MAX_BYTES: ULong = 16_777_216uL

/**
 * Whether MarmotKit should be asked to acquire this asset. `READY` needs nothing, and an acquisition the
 * engine already queued or is fetching would only be repeated. Let MDK reconsider policy holds as the
 * network and relationships change. A block must be lifted before we ask again.
 */
internal fun AvatarAssetFfi.wantsAcquisition(): Boolean =
    availability != AvatarAvailabilityFfi.READY &&
        acquisition != AvatarAcquisitionStateFfi.QUEUED &&
        acquisition != AvatarAcquisitionStateFfi.FETCHING &&
        acquisition != AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT

/**
 * Whether this asset can be drawn right now. `STALE` still has usable bytes, so it renders while the
 * account worker refreshes; `MISSING` and `INVALIDATED` have nothing to show.
 */
internal fun AvatarAssetFfi.isRenderable(): Boolean =
    reference != null &&
        (availability == AvatarAvailabilityFfi.READY || availability == AvatarAvailabilityFfi.STALE)

/**
 * The cache key a durable avatar occupies in [AvatarImageLoader]. The account and content revision are
 * part of it, so another account's bytes and a refreshed avatar's previous bytes never render, and it can
 * never collide with a URL key.
 */
internal fun AvatarAssetFfi.cacheKey(accountRef: String): String? {
    val ref = reference ?: return null
    return "$STORED_AVATAR_KEY_PREFIX$accountRef:$ref@$contentRevision"
}

/**
 * Bytes MarmotKit already holds for [asset], decoded and cached, or null when it has none to give. Use it
 * ahead of the network path: the bytes are durable, so this works offline and needs no fetch.
 *
 * A visible asset the engine does not hold yet is also requested here, because MarmotKit acquires avatars
 * only for targets a screen names; the acquired bytes arrive as a later projection with a new content
 * revision, which re-keys the caller. Missing or deferred local bytes remain a lazy placeholder; the
 * caller never substitutes a second URL acquisition for an authoritative MDK asset. The decode runs in
 * [domain]'s worker, or the domain the chat list names for this asset when null. Only callers serving a screen
 * that is showing (rows, the cold-start prewarm, prepared avatar windows) pass [abandonable], letting a decode
 * that is still queued once all of them have left be skipped. [mayRequest] is asked right before MDK is told to
 * acquire a missing picture.
 */
@Suppress("LongParameterList") // Optional scheduling and cache ownership belong to the request.
internal suspend fun WhiteNoiseAppState.durableAvatar(
    asset: AvatarAssetFfi?,
    accountRef: String? = activeAccountRef,
    acquireMissing: Boolean = true,
    mayRequest: (() -> Boolean)? = null,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain? = null,
    abandonable: Boolean = false,
    displayKey: DisplayAvatarKey? = null,
    checkDisplayCache: Boolean = true,
): ImageBitmap? {
    val ownedAsset = asset?.copy()
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    if (acquireMissing && ownedAsset?.wantsAcquisition() == true) {
        requestAvatars(listOf(ownedAsset.target), accountRef, mayRequest)
    }
    val account = accountRef
    val renderable = ownedAsset?.takeIf(AvatarAssetFfi::isRenderable)
    val key = account?.let { renderable?.cacheKey(it) }
    if (account == null || renderable == null || key == null) return null
    val decodeDomain = domain ?: durableAvatarDomain(renderable, account)
    val derivative = displayKey?.takeIf { it.storedKey() == key && AvatarImageLoader.cachedImage(key) == null }
    val diskGeneration = displayAvatars.generation(account)
    if (derivative != null && checkDisplayCache) restoreDisplayAvatar(derivative, diskGeneration, lifetime)
    val needsDecode = derivative != null && AvatarImageLoader.cachedImage(key) == null
    return try {
        AvatarImageLoader.loadStored(key, lifetime, decodeDomain, abandonable) {
            readDurableAvatarBytes(account, renderable)
        }
    } finally {
        // Cache publication can satisfy a row's adoption waiter before this caller resumes.
        if (needsDecode) persistDisplayAvatar(checkNotNull(derivative), diskGeneration)
    }
}

/**
 * The worker domain of a chat-list row's avatar: a group's encrypted picture belongs to its conversation, a group's
 * URL picture decodes single-use, and any other row shows a person's published picture.
 */
internal fun chatListAvatarDomain(
    item: ChatListItem,
    accountRef: String?,
): dev.ipf.whitenoise.android.media.MediaTrustDomain =
    dev.ipf.whitenoise.android.ui.common.groupAvatarDecodeDomain(
        dev.ipf.whitenoise.android.core.GroupProjector
            .ownsGroupPicture(item),
        dev.ipf.whitenoise.android.core.GroupProjector
            .pictureIsMemberPinned(item.group),
        accountRef,
        item.group.groupIdHex,
    )

/**
 * The worker domain of a durable [asset] some chat-list row selects, or single-use when no current row selects it,
 * since the asset alone does not say whether a group or a person owns it.
 */
internal fun WhiteNoiseAppState.durableAvatarDomain(
    asset: AvatarAssetFfi,
    accountRef: String,
): dev.ipf.whitenoise.android.media.MediaTrustDomain =
    chatListItemsForAvatarDomains()
        .firstOrNull { item ->
            item.selectedAvatarAsset?.let {
                it.reference == asset.reference && it.contentRevision == asset.contentRevision
            } == true
        }?.let { chatListAvatarDomain(it, accountRef) }
        ?: dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique

/** Accepts bytes only for the immutable reference/revision selected by this presentation. */
internal fun AvatarBytesFfi.matchesAvatarAsset(asset: AvatarAssetFfi): Boolean {
    val ownsSelection = reference == asset.reference && contentRevision == asset.contentRevision
    val readable = availability == AvatarAvailabilityFfi.READY || availability == AvatarAvailabilityFfi.STALE
    val boundedPayload = !deferred && bytes.isNotEmpty() && bytes.size.toULong() <= DURABLE_AVATAR_MAX_BYTES
    return ownsSelection && readable && boundedPayload
}

/** A coalesced off-main read from MDK's existing validated store; never substitutes an unrelated payload. */
private suspend fun WhiteNoiseAppState.readDurableAvatarBytes(
    account: String,
    asset: AvatarAssetFfi,
    maxBytes: ULong = DURABLE_AVATAR_MAX_BYTES,
): ByteArray? {
    val payload =
        runCatchingCancellable {
            marmotIo { readAvatarAssets(account, listOf(checkNotNull(asset.reference)), maxBytes) }
        }.getOrNull()?.singleOrNull()
    return payload?.takeIf { it.matchesAvatarAsset(asset) && it.bytes.size.toULong() <= maxBytes }?.bytes
}

/** Captures an export of the original retained image, without acquisition or cross-owner completion. */
internal fun WhiteNoiseAppState.retainedAvatarBytesReader(
    asset: AvatarAssetFfi?,
    accountRef: String?,
    maxBytes: ULong = DURABLE_AVATAR_MAX_BYTES,
): (suspend () -> ByteArray?)? {
    val selected = asset?.takeIf { it.isRenderable() }?.copy()
    val account = accountRef
    val owner = if (selected != null && account != null) captureHostPerformanceRuntimeOwner() else null
    if (selected == null || account == null || owner == null) return null
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    return {
        if (ownsHostPerformanceRuntimeOwner(owner) && AvatarImageLoader.currentCacheLifetime() == lifetime) {
            readDurableAvatarBytes(account, selected, maxBytes)?.takeIf {
                ownsHostPerformanceRuntimeOwner(owner) && AvatarImageLoader.currentCacheLifetime() == lifetime
            }
        } else {
            null
        }
    }
}

/**
 * Asks MarmotKit to acquire avatars for [targets] it does not hold yet. Acquisition is the engine's own
 * bounded, retrying work, so this only names the targets a screen is showing and never waits for bytes. The call can
 * wait for its thread, so [mayRequest] is asked there, and null is always yes.
 */
internal suspend fun WhiteNoiseAppState.requestAvatars(
    targets: Collection<String>,
    accountRef: String? = activeAccountRef,
    mayRequest: (() -> Boolean)? = null,
) {
    val wanted = targets.filter { it.isNotBlank() }.distinct().takeIf { it.isNotEmpty() } ?: return
    val account = accountRef ?: return
    runCatchingCancellable {
        marmotIo { if (mayRequest?.invoke() != false) requestAvatarAssets(account, wanted) }
    }
}

/** Drops the account's stored avatars; the engine re-acquires what the screens ask for next. */
internal suspend fun WhiteNoiseAppState.clearDurableAvatars() {
    val account = activeAccountRef ?: return
    runCatchingCancellable { marmotIo { clearAvatarCache(account) } }
    clearDisplayAvatarAccount(account)
}
