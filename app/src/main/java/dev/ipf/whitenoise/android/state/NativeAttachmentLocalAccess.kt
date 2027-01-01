package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal const val NATIVE_ATTACHMENT_READ_CHUNK_BYTES = 1024 * 1024
internal const val NATIVE_ATTACHMENT_TARGET_LIMIT = 64
private val nativeAttachmentLeaseCounter = AtomicLong()
private val sweptNativeAttachmentRoots = mutableSetOf<String>()

/** Exact native identity for an attachment displayed in a projected timeline row. */
internal data class NativeAttachmentTarget(
    val displayMessageIdHex: String,
    val sourceMessageIdHex: String,
    val attachmentIndex: Int,
) {
    init {
        require(ATTACHMENT_MESSAGE_ID_HEX.matches(displayMessageIdHex))
        require(ATTACHMENT_MESSAGE_ID_HEX.matches(sourceMessageIdHex))
        require(attachmentIndex >= 0)
    }

    /** Converts without substituting the display id for the original source id. */
    fun toFfi(): AttachmentLocalTargetFfi =
        AttachmentLocalTargetFfi(
            messageIdHex = displayMessageIdHex,
            sourceMessageIdHex = sourceMessageIdHex,
            attachmentIndex = attachmentIndex.toUInt(),
        )
}

/**
 * Reads MarmotKit-retained plaintext into closeable owner-private leases.
 * Opaque asset references live only for this call and are never persisted.
 */
internal class NativeAttachmentLocalAccess(
    private val cacheRoot: File,
    private val queryAssets: suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>,
    private val readAsset: suspend (String, ULong, UInt) -> AttachmentLocalBytesFfi,
    private val readChunkBytes: Int = NATIVE_ATTACHMENT_READ_CHUNK_BYTES,
    private val onBodyReadFailure: (() -> Unit)? = null,
) {
    init {
        require(readChunkBytes in 1..NATIVE_ATTACHMENT_READ_CHUNK_BYTES) { "native read exceeds the 1 MiB API bound" }
    }

    /**
     * Returns one result for every target, preserving target order and duplicates.
     *
     * [maxBytes] is the budget of a byte-returning read. An asset that declares more comes back as
     * [AttachmentPlaintext.Oversized] before the lease directory is prepared, any lease file is created or any
     * chunk is read, so refusing it needs no free storage. Without a budget every retained asset is materialized
     * whole for file-backed consumers.
     */
    @Suppress("TooGenericExceptionCaught") // Dispatcher cancellation must also release acquired leases.
    suspend fun open(
        targets: List<NativeAttachmentTarget>,
        maxBytes: Long? = null,
    ): List<AttachmentPlaintext?> {
        require(targets.size <= NATIVE_ATTACHMENT_TARGET_LIMIT) { "native attachment target batch exceeds 64" }
        require(maxBytes == null || maxBytes >= 0) { "native read budget must not be negative" }
        if (targets.isEmpty()) return emptyList()
        val acquired = mutableListOf<AttachmentPlaintext?>()
        try {
            return withContext(Dispatchers.IO) {
                // Also before a miss, whose download may need the space. A read that copies checks the result below.
                removeOrphanedLeases()
                val assets = queryAssets(targets.map(NativeAttachmentTarget::toFfi))
                check(assets.size == targets.size) { "native local asset response changed target cardinality" }
                if (assets.any { it.reference != null && !it.exceeds(maxBytes) }) prepareLeaseDirectory()
                assets.forEach { asset -> acquired += materialize(asset, maxBytes) }
                acquired.toList()
            }
        } catch (failure: Throwable) {
            acquired.forEach { it?.close() }
            throw failure
        }
    }

    /** Removes plaintext orphaned by an earlier process, once per process, before any lease of this one exists. */
    private fun removeOrphanedLeases(): Boolean {
        val directory = File(cacheRoot, MediaCacheDirs.NATIVE_ATTACHMENT_LEASES)
        return synchronized(sweptNativeAttachmentRoots) {
            directory.absolutePath in sweptNativeAttachmentRoots ||
                (directory.deleteRecursively() && sweptNativeAttachmentRoots.add(directory.absolutePath))
        }
    }

    /** Makes room for the first new lease, never beside plaintext that an earlier process left behind. */
    private fun prepareLeaseDirectory() {
        check(removeOrphanedLeases()) { "failed to remove orphaned native attachment plaintext" }
        val directory = File(cacheRoot, MediaCacheDirs.NATIVE_ATTACHMENT_LEASES)
        check(directory.mkdirs() || directory.isDirectory) { "failed to create native attachment lease directory" }
    }

    /** Whether the declared size alone already refuses this asset for a read of at most [maxBytes]. */
    private fun AttachmentLocalAssetFfi.exceeds(maxBytes: Long?) = maxBytes != null && byteCount > maxBytes.toULong()

    /** A readable native asset without a byte verdict must never become a plaintext lease. */
    private fun AttachmentLocalAssetFfi.requireVerification() = verification ?: throw IOException("unverified asset")

    /**
     * Streams one verified native asset without allocating its full plaintext on the heap, unless its declared size
     * already exceeds [maxBytes], when it is refused from that declaration without touching the disk. A source that
     * declares less and then streams more is still refused chunk by chunk.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Unavailable or unreadable chunks delete partial leases.
    private suspend fun materialize(
        asset: AttachmentLocalAssetFfi,
        maxBytes: Long?,
    ): AttachmentPlaintext? {
        val reference = asset.reference ?: return null
        val verification = asset.requireVerification()
        require(asset.byteCount <= Long.MAX_VALUE.toULong()) { "native attachment is too large for Android file APIs" }
        val declared = asset.byteCount.toLong()
        if (maxBytes != null && asset.exceeds(maxBytes)) return AttachmentPlaintext.Oversized(declared, maxBytes)
        val directory = File(cacheRoot, MediaCacheDirs.NATIVE_ATTACHMENT_LEASES)
        check(directory.isDirectory) { "native attachment lease directory is unavailable" }
        val file = File(directory, "lease-${nativeAttachmentLeaseCounter.incrementAndGet()}.tmp")
        var completed = false
        try {
            if (!streamAssetToFile(reference, asset.byteCount, file)) {
                onBodyReadFailure?.invoke()
                return null
            }
            @Suppress("MissingUseCall") // Ownership passes to the reader. Closing here would delete its plaintext.
            val result = AttachmentPlaintext.Lease(DiskByteCacheLease(file), verification)
            completed = true
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val recover = onBodyReadFailure ?: throw failure
            recover()
            return null
        } finally {
            if (!completed) runCatching { file.delete() }
        }
    }

    /** Copies [expectedBytes] of [reference] into [file], returning false when native reports the chunk unavailable. */
    private suspend fun streamAssetToFile(
        reference: String,
        expectedBytes: ULong,
        file: File,
    ): Boolean {
        FileOutputStream(file).use { output ->
            var offset = 0uL
            do {
                currentCoroutineContext().ensureActive()
                val remaining = expectedBytes - offset
                val limit = minOf(readChunkBytes.toULong(), maxOf(remaining, 1uL)).toUInt()
                val chunk = readAsset(reference, offset, limit)
                if (!chunk.available) return false
                if (chunk.bytes.isEmpty()) break
                if (chunk.bytes.size > limit.toInt() || chunk.bytes.size.toULong() > remaining) {
                    throw IOException("native attachment chunk exceeds requested or declared length")
                }
                output.write(chunk.bytes)
                offset += chunk.bytes.size.toULong()
            } while (offset < expectedBytes)
            if (offset != expectedBytes) {
                throw IOException("native attachment ended at $offset of $expectedBytes bytes")
            }
        }
        return true
    }
}

/** Test-only access to the ephemeral file without widening the production lease API. */
internal fun AttachmentPlaintext.leaseFileForTesting(): File? = (this as? AttachmentPlaintext.Lease)?.file

/**
 * Reads one native-retained asset without making its opaque locator durable.
 *
 * A byte-returning caller passes its [maxBytes] budget so an asset declaring more is refused as
 * [AttachmentPlaintext.Oversized] without first copying it into a lease. File-backed callers omit it.
 */
internal suspend fun WhiteNoiseAppState.openNativeAttachment(
    request: AttachmentTransferRequest,
    maxBytes: Long? = null,
    onBodyReadFailure: (() -> Unit)? = null,
): AttachmentPlaintext? {
    val target = resolveNativeAttachmentTarget(request) ?: return null
    return NativeAttachmentLocalAccess(
        cacheRoot = diskMediaCache.siblingCacheRoot(),
        queryAssets = { targets ->
            marmotIo { attachmentLocalAssets(request.accountRef, request.groupIdHex, targets) }
        },
        readAsset = { reference, offset, limit ->
            marmotIo {
                recordDisplayThumbnailEvent(DisplayThumbnailEvent.ORIGINAL_CHUNK)
                readAttachmentAsset(request.accountRef, reference, offset, limit)
            }
        },
        onBodyReadFailure = onBodyReadFailure,
    ).let { access ->
        recordDisplayThumbnailEvent(DisplayThumbnailEvent.ORIGINAL_MATERIALIZE)
        access.open(listOf(target), maxBytes).single()
    }
}

/** Returns whether MarmotKit currently owns verified readable plaintext for this exact target. */
internal suspend fun WhiteNoiseAppState.hasNativeAttachment(ref: AttachmentTransferRequest) = retainedAsset(ref) != null

/** Reads the native verdict for an exact cache hit without reading or copying the payload again. */
internal suspend fun WhiteNoiseAppState.retainedAsset(request: AttachmentTransferRequest): AttachmentLocalAssetFfi? {
    val target = resolveNativeAttachmentTarget(request) ?: return null
    return marmotIo {
        attachmentLocalAssets(request.accountRef, request.groupIdHex, listOf(target.toFfi()))
    }.single().takeIf { it.reference != null }
}

/** Resolves legacy source-less requests (including rejected retained slots) through native history. */
@Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
internal suspend fun WhiteNoiseAppState.resolveNativeAttachmentTarget(request: AttachmentTransferRequest): NativeAttachmentTarget? =
    request.nativeTarget()
        ?: runCatchingCancellable { findNativeAttachmentTarget(request) }.getOrNull()
