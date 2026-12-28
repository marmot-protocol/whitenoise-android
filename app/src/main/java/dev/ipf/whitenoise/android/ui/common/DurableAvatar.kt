package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.forOwner
import dev.ipf.whitenoise.android.core.loadWhenAllowed
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.durableAvatar
import dev.ipf.whitenoise.android.state.isRenderable
import dev.ipf.whitenoise.android.state.requestAvatars
import dev.ipf.whitenoise.android.state.wantsAcquisition
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The bytes MarmotKit already stores for [asset], decoded once and held in the shared avatar cache. The
 * read is keyed by reference and content revision, so a refreshed avatar reloads and an unchanged one
 * never does; a cached image is returned on the first frame so re-entering a screen never blanks it.
 * While a new content revision of the same drawable reference is read, the pixels this call site last
 * showed stay up and are swapped in place once the replacement is ready, or kept if the read fails (#3284).
 * A returning list may supply the same valid fallback through its owner-bound prepared window. Exact
 * completed loads join that window even when they finish after its preparation budget; fallback pixels
 * keep their original revision. Null when no valid picture is known; authoritative misses stay placeholders.
 * The decode runs in [domain]'s worker, or the domain the chat list names for this asset when null.
 * A surface no larger than a chat row may name its own [rowCopyEdgePx]: a resident row-sized copy of at least that
 * edge then draws until the full pixels it still loads arrive, so an evicted picture never starts as the fallback.
 * MDK is asked to acquire [pictureOwner]'s picture only while [permission] still allows it (#6279).
 */
@Composable
@Suppress("LongParameterList") // Presentation and cache ownership are explicit at this boundary.
internal fun rememberDurableAvatar(
    appState: WhiteNoiseAppState,
    asset: AvatarAssetFfi?,
    accountRef: String? = appState.activeAccountRef,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain? = null,
    seededImage: ImageBitmap? = null,
    displayKey: DisplayAvatarKey? = null,
    acquireMissing: Boolean = true,
    rowCopyEdgePx: Int? = null,
    permission: PicturePermission? = LocalPicturePermission.current,
    pictureOwner: String? = null,
): ImageBitmap? {
    val ownedAsset = asset?.copy()
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val cacheKey = accountRef?.let { ownedAsset?.takeIf { it.isRenderable() }?.cacheKey(it) }
    val pins = ownedPreparedGroupAvatarPixels(appState, accountRef, lifetime)
    val prepared = pins?.imageFor(ownedAsset, cacheKey)
    val rowEdgePx = LocalChatRowAvatarEdgePx.current
    val displayed = remember(appState) { DisplayedAvatarPixels() }
    val owner = displayedAvatarOwner(ownedAsset, accountRef, appState.runtimeGeneration, lifetime)
    // The availability rides in the key so a `MISSING` asset with the same reference still re-runs the
    // acquisition request once the engine reports it.
    val loaded =
        key(
            appState,
            appState.runtimeGeneration,
            accountRef,
            lifetime,
            cacheKey,
            ownedAsset?.availability,
            acquireMissing,
            permission,
        ) {
            val initial = prepared ?: cacheKey?.let { AvatarImageLoader.cachedImage(it) ?: seededImage }
            val missing = ownedAsset.missingForAcquisition(acquireMissing, initial)
            if (missing != null && LocalAvatarLoadsAllowed.current) {
                LaunchedEffect(missing.target, missing.acquisition) {
                    appState.acquireWhenAllowed(missing, accountRef, permission?.forOwner(pictureOwner))
                }
            }
            key(ownedAsset?.target, ownedAsset?.acquisition) {
                rememberRecoverableAvatar(
                    initialImage = initial,
                    enabled = ownedAsset != null,
                    awaitCached = cacheKey?.let { candidate -> { AvatarImageLoader.awaitCached(candidate, lifetime) } },
                ) {
                    loadWhenAllowed(permission?.forOwner(pictureOwner)) {
                        appState.durableAvatar(
                            ownedAsset,
                            accountRef,
                            acquireMissing = acquireMissing,
                            mayRequest = it,
                            domain = domain,
                            abandonable = true,
                            displayKey = displayKey,
                        )
                    }
                }.value
            }
        }
    // A chat row draws its row-sized copy until its own load brings full pixels, which other surfaces then reuse.
    val exact =
        loaded ?: prepared ?: rememberRowCopy(cacheKey, rowEdgePx, lifetime) ?: interimRowCopy(cacheKey, rowCopyEdgePx)
            ?: seededImage
    val shown = exact ?: displayed.retainedFor(owner) ?: pins?.retainedFor(ownedAsset)
    SideEffect {
        displayed.owner = owner
        displayed.image = shown
        // Only exact loaded pixels may enter the window; a prior revision used as fallback stays prior, and a
        // row-sized copy never stands in for full pixels on another surface.
        pins?.recordCompleted(ownedAsset, exact?.takeUnless(ChatRowAvatarPixels::isRowCopy))
    }
    return shown
}

/** Asks MDK to download [asset], or waits until [permission] allows that (#6279). */
private suspend fun WhiteNoiseAppState.acquireWhenAllowed(
    asset: AvatarAssetFfi,
    accountRef: String?,
    permission: (() -> Boolean)?,
) {
    loadWhenAllowed(permission) {
        requestAvatars(listOf(asset.target), accountRef, mayRequest = it)
        null
    }
}

/** Returns this asset when [acquireMissing] is true, cached pixels exist, and MDK still needs to acquire it. */
private fun AvatarAssetFfi?.missingForAcquisition(
    acquireMissing: Boolean,
    initial: ImageBitmap?,
): AvatarAssetFfi? = this?.takeIf { acquireMissing && initial != null && it.wantsAcquisition() }

/**
 * The row-sized pixel edge of a chat-list row, provided only by the chat list, whose rows may then draw the
 * [ChatRowAvatarPixels] copy of a stored picture. Null elsewhere, where a surface needs full decoded pixels.
 */
internal val LocalChatRowAvatarEdgePx = staticCompositionLocalOf<Int?> { null }

/**
 * The [ChatRowAvatarPixels] copy of [key] for a chat-list row, read on every composition so a resident copy shows on
 * the row's first frame, or the copy the residency worker publishes while the row waits. Null off the chat list.
 */
@Composable
private fun rememberRowCopy(
    key: String?,
    rowEdgePx: Int?,
    lifetime: Long,
): ImageBitmap? {
    if (key == null || rowEdgePx == null) return null
    // Keyed so a copy published for an earlier picture is dropped when the row's picture changes.
    val published =
        key(key, rowEdgePx, lifetime) {
            produceState<ImageBitmap?>(null) { value = ChatRowAvatarPixels.await(key, rowEdgePx) }
        }
    return ChatRowAvatarPixels.get(key, rowEdgePx) ?: published.value
}

/**
 * A resident row-sized copy of [key] at least [edgePx] wide, read once per composition for a small surface off the
 * chat list. It never waits for a copy and never enters the decoded cache, so the surface's full load still runs.
 */
private fun interimRowCopy(
    key: String?,
    edgePx: Int?,
): ImageBitmap? = if (key == null || edgePx == null) null else ChatRowAvatarPixels.get(key, edgePx)

@Composable
private fun ownedPreparedGroupAvatarPixels(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    lifetime: Long,
) = LocalPreparedGroupAvatarPixels.current?.takeIf {
    it.matchesOwner(accountRef, appState.runtimeGeneration, lifetime)
}

/** Pixels a [rememberDurableAvatar] call site last committed, and the selection they were drawn for. */
private class DisplayedAvatarPixels {
    var owner: DisplayedAvatarOwner? = null
    var image: ImageBitmap? = null

    /** The committed pixels while [current] is still the selection they were drawn for, else null. */
    fun retainedFor(current: DisplayedAvatarOwner?): ImageBitmap? = image.takeIf { current != null && owner == current }
}

/**
 * Everything but the content revision being refreshed: another account, runtime, cache lifetime, target or
 * reference never inherits displayed pixels, and an asset that is no longer drawable has no owner at all.
 */
private fun displayedAvatarOwner(
    asset: AvatarAssetFfi?,
    accountRef: String?,
    runtimeGeneration: Int,
    lifetime: Long,
): DisplayedAvatarOwner? {
    val drawable = asset?.takeIf { it.isRenderable() }
    return if (drawable == null || accountRef == null) {
        null
    } else {
        DisplayedAvatarOwner(accountRef, runtimeGeneration, lifetime, drawable.target, drawable.reference)
    }
}

/** The drawable selection a displayed avatar belongs to, apart from the content revision being refreshed. */
private data class DisplayedAvatarOwner(
    val accountRef: String,
    val runtimeGeneration: Int,
    val lifetime: Long,
    val target: String,
    val reference: String?,
)

/** Precomposed rows can adopt prepared pixels. The viewport owns interactive avatar demand. */
internal val LocalAvatarLoadsAllowed = compositionLocalOf { true }

/**
 * Keeps a missing avatar eligible for one attempt per recovery event while visible.
 * Call inside the avatar's identity key so a replacement cannot retain old pixels.
 *
 * [awaitCached] lets a placeholder adopt pixels another consumer publishes for the same key while this one
 * stays visible (#3557). It must only wait on the cache — never fetch, read or decode — so it adds no
 * acquisition, and elapsed time alone still starts nothing.
 */
@Composable
internal fun rememberRecoverableAvatar(
    initialImage: ImageBitmap?,
    enabled: Boolean = true,
    awaitCached: (suspend () -> ImageBitmap?)? = null,
    load: suspend () -> ImageBitmap?,
): State<ImageBitmap?> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentLoad by rememberUpdatedState(load)
    val currentAwaitCached by rememberUpdatedState(awaitCached)
    val allowLoad = LocalAvatarLoadsAllowed.current
    return produceState(initialImage, lifecycle, enabled, allowLoad) {
        if (!enabled || value != null) return@produceState
        // Retain completed attempts across STOP/START, but not a cancelled wait.
        var completedRevision: Long? = null
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (value != null) return@repeatOnLifecycle
            val recovery =
                launch {
                    if (!allowLoad) awaitCancellation()
                    AvatarLoadRecovery.revision.first { revision ->
                        if (value == null && completedRevision != revision) {
                            // Adoption may have filled the slot while this load was in flight; never undo it.
                            val loaded = currentLoad()
                            if (value == null) value = loaded
                            // Consume the captured event, not a newer event received during the load.
                            completedRevision = revision
                        }
                        value != null
                    }
                }
            // Re-registered on every START, so a publication made while stopped is read on return.
            val adoption =
                currentAwaitCached?.let { adopt ->
                    launch {
                        val cached = adopt() ?: return@launch
                        if (value == null) value = cached
                        recovery.cancel()
                    }
                }
            recovery.join()
            adoption?.cancel()
        }
    }
}
