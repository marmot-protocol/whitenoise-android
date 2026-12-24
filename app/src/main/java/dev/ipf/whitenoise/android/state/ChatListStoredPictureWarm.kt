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
    private var activeLifetime: Long? = null
    private val failedReads = mutableMapOf<String, Int>()

    /**
     * Decodes those of [pictures], keyed by cache key with the top row first, that are not in memory yet, one at a time
     * on [scope]. Naming the same pictures again leaves the running pass alone, unless the cache was cleared since it
     * started, and naming others ends it.
     * A copy that failed [MAX_FAILED_READS] times is not read again until [clear], so repeated list updates cost no
     * endless store reads. Nothing is decoded while [AvatarPreWarmPolicy] defers speculative work.
     */
    fun launch(
        scope: CoroutineScope,
        pictures: Map<String, suspend () -> Boolean>,
    ) {
        // Captured before the launch, so a clear while the pass waits for its first read retires it too.
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        if (job?.isActive == true && pictures.keys == active && lifetime == activeLifetime) return
        job?.cancel()
        active = pictures.keys
        activeLifetime = lifetime
        val missing =
            pictures.filterKeys { key ->
                (failedReads[key] ?: 0) < MAX_FAILED_READS && AvatarImageLoader.cachedImage(key) == null
            }
        keepTopRowsNewest(pictures.keys)
        if (missing.isEmpty()) return
        job =
            scope.launch {
                if (withContext(Dispatchers.IO) { AvatarPreWarmPolicy.allowed() }) {
                    decodeAll(missing, lifetime)
                    keepTopRowsNewest(pictures.keys)
                }
            }
    }

    /**
     * Runs each of [missing] in turn. A read that a network recovery retired says nothing about the copy, so it runs
     * again at once. A cache cleared since [lifetime] ends the pass before its next read, since its pictures may belong
     * to an account that has left; the next launch starts a new one.
     */
    private suspend fun decodeAll(
        missing: Map<String, suspend () -> Boolean>,
        lifetime: Long,
    ) {
        for ((key, decode) in missing) {
            do {
                if (AvatarImageLoader.currentCacheLifetime() != lifetime) return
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
        activeLifetime = null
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
 * #6081: repeats [warmStoredNotificationPictures] for [accountRef]'s current chat list when App Lock opens or the block
 * list loads. A list update skips the step while either is missing, and the next update can be hours away. Names the
 * same rows as a list update, so triggers that fire together share one pass.
 */
internal fun WhiteNoiseAppState.warmStoredPicturesOfCurrentChats(accountRef: String?) {
    val controller = boundChats(accountRef) ?: return
    if (controller.items.isEmpty() || !notificationRemoteAvatarFetchAllowed()) return
    controller.warmStoredNotificationPictures(controller.items.take(CHAT_LIST_AVATAR_WARM_ROWS))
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
