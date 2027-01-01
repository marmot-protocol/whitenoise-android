package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.ipf.whitenoise.android.media.AnimationSourceAdmission
import dev.ipf.whitenoise.android.media.GroupSvgRasterizer
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.admitAnimationSource
import kotlinx.coroutines.runBlocking

/** Codec implementation called by the isolated service; JVM tests supply an explicit test transport. */
internal object PlatformMediaDecoder {
    @Suppress("ReturnCount") // Resource/container guards reject bytes before platform parsing.
    fun inspect(bytes: ByteArray): ImageInspection? {
        if (bytes.size !in 1..MediaDecodePolicy.MAX_INPUT_BYTES) return null
        if (admitAnimationSource(bytes) is AnimationSourceAdmission.Refused) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return ImageInspection(
            bounds.outWidth,
            bounds.outHeight,
            bounds.outMimeType?.take(MediaDecodePolicy.MAX_MIME_CHARS).orEmpty(),
            MediaPipeline.readExifOrientationInDecoder(bytes),
        )
    }

    @Suppress("ReturnCount") // Source and output budgets precede raster allocation.
    fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
    ): Bitmap? = decodeWithInspection(bytes, edge, oriented)?.bitmap

    /** Decodes a sampled bitmap and calls [onRejected] when its source or encoded pixels cannot be read. */
    @Suppress("ReturnCount") // Source and output budgets precede raster allocation.
    fun decodeWithInspection(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        onRejected: () -> Unit = {},
    ): DecodedImage? {
        if (MediaDecodePolicy.outputCapacity(edge) == null) return null
        val info = inspect(bytes)
        if (info == null || !MediaDecodePolicy.sourceAllowed(info.width, info.height)) {
            onRejected()
            return null
        }
        val bitmap = MediaPipeline.decodeSampledBitmapInDecoder(bytes, info, edge, oriented, onRejected) ?: return null
        return DecodedImage(bitmap, info)
    }

    fun svg(bytes: ByteArray): Bitmap? {
        val raster = runBlocking { GroupSvgRasterizer.rasterizeInDecoder(bytes) }
        return decode(raster, MediaDecodePolicy.SVG_EDGE, false)
    }

    @Suppress("DEPRECATION", "ReturnCount") // API 30 region API; every native allocation is admitted first.
    fun region(
        bytes: ByteArray,
        region: MediaImageRegion,
        edge: Int,
    ): Bitmap? {
        if (MediaDecodePolicy.outputCapacity(edge) == null) return null
        val info = inspect(bytes) ?: return null
        if (!MediaDecodePolicy.sourceAllowed(info.width, info.height) || !region.validFor(info.width, info.height)) {
            return null
        }
        // Choose sampling without reducing the crop below its requested resolution. A codec's
        // power-of-two intermediate is independently bounded, then scaled down exactly.
        val sample = MediaDecodePolicy.regionSampleSize(region, edge, decodedBytesPerPixel(bytes)) ?: return null
        val decoder = android.graphics.BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        try {
            val options =
                android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            val bounds = android.graphics.Rect(region.left, region.top, region.right, region.bottom)
            val decoded =
                decoder.decodeRegion(bounds, options)
                    ?: return null
            return scaleRegion(decoded, edge)
        } finally {
            decoder.recycle()
        }
    }

    /** The region codec picks the same output config as a full decode, read here from the header alone. */
    private fun decodedBytesPerPixel(bytes: ByteArray): Int {
        val bounds =
            BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return WorkerBitmapOutput.decodedBytesPerPixel(bounds.outConfig)
    }

    private fun scaleRegion(
        decoded: Bitmap,
        edge: Int,
    ): Bitmap {
        val target = MediaPipeline.targetDimensions(decoded.width, decoded.height, edge)
        if (decoded.width == target.first && decoded.height == target.second) return decoded
        return try {
            Bitmap.createScaledBitmap(decoded, target.first, target.second, true)
        } finally {
            decoded.recycle()
        }
    }
}
