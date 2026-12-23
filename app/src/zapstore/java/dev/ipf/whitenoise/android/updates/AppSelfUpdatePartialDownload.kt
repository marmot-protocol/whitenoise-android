package dev.ipf.whitenoise.android.updates

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Keeps an interrupted update download (`<apk>.part`) bound to the exact signed asset it came from.
 *
 * A sidecar (`<apk>.part.asset`) holds the asset's signed SHA-256, signed size and download URL. A part is
 * continued only when that record matches the asset being downloaded now, so bytes of another release, file
 * or address are never mixed in. Assets without a signed size are never continued, because the remaining
 * range and the server's answer to it cannot be checked exactly. The whole-file SHA-256 and the package
 * check still run on the complete file, so a kept part with a changed byte is caught and deleted there.
 */
internal object AppSelfUpdatePartialDownload {
    private const val RECORD_VERSION = "wn-self-update-part-v1"
    private const val PART_SUFFIX = ".part"
    private const val RECORD_SUFFIX = ".part.asset"

    /** The part file that holds the bytes downloaded so far for [destination]. */
    fun partialFile(destination: File): File = File(destination.parentFile, destination.name + PART_SUFFIX)

    /** The sidecar that ties [partial] to one signed asset. */
    private fun recordFile(partial: File): File {
        val baseName = partial.name.removeSuffix(PART_SUFFIX)
        return File(partial.parentFile, baseName + RECORD_SUFFIX)
    }

    /** The binding record for [asset], or null when the asset has no signed size and cannot be continued. */
    private fun recordFor(asset: ZapstoreApkAsset): String? {
        val size = asset.sizeBytes ?: return null
        return listOf(RECORD_VERSION, asset.sha256Hex.lowercase(), size.toString(), asset.downloadUrl)
            .joinToString(separator = "\n")
    }

    /**
     * Returns how many kept bytes of [partial] may be continued for [asset], or 0 after deleting a part that
     * belongs to another asset, has no record, is empty, or is not shorter than the signed size.
     */
    fun resumableBytes(
        partial: File,
        asset: ZapstoreApkAsset,
    ): Long {
        val expected = recordFor(asset)
        val size = asset.sizeBytes
        val kept = if (partial.isFile) partial.length() else 0L
        val matches =
            expected != null &&
                size != null &&
                kept in 1 until size &&
                runCatching { recordFile(partial).readText() }.getOrNull() == expected
        if (matches) return kept
        discard(partial)
        return 0L
    }

    /**
     * Starts a fresh part for [asset]: deletes any old bytes and writes the binding record first, so a part on
     * disk always names its asset. Assets without a signed size get no record, so their part is never kept.
     */
    fun beginFresh(
        partial: File,
        asset: ZapstoreApkAsset,
    ) {
        discard(partial)
        val record = recordFor(asset) ?: return
        recordFile(partial).writeText(record)
    }

    /** True when [partial] holds bytes that a later try for the same asset may continue. */
    fun isKeepable(partial: File): Boolean = partial.isFile && partial.length() > 0L && recordFile(partial).isFile

    /** Feeds the first [length] kept bytes of [partial] into [digest], so the whole-file hash covers them. */
    fun digestKeptBytes(
        partial: File,
        length: Long,
        digest: MessageDigest,
    ) {
        partial.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read == -1) throw IOException("Kept update part is shorter than recorded")
                digest.update(buffer, 0, read)
                remaining -= read
            }
        }
    }

    /** Deletes [partial] and its binding record. */
    fun discard(partial: File) {
        AppSelfUpdateStorage.deleteFile(partial)
        AppSelfUpdateStorage.deleteFile(recordFile(partial))
    }

    /** Deletes the kept part of [asset]'s download into [destination], as an explicit cancel requires. */
    fun discardFor(destination: File) = discard(partialFile(destination))

    /**
     * Cleans [directory]'s parts. With [keep] set, only that asset's matching part survives. Without it, as at
     * app start when no asset is known yet, every part that carries a binding record survives, and the next
     * download checks it against the asset it resolves. Records without a part are always deleted.
     */
    fun sweep(
        directory: File,
        keep: Pair<File, ZapstoreApkAsset>?,
    ) {
        val entries = directory.listFiles() ?: return
        entries.filter { it.isFile && it.name.endsWith(PART_SUFFIX) }.forEach { partial ->
            val survives =
                if (keep == null) {
                    isKeepable(partial)
                } else {
                    partial == partialFile(keep.first) && resumableBytes(partial, keep.second) > 0L
                }
            if (!survives) discard(partial)
        }
        entries.filter { it.isFile && it.name.endsWith(RECORD_SUFFIX) }.forEach { record ->
            val partial = File(record.parentFile, record.name.removeSuffix(RECORD_SUFFIX) + PART_SUFFIX)
            if (!partial.isFile) AppSelfUpdateStorage.deleteFile(record)
        }
    }
}
