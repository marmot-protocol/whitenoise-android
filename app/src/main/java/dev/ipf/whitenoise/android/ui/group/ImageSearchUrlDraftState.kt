package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.media.sanitizeHttpsAvatarUrl

/**
 * Owns the staged URL draft and remembered thumbnail preview pair for one [ImageSearchSheet]
 * session so starting a new search does not clear the selected hit's cached thumbnail and
 * trigger a full-resolution preview fetch.
 */
@Stable
internal class ImageSearchUrlDraftState(
    initialUrl: String,
) {
    val urlDraft = TextFieldState(initialUrl)
    private var selectedThumbnailPair by mutableStateOf<Pair<String, String>?>(null)

    val trimmedUrl: String get() = urlDraft.text.toString().trim()
    val previewUrl: String? get() = sanitizeHttpsAvatarUrl(trimmedUrl)

    /** Selects a search result, retaining its thumbnail for the preview while staging its full URL. */
    fun selectHit(hit: ImageSearchResult) {
        urlDraft.setTextAndPlaceCursorAtEnd(hit.imageUrl)
        selectedThumbnailPair = hit.thumbnailUrl?.let { hit.imageUrl to it }
    }

    /** Returns the thumbnail URL when staged from a hit, otherwise the sanitized URL for previewing. */
    fun previewDisplayUrl(results: List<ImageSearchResult>): String? =
        resolveImageSearchPreviewDisplayUrl(
            sanitizedUrl = previewUrl,
            results = results,
            selectedThumbnailPair = selectedThumbnailPair,
        )
}

/**
 * Resolves the display URL used by [ImageSearchPreview] for [sanitizedUrl].
 *
 * When [sanitizedUrl] matches the previously tapped search hit ([selectedThumbnailPair])
 * or a hit in [results] that carries a compact [ImageSearchResult.thumbnailUrl], the small
 * sheet preview reuses that thumbnail (typically already warm in `AvatarImageLoader` from
 * the result grid) instead of downloading the full-resolution image on every tap or when a
 * subsequent search clears [results]. Submitting the sheet continues to pass the
 * full-resolution [sanitizedUrl] to `onApply`.
 */
internal fun resolveImageSearchPreviewDisplayUrl(
    sanitizedUrl: String?,
    results: List<ImageSearchResult>,
    selectedThumbnailPair: Pair<String, String>? = null,
): String? {
    if (sanitizedUrl == null) return null
    val remembered = selectedThumbnailPair?.takeIf { it.first == sanitizedUrl }?.second
    return remembered ?: results.firstOrNull { it.imageUrl == sanitizedUrl }?.thumbnailUrl ?: sanitizedUrl
}
