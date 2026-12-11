package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.media.editor.PhotoEditorOutputCeiling

/**
 * Right-sized upload ceilings for identity pictures.
 *
 * Clients decode avatars at <=512px, so uploading 640px @ JPEG q85 keeps avatars sharp on high-DPI
 * screens while cutting upload and peer-download bytes by ~5x-20x compared to 1536px-2048px uploads.
 * Profile banners keep a wider 1536px ceiling to match full-width banner presentation.
 */
internal object IdentityAvatarSizing {
    const val AVATAR_MAX_EDGE_PX = 640
    const val AVATAR_JPEG_QUALITY = MediaPipeline.RECOMPRESSED_QUALITY
    const val BANNER_MAX_EDGE_PX = 1536
    const val BANNER_JPEG_QUALITY = MediaPipeline.RECOMPRESSED_QUALITY

    val AvatarOutputCeiling =
        PhotoEditorOutputCeiling(
            maxEdgePx = AVATAR_MAX_EDGE_PX,
            jpegQuality = AVATAR_JPEG_QUALITY,
        )
}
