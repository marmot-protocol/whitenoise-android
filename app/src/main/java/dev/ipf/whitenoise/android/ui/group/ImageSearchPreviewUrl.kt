package dev.ipf.whitenoise.android.ui.group

import dev.ipf.whitenoise.android.media.ImageSearchResult

/**
 * Resolves the display URL used by [ImageSearchPreview] for [sanitizedUrl].
 *
 * When [sanitizedUrl] matches a search hit in [results] that carries a compact
 * [ImageSearchResult.thumbnailUrl], the small sheet preview reuses that thumbnail
 * (typically already warm in `AvatarImageLoader` from the result grid) instead of
 * downloading the full-resolution image on every candidate tap. Submitting the sheet
 * continues to pass the full-resolution [sanitizedUrl] to `onApply`.
 */
internal fun resolveImageSearchPreviewDisplayUrl(
    sanitizedUrl: String?,
    results: List<ImageSearchResult>,
): String? {
    if (sanitizedUrl == null) return null
    return results.firstOrNull { it.imageUrl == sanitizedUrl }?.thumbnailUrl ?: sanitizedUrl
}
