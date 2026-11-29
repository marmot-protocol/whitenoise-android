package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The private pictures [accountRef] chose for the direct-chat peers among the first-frame [items]. A row draws such
 * a picture in place of the peer's public one (#3535), so it is prepared with the public assets. The store is read
 * directly because a cold start prepares these rows before the account list has loaded.
 */
internal fun WhiteNoiseAppState.firstFramePrivateContactPictures(
    items: List<ChatListItem>,
    accountRef: String,
): List<ContactPictureReference> {
    if (isContactRefBeingCleared(accountRef)) return emptyList()
    return items
        .filterNot(GroupProjector::ownsGroupPicture)
        .mapNotNull { item -> item.avatarAccount?.let { contactPictureStore.reference(accountRef, it) } }
        .distinct()
}

/**
 * Decodes the stored files of [pictures] into the shared pixel cache. Only local files are read: a missing one is
 * left to the row, which then falls back to the public picture. The caller bounds the wait.
 */
internal suspend fun decodeFirstFramePrivateContactPictures(
    pictures: List<ContactPictureReference>,
    accountRef: String,
    preparation: FirstFrameAvatarPreparation,
) {
    val misses = pictures.filter { AvatarImageLoader.cachedImage(it.cacheKey) == null }
    if (misses.isEmpty() || !preparation.stillCurrent()) return
    val domain = MediaTrustDomain.local(accountRef)
    if (!preparation.awaitColdWorkers && domain !in IsolatedMediaDecoder.servableNow(listOf(domain))) return
    coroutineScope {
        misses.map { async { PrivateContactAvatarLoader.loadStored(it, accountRef) } }.awaitAll()
    }
}
