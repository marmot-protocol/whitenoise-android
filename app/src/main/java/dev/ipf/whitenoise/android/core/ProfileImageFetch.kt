package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.GroupImageDraftProcessor
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The account that sees the image and the account that chose its URL travel with the request. */
internal typealias ProfileImageFetcher = suspend (String?, String?, String, ULong, Boolean) -> ByteArray?

/** Keep the viewing account captured by the caller, even when a queued warm runs after a switch. */
internal suspend fun fetchProfileBytes(request: ProfileImageRequest): AvatarByteFetchResult =
    AvatarImageLoader.fetchBytes(
        url = request.url,
        maxBytes = request.maxBytes,
        measureAvatar = request.variant == ProfileImageVariant.AVATAR,
        viewer = (request.domain as? MediaTrustDomain.PublicProfiles)?.account,
        owner = request.owner,
        publicUrl = request.usePublicUrl,
        // The loader asked everyone who waits for this picture right before.
        allowRemoteFetch = null,
    )

/** Missing attribution cannot authorize a network request. MDK checks the current block list at dial time. */
internal fun scopedProfileFetcher(download: suspend (String, String, String, ULong) -> ByteArray): ProfileImageFetcher =
    { viewer, owner, url, limit, publicUrl ->
        when {
            // Only explicit non-profile URLs use the same bounded client as the group image editor.
            publicUrl ->
                withContext(Dispatchers.IO) {
                    GroupImageDraftProcessor.fetchRemoteImage(url, limit.toInt()).second
                }
            viewer.isNullOrBlank() || owner.isNullOrBlank() -> null
            else ->
                try {
                    download(viewer, owner, url, limit)
                } catch (_: MarmotKitException.HeldForBlockedAccount) {
                    // An account-specific refusal must never poison the URL-wide failure cache.
                    null
                }
        }
    }
