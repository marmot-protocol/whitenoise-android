package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import com.caverock.androidsvg.SVG
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Local preparation only: MDK receives ordinary raster bytes, never an SVG or an external resource. */
internal object GroupSvgRasterizer {
    private const val MAX_EDGE = 1024
    private const val MAX_DOCUMENT_EDGE = 8192f
    private const val PNG_COMPRESSION_QUALITY = 100

    suspend fun rasterize(
        bytes: ByteArray,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): ByteArray =
        withContext(dispatcher) {
            val bitmap =
                dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                    .svg(bytes)
                    ?: throw ImageUploadPreparationException.UnsupportedSvg
            try {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, PNG_COMPRESSION_QUALITY, output) ||
                    output.size() > REMOTE_PROFILE_IMAGE_MAX_BYTES
                ) {
                    throw ImageUploadPreparationException.UnsupportedSvg
                }
                output.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }

    /**
     * Renders policy-checked identity SVG bytes into a bounded PNG, recycling temporary pixels on success or
     * failure.
     */
    internal suspend fun rasterizeInDecoder(
        bytes: ByteArray,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): ByteArray =
        withContext(dispatcher) {
            runCatchingCancellable {
                currentCoroutineContext().ensureActive()
                val xml = GroupSvgPolicy.validate(bytes)
                // Defence in depth; the policy already refuses declarations before either parser runs.
                SVG.setInternalEntitiesEnabled(false)
                val svg = xml.byteInputStream(Charsets.UTF_8).use { SVG.getFromInputStream(it) }
                val viewBox = svg.documentViewBox
                if (viewBox != null) {
                    require(
                        hasPositiveFiniteSize(viewBox.width(), viewBox.height()),
                    )
                }
                val width = svg.documentWidth.takeIf { it >= 0f } ?: viewBox?.width() ?: MAX_EDGE.toFloat()
                val height = svg.documentHeight.takeIf { it >= 0f } ?: viewBox?.height() ?: MAX_EDGE.toFloat()
                require(
                    hasPositiveFiniteSize(width, height) &&
                        width in 1f..MAX_DOCUMENT_EDGE &&
                        height in 1f..MAX_DOCUMENT_EDGE,
                )
                if (viewBox == null) svg.setDocumentViewBox(0f, 0f, width, height)
                val scale = MAX_EDGE / maxOf(width, height)
                val bitmap =
                    Bitmap.createBitmap(
                        (width * scale).roundToInt().coerceAtLeast(1),
                        (height * scale).roundToInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888,
                    )
                try {
                    currentCoroutineContext().ensureActive()
                    svg.setDocumentWidth("100%")
                    svg.setDocumentHeight("100%")
                    svg.renderToCanvas(Canvas(bitmap))
                    currentCoroutineContext().ensureActive()
                    val output = ByteArrayOutputStream()
                    require(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_COMPRESSION_QUALITY, output))
                    require(output.size() <= REMOTE_PROFILE_IMAGE_MAX_BYTES)
                    output.toByteArray()
                } finally {
                    bitmap.recycle()
                }
            }.getOrElse { error ->
                if (error !is Exception) throw error
                throw ImageUploadPreparationException.UnsupportedSvg
            }
        }

    private fun hasPositiveFiniteSize(
        width: Float,
        height: Float,
    ): Boolean = width.isFinite() && height.isFinite() && width > 0f && height > 0f
}

/** Raster files retain their crop source; SVGs are converted once before preview and final cropping. */
internal suspend fun readGroupIdentityImageSource(
    resolver: ContentResolver,
    uri: Uri,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): ByteArray {
    val source = readIdentityImageSource(resolver, uri)
    val mime = withContext(ioDispatcher) { resolver.getType(uri) }
    return prepareGroupIdentityImageSource(source, mime)
}

/** Sniff only a small prefix so raster fallback never needs to read a large photo into memory. */
internal suspend fun isGroupSvgDocument(
    resolver: ContentResolver,
    uri: Uri,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean =
    withContext(ioDispatcher) {
        val mime = resolver.getType(uri)
        if (isSvgMime(mime)) return@withContext true
        resolver.openInputStream(uri)?.use { stream ->
            val prefix = ByteArray(SVG_PREFIX_BYTES)
            var size = 0
            while (size < prefix.size) {
                val count = stream.read(prefix, size, prefix.size - size)
                if (count <= 0) break
                size += count
            }
            looksLikeGroupSvg(mime, prefix.copyOf(size))
        } ?: false
    }

private const val SVG_PREFIX_BYTES = 128

private fun isSvgMime(mime: String?): Boolean =
    mime
        ?.substringBefore(';')
        ?.trim()
        ?.equals("image/svg+xml", ignoreCase = true) == true

/** Detects candidate XML/SVG bytes; the rasterizer still validates content before any crop is offered. */
private fun looksLikeGroupSvg(
    mime: String?,
    source: ByteArray,
): Boolean =
    isSvgMime(mime) ||
        source
            .take(SVG_PREFIX_BYTES)
            .toByteArray()
            .toString(Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .trimStart()
            .startsWith("<")

/** Picker and decrypted viewer inputs share SVG detection, validation and rasterization. */
internal suspend fun prepareGroupIdentityImageSource(
    source: ByteArray,
    mime: String?,
): ByteArray = if (looksLikeGroupSvg(mime, source)) GroupSvgRasterizer.rasterize(source) else source

/** Pixels together with the decode ceiling that produced them, including naturally small source images. */
internal data class MediaThumbnail(
    val bitmap: Bitmap,
    val maxEdgePx: Int,
) {
    /** A small original can satisfy its requested ceiling without being upscaled to that ceiling. */
    fun satisfies(requestedMaxEdgePx: Int): Boolean = maxEdgePx >= requestedMaxEdgePx
}

private const val PIXEL_ROUNDING_TOLERANCE = 0.001

/** Shared decode ceilings keep display-thumbnail persistence aligned with requested image sizes. */
internal val thumbnailDecodeBuckets = intArrayOf(128, 256, 384, 512, 768, 1024, MediaPipeline.THUMBNAIL_MAX_EDGE_PX)

/**
 * Selects a bounded decode for physical tile pixels, accounting for the source area cropped out by ContentScale.Crop.
 * Unknown source geometry keeps the existing ceiling; zero-sized layouts do not start a decode.
 */
internal fun thumbnailDecodeMaxEdge(
    widthPx: Int,
    heightPx: Int,
    sourceAspectRatio: Float?,
): Int {
    if (widthPx <= 0 || heightPx <= 0) return 0
    val ratio = sourceAspectRatio?.takeIf { it.isFinite() && it > 0f }
    val required =
        when {
            ratio == null -> MediaPipeline.THUMBNAIL_MAX_EDGE_PX.toDouble()
            ratio >= 1f -> max(widthPx.toDouble(), heightPx.toDouble() * ratio)
            else -> max(heightPx.toDouble(), widthPx.toDouble() / ratio)
        }
    val edge =
        ceil(required - PIXEL_ROUNDING_TOLERANCE)
            .coerceAtMost(MediaPipeline.THUMBNAIL_MAX_EDGE_PX.toDouble())
            .toInt()
    return thumbnailDecodeBuckets.first { it >= edge }
}

internal const val DISPLAY_AVATAR_MAX_EDGE = 256

internal data class DisplayAvatarPixels(
    val bitmap: Bitmap,
    val animated: Boolean?,
)

/** Serializes validated display pixels. Incoming image formats remain the isolated worker's responsibility. */
internal object DisplayAvatarCodec {
    private const val BYTES_PER_PIXEL = 4
    private const val HEADER_BYTES = 12
    private const val RAW = 1
    private const val DEFLATE = 2
    private const val STATIC = 0
    private const val ANIMATED = 1
    private const val UNKNOWN = 2
    const val MAX_ENCODED_BYTES = HEADER_BYTES + DISPLAY_AVATAR_MAX_EDGE * DISPLAY_AVATAR_MAX_EDGE * BYTES_PER_PIXEL

    fun encode(pixels: DisplayAvatarPixels): ByteArray? {
        val source = pixels.bitmap
        val supportedFormat = !source.isRecycled && source.config == Bitmap.Config.ARGB_8888
        if (!supportedFormat || (source.hasAlpha() && !source.isPremultiplied)) return null
        val bitmap = displaySized(source)
        return try {
            encodeDisplayPixels(bitmap, pixels.animated)
        } finally {
            if (bitmap !== source) bitmap.recycle()
        }
    }

    private fun displaySized(bitmap: Bitmap): Bitmap {
        val edge = maxOf(bitmap.width, bitmap.height)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        if (edge <= DISPLAY_AVATAR_MAX_EDGE && bitmap.colorSpace == srgb) return bitmap
        val scale = minOf(1f, DISPLAY_AVATAR_MAX_EDGE.toFloat() / edge)
        val width = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true, srgb).also { display ->
            Canvas(display).drawBitmap(bitmap, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private fun encodeDisplayPixels(
        bitmap: Bitmap,
        animated: Boolean?,
    ): ByteArray? {
        val width = bitmap.width
        val height = bitmap.height
        if (!validDimensions(width, height) || bitmap.rowBytes != width * BYTES_PER_PIXEL) {
            return null
        }
        val raw = ByteArray(width * height * BYTES_PER_PIXEL)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(raw))
        val compressed = deflate(raw)
        val payload = compressed ?: raw
        val animation =
            when (animated) {
                true -> ANIMATED
                false -> STATIC
                null -> UNKNOWN
            }
        return ByteBuffer
            .allocate(HEADER_BYTES + payload.size)
            .putShort(width.toShort())
            .putShort(height.toShort())
            .put((if (compressed == null) RAW else DEFLATE).toByte())
            .put(animation.toByte())
            .putShort(0)
            .putInt(raw.size)
            .put(payload)
            .array()
    }

    /** Only authenticated cache plaintext may be passed here. Malformed or unsupported entries are misses. */
    @Suppress("ReturnCount") // Validate every header field before allocating a bitmap.
    fun decode(encoded: ByteArray): DisplayAvatarPixels? {
        if (encoded.size !in (HEADER_BYTES + 1)..MAX_ENCODED_BYTES) return null
        val buffer = ByteBuffer.wrap(encoded)
        val width = buffer.short.toInt()
        val height = buffer.short.toInt()
        val format = buffer.get().toInt()
        val animated =
            when (buffer.get().toInt()) {
                STATIC -> false
                ANIMATED -> true
                UNKNOWN -> null
                else -> return null
            }
        if (buffer.short.toInt() != 0 || !validDimensions(width, height)) return null
        val expected = width * height * BYTES_PER_PIXEL
        if (buffer.int != expected) return null
        val raw = readPixelPayload(format, buffer, encoded, expected) ?: return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (bitmap.rowBytes != width * BYTES_PER_PIXEL) {
            bitmap.recycle()
            return null
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(raw))
        bitmap.prepareToDraw()
        return DisplayAvatarPixels(bitmap, animated)
    }

    private fun readPixelPayload(
        format: Int,
        buffer: ByteBuffer,
        encoded: ByteArray,
        expected: Int,
    ): ByteArray? =
        when (format) {
            RAW -> if (buffer.remaining() == expected) ByteArray(expected).also { buffer.get(it) } else null
            DEFLATE -> inflate(encoded, expected)
            else -> null
        }

    private fun validDimensions(
        width: Int,
        height: Int,
    ): Boolean = width in 1..DISPLAY_AVATAR_MAX_EDGE && height in 1..DISPLAY_AVATAR_MAX_EDGE

    private fun deflate(raw: ByteArray): ByteArray? {
        val deflater = Deflater(Deflater.BEST_SPEED)
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val compressed = ByteArray(raw.size)
            val length = deflater.deflate(compressed)
            compressed.copyOf(length).takeIf { deflater.finished() && length in 1 until raw.size }
        } finally {
            deflater.end()
        }
    }

    private fun inflate(
        encoded: ByteArray,
        expected: Int,
    ): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(encoded, HEADER_BYTES, encoded.size - HEADER_BYTES)
            val raw = ByteArray(expected)
            val length = inflater.inflate(raw)
            val extra = if (inflater.finished()) 0 else inflater.inflate(ByteArray(1))
            raw.takeIf { length == expected && extra == 0 && inflater.finished() && inflater.remaining == 0 }
        } catch (_: java.util.zip.DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }
}

internal const val GROUP_EMOJI_IMAGE_SIZE_PX = 512
internal const val GROUP_EMOJI_IMAGE_MAX_SELECTION = 2

internal sealed class GroupEmojiImageException : Exception() {
    data object InvalidSelection : GroupEmojiImageException()

    data object UnsupportedGlyph : GroupEmojiImageException()

    data object EncodeFailed : GroupEmojiImageException()
}

internal data class GroupEmojiSelectionUpdate(
    val emojis: List<String>,
    val limitReached: Boolean,
)

internal data class TwoEmojiLayout(
    val textSize: Float,
    val firstCenterX: Float,
    val secondCenterX: Float,
)

internal fun addGroupEmojiSelection(
    current: List<String>,
    emoji: String,
): GroupEmojiSelectionUpdate =
    when {
        emoji.isBlank() -> GroupEmojiSelectionUpdate(current, limitReached = false)
        current.size >= GROUP_EMOJI_IMAGE_MAX_SELECTION -> GroupEmojiSelectionUpdate(current, limitReached = true)
        else -> GroupEmojiSelectionUpdate(current + emoji, limitReached = false)
    }

/**
 * Renders catalog-selected emoji into the exact opaque JPEG bytes submitted to
 * MDK's existing encrypted group-image API. Emoji are never persisted as text,
 * so recipients do not re-render them with a different platform font.
 */
internal object GroupEmojiImageRenderer {
    private const val JPEG_QUALITY = 92
    private const val ONE_EMOJI_TEXT_SIZE_PX = 300f
    private const val TWO_EMOJI_TEXT_SIZE_PX = 210f

    // Wide glyphs at the base text size can exceed fixed slot centers, so the
    // two-emoji layout measures each glyph's advance and enforces this gap,
    // shrinking the text size when the measured pair would not fit.
    private const val TWO_EMOJI_GAP_PX = 32f
    private const val TWO_EMOJI_EDGE_MARGIN_PX = 28f

    // A single dark neutral rather than a theme-derived color — the avatar is
    // a persisted image shared with every member, so it must not vary with the
    // creator's theme, and a dark tone reads well on both light and dark UIs.
    private const val BACKGROUND_COLOR = 0xff3c4043.toInt()

    fun render(
        emojis: List<String>,
        hasGlyph: (Paint, String) -> Boolean = { paint, emoji -> paint.hasGlyph(emoji) },
    ): ImageUploadDraft {
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                typeface = Typeface.DEFAULT
                textAlign = Paint.Align.CENTER
            }
        requireRenderable(emojis, paint, hasGlyph)

        val bitmap = Bitmap.createBitmap(GROUP_EMOJI_IMAGE_SIZE_PX, GROUP_EMOJI_IMAGE_SIZE_PX, Bitmap.Config.ARGB_8888)
        val encoded =
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(BACKGROUND_COLOR)
                when (emojis.size) {
                    1 ->
                        drawCentered(
                            canvas,
                            paint,
                            emojis.single(),
                            GROUP_EMOJI_IMAGE_SIZE_PX / 2f,
                            ONE_EMOJI_TEXT_SIZE_PX,
                        )
                    else -> drawSideBySide(canvas, paint, emojis[0], emojis[1])
                }
                encodeJpeg(bitmap)
            } finally {
                bitmap.recycle()
            }
        return GroupImageDraftProcessor.fromBytes(encoded, sourceUrl = null)
    }

    private fun requireRenderable(
        emojis: List<String>,
        paint: Paint,
        hasGlyph: (Paint, String) -> Boolean,
    ) {
        if (emojis.size !in 1..GROUP_EMOJI_IMAGE_MAX_SELECTION || emojis.any(String::isBlank)) {
            throw GroupEmojiImageException.InvalidSelection
        }
        if (emojis.any { !hasGlyph(paint, it) }) throw GroupEmojiImageException.UnsupportedGlyph
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                throw GroupEmojiImageException.EncodeFailed
            }
            val encoded = output.toByteArray()
            if (encoded.isEmpty()) throw GroupEmojiImageException.EncodeFailed
            encoded
        }

    private fun drawSideBySide(
        canvas: Canvas,
        paint: Paint,
        first: String,
        second: String,
    ) {
        val layout = twoEmojiLayout(paint, first, second)
        drawCentered(canvas, paint, first, layout.firstCenterX, layout.textSize)
        drawCentered(canvas, paint, second, layout.secondCenterX, layout.textSize)
    }

    internal fun twoEmojiLayout(
        paint: Paint,
        first: String,
        second: String,
    ): TwoEmojiLayout {
        paint.textSize = TWO_EMOJI_TEXT_SIZE_PX
        val usableWidth = GROUP_EMOJI_IMAGE_SIZE_PX - 2 * TWO_EMOJI_EDGE_MARGIN_PX
        val measured = paint.measureText(first) + paint.measureText(second)
        if (measured + TWO_EMOJI_GAP_PX > usableWidth) {
            paint.textSize = TWO_EMOJI_TEXT_SIZE_PX * (usableWidth - TWO_EMOJI_GAP_PX) / measured
        }
        val firstWidth = paint.measureText(first)
        val secondWidth = paint.measureText(second)
        val contentWidth = firstWidth + TWO_EMOJI_GAP_PX + secondWidth
        val left = (GROUP_EMOJI_IMAGE_SIZE_PX - contentWidth) / 2f
        return TwoEmojiLayout(
            textSize = paint.textSize,
            firstCenterX = left + firstWidth / 2f,
            secondCenterX = left + firstWidth + TWO_EMOJI_GAP_PX + secondWidth / 2f,
        )
    }

    private fun drawCentered(
        canvas: Canvas,
        paint: Paint,
        emoji: String,
        centerX: Float,
        textSize: Float,
    ) {
        paint.textSize = textSize
        // Color emoji ignore the paint color; this only affects glyphs that
        // fall back to text presentation, which need contrast on the dark
        // background.
        paint.color = Color.WHITE
        val metrics = paint.fontMetrics
        val baseline = GROUP_EMOJI_IMAGE_SIZE_PX / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(emoji, centerX, baseline, paint)
    }
}
