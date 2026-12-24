package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// A decoded picture can take 1 MB of the shared 16 MB cache, so more would evict the rows on screen or each other.
private const val STORED_PICTURE_WARM_LIMIT = 8

// One failed read can be a busy store or decoder. A copy that keeps failing is left alone.
private const val MAX_FAILED_READS = 3

/** #6081: the running pass that decodes MDK's stored contact pictures for the chats most likely to notify next. */
internal class ChatListStoredPictureWarm {
    /** The running or last pass, or null before the first one. */
    var job: Job? = null
        private set

    private var active: Set<String> = emptySet()
    private val failedReads = mutableMapOf<String, Int>()

    /**
     * Decodes those of [pictures], keyed by cache key with the top row first, that are not in memory yet, one at a time
     * on [scope]. A list update naming the same pictures leaves the running pass alone and one naming others ends it.
     * A copy that failed [MAX_FAILED_READS] times is not read again until [clear], so repeated list updates cost no
     * endless store reads. Nothing is decoded while [AvatarPreWarmPolicy] defers speculative work.
     */
    fun launch(
        scope: CoroutineScope,
        pictures: Map<String, suspend () -> Boolean>,
    ) {
        if (job?.isActive == true && pictures.keys == active) return
        job?.cancel()
        active = pictures.keys
        val missing =
            pictures.filterKeys { key ->
                (failedReads[key] ?: 0) < MAX_FAILED_READS && AvatarImageLoader.cachedImage(key) == null
            }
        keepTopRowsNewest(pictures.keys)
        if (missing.isEmpty()) return
        job =
            scope.launch {
                if (withContext(Dispatchers.IO) { AvatarPreWarmPolicy.allowed() }) {
                    decodeAll(missing)
                    keepTopRowsNewest(pictures.keys)
                }
            }
    }

    /**
     * Runs each of [missing] in turn. A read that a network recovery retired says nothing about the copy, so it runs
     * again at once. A cleared cache ends the pass, since its pictures may belong to an account that has left; the
     * next list update starts a new one.
     */
    private suspend fun decodeAll(missing: Map<String, suspend () -> Boolean>) {
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        for ((key, decode) in missing) {
            do {
                val revision = AvatarLoadRecovery.currentRevision()
                val decoded = decode()
                if (AvatarImageLoader.currentCacheLifetime() != lifetime) return
                val retired = !decoded && AvatarLoadRecovery.currentRevision() != revision
                if (!decoded && !retired) failedReads.merge(key, 1, Int::plus)
            } while (retired)
        }
    }

    /** Refreshes recency from the last of [keys] to the first, so the shared cache evicts the top row last. */
    private fun keepTopRowsNewest(keys: Set<String>) = keys.reversed().forEach(AvatarImageLoader::cachedImage)

    /** Stops the running pass and forgets which copies could not be read. */
    fun clear() {
        job?.cancel()
        job = null
        active = emptySet()
        failedReads.clear()
    }
}

/**
 * #6081: decodes MDK's stored pictures for the first [STORED_PICTURE_WARM_LIMIT] direct chats in [items] that have
 * one, so the first card of their next notification already shows it. Startup restores or decodes the first rows'
 * pictures under the same cache key, but skips what it cannot finish within its budget, and the shared cache can evict
 * the rest while the rows keep drawing row-sized copies that notifications cannot use. Covers only this controller's
 * account, once its list is published. Reads local copies only and never contacts a picture host.
 */
internal fun ChatsController.warmStoredNotificationPictures(items: List<ChatListItem>) {
    val account = accountRef ?: return
    val pictures =
        items
            .asSequence()
            .mapNotNull { storedPictureDecode(it, account) }
            .take(STORED_PICTURE_WARM_LIMIT)
            .toMap()
    photoThumbnailWarm.storedPictures.launch(recomputeScope, pictures)
}

/**
 * The cache key of [item]'s stored contact picture and the local read that decodes it, reporting whether it did. Null
 * for a group, a row without a stored picture and a blocked or unresolved peer.
 */
private fun ChatsController.storedPictureDecode(
    item: ChatListItem,
    account: String,
): Pair<String, suspend () -> Boolean>? {
    val asset = item.selectedAvatarAsset
    val key = asset?.cacheKey(account)
    val peer = item.storedPicturePeer()
    val blocked = peer == null || appState.runtimeMirrors.blocks.isBlockedOrUnresolved(account, peer)
    if (key == null || blocked) return null
    return key to {
        appState.durableAvatar(
            asset = asset,
            accountRef = account,
            acquireMissing = false,
            domain = chatListAvatarDomain(item, account),
            displayKey = item.displayAvatarKey(account, asset),
        ) != null
    }
}
