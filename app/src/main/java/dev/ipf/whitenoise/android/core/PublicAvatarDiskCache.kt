package dev.ipf.whitenoise.android.core

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Bounded, SHA-256-keyed disk cache for decoded public-URL profile avatars and banners.
 *
 * Eliminates full re-downloads of public kind-0 profile pictures and banners across cold starts
 * and memory trims. Stored derivatives are compact WebP images (or bounded animated GIF bytes)
 * and always pass back through [AvatarImageLoader]'s isolated decoder before pixels enter memory.
 */
internal object PublicAvatarDiskCache {
    private const val MAX_CACHE_BYTES = 24L * 1024 * 1024
    private const val ENTRY_TTL_MILLIS = 7L * 24L * 60L * 60L * 1_000L
    private const val FILE_EXTENSION = ".bin"

    @Volatile private var appContext: Context? = null

    @Volatile private var overrideDir: File? = null
    private val ioLock = Any()
    private var generation = 0L

    /** Lazily remembers the application context without touching disk on the main thread. */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    internal fun attachDirectoryForTests(directory: File?) {
        overrideDir = directory
    }

    private fun cacheDir(): File? = overrideDir ?: appContext?.let { File(it.cacheDir, MediaCacheDirs.PUBLIC_AVATARS) }

    internal suspend fun fetchOrLoadCached(
        request: ProfileImageRequest,
        fetchBytes: suspend (String, Int, Boolean) -> AvatarByteFetchResult,
        decode: (ByteArray, ProfileImageVariant, Int, MediaTrustDomain) -> Bitmap?,
    ): AvatarImageFetchResult {
        val expectedGeneration = synchronized(ioLock) { generation }
        val cacheKey = entryName(request)
        readCached(cacheKey, request.maxBytes)?.let { cachedBytes ->
            decode(cachedBytes, request.variant, request.maxDimension, request.domain)?.let { bitmap ->
                val animatedSource =
                    profileAvatarAnimationSource(cachedBytes).takeIf { request.variant == ProfileImageVariant.AVATAR }
                return AvatarImageFetchResult.Success(bitmap.asImageBitmap(), animatedSource)
            }
            deleteEntry(cacheKey)
        }
        val isAvatar = request.variant == ProfileImageVariant.AVATAR
        return when (val result = fetchBytes(request.url, request.maxBytes, isAvatar)) {
            is AvatarByteFetchResult.Success ->
                decodeAndPersist(request, cacheKey, expectedGeneration, result.bytes, decode)
            AvatarByteFetchResult.Failed -> AvatarImageFetchResult.Failed
            AvatarByteFetchResult.Unavailable -> AvatarImageFetchResult.Unavailable
        }
    }

    private fun decodeAndPersist(
        request: ProfileImageRequest,
        cacheKey: String,
        expectedGeneration: Long,
        fetchedBytes: ByteArray,
        decode: (ByteArray, ProfileImageVariant, Int, MediaTrustDomain) -> Bitmap?,
    ): AvatarImageFetchResult {
        val bitmap =
            decode(fetchedBytes, request.variant, request.maxDimension, request.domain)
                ?: return AvatarImageFetchResult.Failed
        val animatedSource =
            profileAvatarAnimationSource(fetchedBytes).takeIf { request.variant == ProfileImageVariant.AVATAR }
        val toPersist = animatedSource ?: encodeCompactDerivative(bitmap)
        if (toPersist != null && toPersist.size <= request.maxBytes) {
            writeEntry(cacheKey, toPersist, expectedGeneration)
        }
        return AvatarImageFetchResult.Success(bitmap.asImageBitmap(), animatedSource)
    }

    private fun readCached(
        name: String,
        maxBytes: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): ByteArray? {
        val root = cacheDir() ?: return null
        val file = File(root, name)
        return synchronized(ioLock) {
            if (!file.isFile) {
                null
            } else if (nowMillis - file.lastModified() > ENTRY_TTL_MILLIS || file.length() !in 1L..maxBytes.toLong()) {
                file.delete()
                null
            } else {
                runCatching {
                    file.setLastModified(nowMillis)
                    file.readBytes()
                }.getOrNull()
            }
        }
    }

    private fun writeEntry(
        name: String,
        bytes: ByteArray,
        expectedGeneration: Long,
    ) {
        val root = cacheDir() ?: return
        synchronized(ioLock) {
            if (generation != expectedGeneration || (!root.isDirectory && !root.mkdirs())) return
            val target = File(root, name)
            val temp = File(root, "$name.tmp")
            val wrote =
                runCatching {
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(target)) {
                        target.writeBytes(bytes)
                        temp.delete()
                    }
                    true
                }.getOrDefault(false)
            if (!wrote) temp.delete()
            trimAvatarCacheLocked(root, MAX_CACHE_BYTES, FILE_EXTENSION)
        }
    }

    private fun deleteEntry(name: String) {
        val root = cacheDir() ?: return
        synchronized(ioLock) { File(root, name).delete() }
    }

    internal fun residentBytes(): Long {
        val root = cacheDir() ?: return 0L
        return synchronized(ioLock) {
            root.listFiles()?.filter(File::isFile)?.sumOf(File::length) ?: 0L
        }
    }

    internal fun clear() {
        synchronized(ioLock) {
            generation++
            cacheDir()?.let { root -> runCatching { root.deleteRecursively() } }
        }
    }
}

private const val AVATAR_DERIVATIVE_QUALITY = 85

private fun encodeCompactDerivative(bitmap: Bitmap): ByteArray? =
    runCatching {
        ByteArrayOutputStream().use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, AVATAR_DERIVATIVE_QUALITY, out)) {
                out.toByteArray()
            } else {
                null
            }
        }
    }.getOrNull()

private fun trimAvatarCacheLocked(
    root: File,
    maxBytes: Long,
    fileExtension: String,
) {
    val files = root.listFiles()?.filter { it.isFile && it.name.endsWith(fileExtension) }.orEmpty()
    var total = files.sumOf(File::length)
    if (total <= maxBytes) return
    files.sortedBy(File::lastModified).forEach { file ->
        if (total > maxBytes) {
            val len = file.length()
            if (file.delete()) total -= len
        }
    }
}

private fun entryName(request: ProfileImageRequest): String {
    val rawKey = "${request.variant.name}:${request.maxDimension}:${request.url}"
    val digest = sha256(rawKey.encodeToByteArray()).toHex()
    return "$digest.bin"
}
