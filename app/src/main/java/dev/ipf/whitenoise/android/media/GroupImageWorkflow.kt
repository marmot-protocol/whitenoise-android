package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import dev.ipf.marmotkit.InitialGroupImageFfi
import dev.ipf.whitenoise.android.core.DiagnosticErrorMetadata
import dev.ipf.whitenoise.android.core.SafeHttpsGet
import dev.ipf.whitenoise.android.core.SafeHttpsGetDependencies
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.MediaQuality
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val REMOTE_PROFILE_IMAGE_MAX_BYTES = 2 * 1024 * 1024

internal data class ImageUploadDraft(
    val plaintext: ByteArray,
    val mediaType: String,
    val sourceUrl: String?,
    val dim: String?,
    val thumbhash: String?,
) {
    fun initialGroupImage(): InitialGroupImageFfi =
        InitialGroupImageFfi(
            plaintext = plaintext,
            mediaType = mediaType,
            // A URL avatar takes precedence over the encrypted image in MDK.
            // Keep the web origin as local draft context only; publishing it
            // here would accidentally select the legacy URL component.
            sourceUrl = null,
            dim = dim,
            thumbhash = thumbhash,
        )

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is ImageUploadDraft &&
                    plaintext.contentEquals(other.plaintext) &&
                    mediaType == other.mediaType &&
                    sourceUrl == other.sourceUrl &&
                    dim == other.dim &&
                    thumbhash == other.thumbhash
            )

    override fun hashCode(): Int {
        var result = plaintext.contentHashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + (sourceUrl?.hashCode() ?: 0)
        result = 31 * result + (dim?.hashCode() ?: 0)
        result = 31 * result + (thumbhash?.hashCode() ?: 0)
        return result
    }
}

internal const val REMOVE_GROUP_IMAGE_MUTATION_KEY = "remove"
private const val UPLOAD_GROUP_IMAGE_MUTATION_KEY_PREFIX = "upload:"
private const val MUTATION_KEY_FIELD_SEPARATOR: Byte = 0
private const val HEX_CHARACTERS_PER_BYTE = 2
private const val UNSIGNED_BYTE_MASK = 0xff

/**
 * Stable identity for retrying the two-commit legacy-avatar migration. The
 * digest lets the controller distinguish a retry of the same prepared image
 * from a newly selected replacement without retaining another copy of the
 * image bytes.
 */
internal fun ImageUploadDraft.mutationKey(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(mediaType.toByteArray(Charsets.UTF_8))
    digest.update(MUTATION_KEY_FIELD_SEPARATOR)
    val hash = digest.digest(plaintext)
    return buildString(UPLOAD_GROUP_IMAGE_MUTATION_KEY_PREFIX.length + hash.size * HEX_CHARACTERS_PER_BYTE) {
        append(UPLOAD_GROUP_IMAGE_MUTATION_KEY_PREFIX)
        hash.forEach { byte -> append("%02x".format(byte.toInt() and UNSIGNED_BYTE_MASK)) }
    }
}

internal fun shouldCommitPrimaryGroupImageMutation(
    requestedMutationKey: String,
    pendingLegacyClearMutationKey: String?,
    hasProjectedEncryptedImage: Boolean,
): Boolean {
    if (pendingLegacyClearMutationKey == requestedMutationKey) return false
    return requestedMutationKey != REMOVE_GROUP_IMAGE_MUTATION_KEY ||
        hasProjectedEncryptedImage ||
        pendingLegacyClearMutationKey != null
}

internal enum class GroupImageMutationFailure {
    Primary,
    UploadCleanup,
    RemovalCleanup,
}

internal fun classifyGroupImageMutationFailure(
    requestedMutationKey: String,
    pendingLegacyClearMutationKey: String?,
    attemptedLegacyClear: Boolean,
): GroupImageMutationFailure {
    if (!attemptedLegacyClear || pendingLegacyClearMutationKey != requestedMutationKey) {
        return GroupImageMutationFailure.Primary
    }
    return if (requestedMutationKey == REMOVE_GROUP_IMAGE_MUTATION_KEY) {
        GroupImageMutationFailure.RemovalCleanup
    } else {
        GroupImageMutationFailure.UploadCleanup
    }
}

internal sealed class ImageUploadPreparationException : Exception() {
    data object InvalidUrl : ImageUploadPreparationException()

    data object DownloadFailed : ImageUploadPreparationException()

    data object UnsupportedImage : ImageUploadPreparationException()

    data object UnsupportedSvg : ImageUploadPreparationException(), DiagnosticErrorMetadata {
        override val diagnosticErrorCode = "UNSUPPORTED_SVG"
        override val diagnosticTechnicalDetail = "format=SVG reason=UNSAFE_OR_UNSUPPORTED"
    }

    data object PreparedImageTooLarge : ImageUploadPreparationException()
}

/**
 * Prepares bounded, metadata-stripped image drafts for MDK upload APIs. Group selections can retain
 * sanitized GIF animation; ordinary static and public profile-image preparation produces JPEG bytes.
 */
internal object GroupImageDraftProcessor {
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val ACCEPT_HEADER = "image/avif,image/webp,image/apng,image/png,image/jpeg,image/gif,*/*;q=0.8"

    /** Group picks retain sanitized GIF frames; other identity surfaces keep their own policy. */
    suspend fun fromGroupRemoteUrl(rawUrl: String): ImageUploadDraft =
        withContext(Dispatchers.IO) {
            val (url, source) = fetchRemoteImage(rawUrl)
            fromGroupBytes(source, url)
        }

    /** Preserves sanitized GIF frames for group picks; static images use the right-sized avatar ceiling. */
    internal fun fromGroupBytes(
        source: ByteArray,
        sourceUrl: String?,
    ): ImageUploadDraft =
        if (isGif(source)) {
            validateGroupGif(ProfilePictureDraftProcessor.animatedGifDraft(source, sourceUrl))
        } else {
            fromBytes(
                source = source,
                sourceUrl = sourceUrl,
                maxEdgePx = IdentityAvatarSizing.AVATAR_MAX_EDGE_PX,
                jpegQuality = IdentityAvatarSizing.AVATAR_JPEG_QUALITY,
            )
        }

    /** Rejects sanitized GIF drafts outside the shared animation-source bounds before upload is admitted. */
    private fun validateGroupGif(draft: ImageUploadDraft): ImageUploadDraft {
        if (admitAnimationSource(draft.plaintext) !is AnimationSourceAdmission.Admitted) {
            throw ImageUploadPreparationException.UnsupportedImage
        }
        return draft
    }

    /** Fetches [rawUrl] and prepares it within the right-sized avatar ceiling. */
    suspend fun fromAvatarRemoteUrl(rawUrl: String): ImageUploadDraft =
        fromRemoteUrl(
            rawUrl = rawUrl,
            maxEdgePx = IdentityAvatarSizing.AVATAR_MAX_EDGE_PX,
            jpegQuality = IdentityAvatarSizing.AVATAR_JPEG_QUALITY,
        )

    /** Reads [uri] and prepares it within the right-sized avatar ceiling. */
    suspend fun fromAvatarContentUri(
        contentResolver: ContentResolver,
        uri: Uri,
    ): ImageUploadDraft =
        fromContentUri(
            contentResolver = contentResolver,
            uri = uri,
            maxEdgePx = IdentityAvatarSizing.AVATAR_MAX_EDGE_PX,
            jpegQuality = IdentityAvatarSizing.AVATAR_JPEG_QUALITY,
        )

    /** Fetches [rawUrl] within the bounded, SSRF-hardened policy and prepares it as a JPEG draft. */
    suspend fun fromRemoteUrl(
        rawUrl: String,
        maxEdgePx: Int = IdentityAvatarSizing.BANNER_MAX_EDGE_PX,
        jpegQuality: Int = IdentityAvatarSizing.BANNER_JPEG_QUALITY,
    ): ImageUploadDraft =
        withContext(Dispatchers.IO) {
            val (url, source) = fetchRemoteImage(rawUrl)
            fromBytes(source, url, maxEdgePx = maxEdgePx, jpegQuality = jpegQuality)
        }

    /**
     * Fetch a sanitized HTTPS image off the main thread. Drafts use [REMOTE_PROFILE_IMAGE_MAX_BYTES].
     * An explicit viewer supplies its own [limit], enforced while reading the response body.
     */
    internal fun fetchRemoteImage(
        rawUrl: String,
        limit: Int = REMOTE_PROFILE_IMAGE_MAX_BYTES,
        dependencies: SafeHttpsGetDependencies = SafeHttpsGet.defaultDependencies,
    ): Pair<String, ByteArray> {
        val url = sanitizeHttpsAvatarUrl(rawUrl) ?: throw ImageUploadPreparationException.InvalidUrl
        val source =
            SafeHttpsGet.get(
                url = url,
                maxBodyBytes = limit,
                connectTimeoutMillis = CONNECT_TIMEOUT_MS,
                readTimeoutMillis = READ_TIMEOUT_MS,
                requestHeaders =
                    mapOf(
                        "Accept" to ACCEPT_HEADER,
                        "Cache-Control" to "no-store",
                    ),
                dependencies = dependencies,
            ) ?: throw ImageUploadPreparationException.DownloadFailed
        return url to source
    }

    suspend fun fromContentUri(
        contentResolver: ContentResolver,
        uri: Uri,
        maxEdgePx: Int = IdentityAvatarSizing.BANNER_MAX_EDGE_PX,
        jpegQuality: Int = IdentityAvatarSizing.BANNER_JPEG_QUALITY,
    ): ImageUploadDraft =
        withContext(Dispatchers.IO) {
            val prepared =
                MediaPipeline.readDownscaledJpeg(contentResolver, uri, maxEdgePx = maxEdgePx, quality = jpegQuality)
                    ?: throw ImageUploadPreparationException.UnsupportedImage
            if (prepared.bytes.size > REMOTE_PROFILE_IMAGE_MAX_BYTES) {
                throw ImageUploadPreparationException.PreparedImageTooLarge
            }
            ImageUploadDraft(
                plaintext = prepared.bytes,
                mediaType = MediaPipeline.RECOMPRESSED_MIME,
                sourceUrl = null,
                dim = "${prepared.width}x${prepared.height}",
                thumbhash = prepared.thumbhash,
            )
        }

    /** Group-only SVG support; other identity surfaces keep their stream-based raster decoder. */
    suspend fun fromGroupContentUri(
        contentResolver: ContentResolver,
        uri: Uri,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): ImageUploadDraft =
        withContext(ioDispatcher) {
            if (ProfilePictureDraftProcessor.isGifSource(contentResolver, uri)) {
                validateGroupGif(ProfilePictureDraftProcessor.fromContentUri(contentResolver, uri))
            } else if (isGroupSvgDocument(contentResolver, uri)) {
                fromBytes(
                    source = readGroupIdentityImageSource(contentResolver, uri),
                    sourceUrl = null,
                    maxEdgePx = IdentityAvatarSizing.AVATAR_MAX_EDGE_PX,
                    jpegQuality = IdentityAvatarSizing.AVATAR_JPEG_QUALITY,
                )
            } else {
                fromContentUri(
                    contentResolver = contentResolver,
                    uri = uri,
                    maxEdgePx = IdentityAvatarSizing.AVATAR_MAX_EDGE_PX,
                    jpegQuality = IdentityAvatarSizing.AVATAR_JPEG_QUALITY,
                )
            }
        }

    internal fun fromBytes(
        source: ByteArray,
        sourceUrl: String?,
        maxEdgePx: Int = IdentityAvatarSizing.BANNER_MAX_EDGE_PX,
        jpegQuality: Int = IdentityAvatarSizing.BANNER_JPEG_QUALITY,
    ): ImageUploadDraft {
        val prepared =
            MediaPipeline.readDownscaledJpeg(source, maxEdgePx = maxEdgePx, quality = jpegQuality)
                ?: throw ImageUploadPreparationException.UnsupportedImage
        if (prepared.bytes.size > REMOTE_PROFILE_IMAGE_MAX_BYTES) {
            throw ImageUploadPreparationException.PreparedImageTooLarge
        }
        return ImageUploadDraft(
            plaintext = prepared.bytes,
            mediaType = MediaPipeline.RECOMPRESSED_MIME,
            sourceUrl = sourceUrl,
            dim = "${prepared.width}x${prepared.height}",
            thumbhash = prepared.thumbhash,
        )
    }
}

/** Local pixel transformation only: bounded, oriented square PNG with no original metadata or upload step. */
internal suspend fun preparePrivateContactPicture(
    source: ByteArray,
    crop: IdentityImageCrop,
): ByteArray {
    require(source.size in 1..IDENTITY_IMAGE_SOURCE_MAX_BYTES)
    val rendered = renderIdentityImageDraft(source, crop, MediaQuality.Low)
    return withContext(Dispatchers.Default) {
        val decoded = checkNotNull(MediaPipeline.decodeSampledBitmap(rendered.plaintext, PRIVATE_CONTACT_PICTURE_EDGE))
        try {
            val edge = minOf(decoded.width, decoded.height, PRIVATE_CONTACT_PICTURE_EDGE)
            val bounded = Bitmap.createScaledBitmap(decoded, edge, edge, true)
            try {
                val output = ByteArrayOutputStream()
                check(bounded.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, output))
                output.toByteArray().also { require(it.size <= ContactPictureStore.MAX_BYTES) }
            } finally {
                if (bounded !== decoded) bounded.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}

internal const val PRIVATE_CONTACT_PICTURE_EDGE = 512

private const val PNG_QUALITY = 100

private const val PENDING_REVOCATIONS = "pending_share_revocations"
private val shareGrantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** Revokes a staged file's grant, keeping its URI for a retry if Android rejects the revocation. */
internal fun revokeSharedPlaintextGrant(
    context: Context,
    file: File,
    area: String,
    onFailure: (String, Throwable) -> Unit,
) {
    val uri =
        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }
            .onFailure { onFailure(area, it) }
            .getOrNull() ?: return
    runCatching { context.revokeUriPermission(uri, shareGrantFlags) }.onFailure { failure ->
        val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
        val pending = preferences.getStringSet(PENDING_REVOCATIONS, emptySet()).orEmpty() + uri.toString()
        if (!preferences.edit().putStringSet(PENDING_REVOCATIONS, pending).commit()) {
            onFailure(WIPE_PREFERENCES, IOException("could not persist share grant revocation"))
        }
        onFailure(area, failure)
    }
}

/** Retries grants even if their backing files were already removed. Caller holds the shared plaintext mutex. */
internal fun retrySharedPlaintextGrantRevocations(
    context: Context,
    onFailure: (String, Throwable) -> Unit,
) {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    val pending = preferences.getStringSet(PENDING_REVOCATIONS, emptySet()).orEmpty()
    val remaining =
        pending.filterTo(mutableSetOf()) { path ->
            runCatching { context.revokeUriPermission(Uri.parse(path), shareGrantFlags) }
                .onFailure { onFailure(WIPE_PREFERENCES, it) }
                .isFailure
        }
    if (remaining != pending && !preferences.edit().putStringSet(PENDING_REVOCATIONS, remaining).commit()) {
        onFailure(WIPE_PREFERENCES, IOException("could not record share grant revocations"))
    }
}
