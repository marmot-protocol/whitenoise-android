package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.DisplayAvatarGeneration
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Matches the chat list's first-frame avatar seed window, so every seeded row can find decoded pixels. */
internal const val FIRST_FRAME_DURABLE_AVATAR_ROWS = 24

// Matches MarmotKit's per-call local read limit.
private const val DURABLE_AVATAR_BATCH_ITEMS = 16

/**
 * The longest a restored or switched-to chat list waits for local avatar decodes. MDK already holds the
 * bytes, so this is normally a few milliseconds; a slower decode keeps the ordinary lazy placeholder path.
 */
internal const val FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS = 250L

/**
 * The renderable stored avatars of the rows the restored chat list draws first. The rows are projected and
 * ordered exactly as the first frame orders them: [chatListItemFromProjection] and [sortChatListItems] with
 * the same [draftedAtSeconds] lookup `ChatsController` uses (pinned block in manual pin position, pending
 * confirmation, draft-aware recency, arrival order, title). Archived rows are not on the first frame and are
 * skipped. Each asset is the one the row itself adopts, so a picture the row would not draw is not decoded.
 */
internal fun firstFrameDurableAvatarAssets(
    rows: List<PresentedChatRowFfi>,
    draftedAtSeconds: (groupIdHex: String) -> ULong? = { null },
): List<AvatarAssetFfi> {
    val items = firstFrameChatListItems(rows, draftedAtSeconds)
    return durableAvatarSelectionsOf(items, accountRef = null).map { it.asset }
}

internal data class FirstFrameAvatarSelection(
    val asset: AvatarAssetFfi,
    val domain: MediaTrustDomain,
    val displayKey: DisplayAvatarKey?,
)

/** The rows the restored chat list draws first, in first-frame order; archived rows are not on it. */
internal fun firstFrameChatListItems(
    rows: List<PresentedChatRowFfi>,
    draftedAtSeconds: (groupIdHex: String) -> ULong? = { null },
): List<ChatListItem> =
    sortChatListItems(
        rows.map { chatListItemFromProjection(it.row, it.presentation, it.avatarAsset) },
    ) { item -> draftedAtSeconds(item.group.groupIdHex) }
        .asSequence()
        .filterNot { it.group.archived }
        .take(FIRST_FRAME_DURABLE_AVATAR_ROWS)
        .toList()

/** Each renderable asset of [items] with its worker domain and display key, from the selecting row. */
internal fun durableAvatarSelectionsOf(
    items: List<ChatListItem>,
    accountRef: String?,
): List<FirstFrameAvatarSelection> =
    items
        .asSequence()
        .mapNotNull { item ->
            item.selectedAvatarAsset
                ?.takeIf(AvatarAssetFfi::isRenderable)
                ?.let { asset ->
                    FirstFrameAvatarSelection(
                        asset,
                        chatListAvatarDomain(item, accountRef),
                        item.displayAvatarKey(accountRef, asset),
                    )
                }
        }.distinctBy { (asset, _) -> asset.reference to asset.contentRevision }
        .toList()

/**
 * Decoded pixels for one stored avatar, carried by the one-shot account-switch handoff. The [key] is the
 * account-scoped `marmot-avatar:` key, so the pixels can only ever render for their own account.
 */
internal class FirstFrameDurableAvatar(
    val key: String,
    val image: ImageBitmap,
    val animatedSource: ByteArray?,
    val animationClassification: Boolean? = null,
    val publishIfCurrent: (() -> Unit) -> Unit = { it() },
)

internal class FirstFrameAvatarPreparation(
    val awaitColdWorkers: Boolean = true,
    val decode: Boolean = true,
    val stillCurrent: () -> Boolean = { true },
)

/**
 * Decodes MDK's stored avatar bytes for the first visible rows before their snapshot is published (#2149).
 * Without it, the first chat-list frame drew generated initials until the asynchronous byte read finished.
 * The authenticated display cache is tried before decoding. The pixels are returned so
 * [installFirstFrameDurableAvatars] can restore them after an interactive account switch evicts the memory cache.
 * No acquisition is started. The wait is bounded by
 * [FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS]; avatars not decoded by then keep the ordinary lazy path.
 *
 * Startup can set [FirstFrameAvatarPreparation.decode] false when its speculative read already spent the decode budget.
 * With [FirstFrameAvatarPreparation.awaitColdWorkers] disabled, only cached avatars or ready workers are awaited.
 * Switching accounts resets decoder workers. Starting a fresh isolated worker can exceed the budget (#3496).
 */
internal suspend fun WhiteNoiseAppState.prewarmFirstFrameDurableAvatars(
    accountRef: String,
    rows: List<PresentedChatRowFfi>,
    preparation: FirstFrameAvatarPreparation = FirstFrameAvatarPreparation(),
    onPrepared: ((renderableAssets: Int, decodedAssets: Int) -> Unit)? = null,
): List<FirstFrameDurableAvatar> {
    val items =
        firstFrameChatListItems(rows) { groupIdHex -> draftStore.draftedAtSecondsFor(accountRef, groupIdHex) }
    val selections = durableAvatarSelectionsOf(items, accountRef)
    val privatePictures = firstFramePrivateContactPictures(items, accountRef)
    val diskGeneration = displayAvatars.generation(accountRef)
    val publishIfCurrent: (() -> Unit) -> Unit = { displayAvatars.publishIfCurrent(diskGeneration, it) }
    if (preparation.decode) {
        prepareFirstFrameAvatarPixels(accountRef, selections, privatePictures, diskGeneration, preparation)
    }
    val keys = selections.mapNotNull { it.asset.cacheKey(accountRef) } + privatePictures.map { it.cacheKey }
    val decoded =
        keys.mapNotNull { key ->
            AvatarImageLoader.cachedImage(key)?.let { image ->
                FirstFrameDurableAvatar(
                    key,
                    image,
                    AvatarImageLoader.peekAnimatedSource(key),
                    AvatarImageLoader.cachedAnimationClassification(key),
                    publishIfCurrent,
                )
            }
        }
    onPrepared?.invoke(selections.size + privatePictures.size, decoded.size)
    return decoded
}

private suspend fun WhiteNoiseAppState.prepareFirstFrameAvatarPixels(
    accountRef: String,
    selections: List<FirstFrameAvatarSelection>,
    privatePictures: List<ContactPictureReference>,
    diskGeneration: DisplayAvatarGeneration,
    preparation: FirstFrameAvatarPreparation,
) {
    val displayKeys = selections.mapNotNull(FirstFrameAvatarSelection::displayKey)
    val restored = mutableSetOf<DisplayAvatarKey>()
    var rebuildPack = false
    var packHit = false
    val budgetMillis = accountSwitchHandoff.firstList.avatarBudgetMillis
    withTimeoutOrNull(budgetMillis) {
        coroutineScope {
            // A private override replaces the public picture on its row, so it shares the same budget.
            val privateDecodes =
                launch { decodeFirstFramePrivateContactPictures(privatePictures, accountRef, preparation) }
            restoreStartupDisplayAvatars(displayKeys, diskGeneration, preparation.stillCurrent) { key, fromPoint ->
                restored.add(key)
                rebuildPack = rebuildPack || fromPoint
                packHit = packHit || !fromPoint
            }
            if (!preparation.stillCurrent()) {
                privateDecodes.cancel()
                return@coroutineScope
            }
            val workers = selections.map { it.asset to it.domain }
            decodeDurableAvatarsWithinBudget(
                if (preparation.awaitColdWorkers) workers else selectionsServableNow(workers, accountRef),
                accountRef,
                budgetMillis,
            )
            if (!preparation.stillCurrent()) privateDecodes.cancel()
        }
    }
    if (BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS && packHit) {
        Log.i("WNStartupAvatars", "group pixels restored from startup pack")
    }
    if (preparation.stillCurrent()) {
        refreshStartupDisplayAvatars(accountRef, selections, restored, diskGeneration, rebuildPack)
    }
}

/**
 * Decodes MDK's stored bytes for [selections] into the in-memory pixel cache, waiting at most [budgetMillis]. No
 * acquisition is started; a decode still queued when the budget ends is skipped unless a mounted row asks for it
 * again.
 */
private suspend fun WhiteNoiseAppState.decodeDurableAvatarsWithinBudget(
    selections: List<Pair<AvatarAssetFfi, MediaTrustDomain>>,
    accountRef: String,
    budgetMillis: Long = FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS,
) {
    if (selections.isEmpty()) return
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val misses =
        selections.mapNotNull { (asset, domain) ->
            val key = asset.cacheKey(accountRef) ?: return@mapNotNull null
            if (AvatarImageLoader.cachedImage(key) == null) Triple(key, asset, domain) else null
        }
    withTimeoutOrNull(budgetMillis) {
        coroutineScope {
            misses
                .chunked(DURABLE_AVATAR_BATCH_ITEMS)
                .flatMap { batch ->
                    val refs = batch.mapNotNull { (_, asset, _) -> asset.reference }.distinct()
                    val readLock = Mutex()
                    var loaded: Map<String, AvatarBytesFfi>? = null
                    batch.map { (key, asset, domain) ->
                        async {
                            AvatarImageLoader.loadStored(key, lifetime, domain, abandonable = true) {
                                // Read inside the existing decode lane so an abandoned batch does no IO.
                                val payloads =
                                    readLock.withLock {
                                        loaded ?: readDurableAvatarBatch(accountRef, refs).also { loaded = it }
                                    }
                                payloads[asset.reference]?.takeIf { it.matchesAvatarAsset(asset) }?.bytes
                            }
                        }
                    }
                }.awaitAll()
        }
    }
}

/**
 * The stored avatars a chat-list frame newly selects for rows the list already shows, with their worker domains:
 * a changed picture, or one MDK has just stored. [shown] maps every shown row's key to the asset it currently has,
 * or null when it has none. Only renderable assets whose pixels are not decoded yet are returned, at most one
 * first-frame window of them; a row entering the list keeps the ordinary lazy path.
 */
internal fun changedDurableAvatarSelections(
    rows: List<PresentedChatRowFfi>,
    accountRef: String,
    shown: Map<String, AvatarAssetFfi?>,
): List<Pair<AvatarAssetFfi, MediaTrustDomain>> =
    rows
        .asSequence()
        .filter { it.row.groupIdHex.lowercase() in shown }
        .map { chatListItemFromProjection(it.row, it.presentation, it.avatarAsset) }
        .mapNotNull { item ->
            val asset = item.selectedAvatarAsset?.takeIf(AvatarAssetFfi::isRenderable) ?: return@mapNotNull null
            val key = asset.cacheKey(accountRef) ?: return@mapNotNull null
            val previous = shown[item.group.groupIdHex.lowercase()]?.takeIf(AvatarAssetFfi::isRenderable)
            val unchanged = previous?.cacheKey(accountRef) == key
            if (unchanged || AvatarImageLoader.cachedImage(key) != null) {
                null
            } else {
                asset to chatListAvatarDomain(item, accountRef)
            }
        }.distinctBy { (asset, _) -> asset.reference to asset.contentRevision }
        .take(FIRST_FRAME_DURABLE_AVATAR_ROWS)
        .toList()

/**
 * Decodes the pictures a chat-list frame changes on rows the list already shows before that frame publishes, so a
 * row whose picture changed draws the new one on its first frame instead of generated initials while MDK's stored
 * bytes decode. Bounded by [budgetMillis], the first-frame budget in production; a slower decode keeps the lazy
 * path.
 */
internal suspend fun WhiteNoiseAppState.prepareChangedChatListAvatars(
    accountRef: String,
    rows: List<PresentedChatRowFfi>,
    shown: Map<String, AvatarAssetFfi?>,
    budgetMillis: Long = FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS,
) {
    decodeDurableAvatarsWithinBudget(changedDurableAvatarSelections(rows, accountRef, shown), accountRef, budgetMillis)
}

/** The [selections] that need no new decoder worker: pixels already cached, or a domain a worker serves now. */
private fun selectionsServableNow(
    selections: List<Pair<AvatarAssetFfi, MediaTrustDomain>>,
    accountRef: String,
): List<Pair<AvatarAssetFfi, MediaTrustDomain>> {
    val ready = IsolatedMediaDecoder.servableNow(selections.map { it.second })
    return selections.filter { (asset, domain) ->
        domain in ready || asset.cacheKey(accountRef)?.let(AvatarImageLoader::cachedImage) != null
    }
}

/**
 * Republishes the handed-off pixels right where the snapshot is staged. An interactive switch clears every
 * stored avatar between the decode and the staging, so without this the switched-to account's first frame
 * would fall back to initials. On a cold start nothing was cleared and every entry is already present.
 */
internal fun AccountSwitchLocalSnapshot.installFirstFrameDurableAvatars() {
    firstFrameAvatars.forEach {
        it.publishIfCurrent {
            AvatarImageLoader.restoreStoredAvatar(it.key, it.image, it.animatedSource, it.animationClassification)
        }
    }
}

/** Reads a bounded list of stored references in one native call. The consumer checks each selection's revision. */
internal suspend fun WhiteNoiseAppState.readDurableAvatarBatch(
    account: String,
    references: List<String>,
): Map<String, AvatarBytesFfi> =
    runCatchingCancellable {
        marmotIo { readAvatarAssets(account, references, DURABLE_AVATAR_MAX_BYTES) }
    }.getOrNull().orEmpty().associateBy { it.reference }
