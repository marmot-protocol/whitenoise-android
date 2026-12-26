@file:Suppress("MagicNumber", "ReturnCount") // Bitmap matrices, channels, and guarded decode states are domain values.

package dev.ipf.whitenoise.android.media.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import dev.ipf.whitenoise.android.media.ImageAnimationStatus
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.preferSmallerStrippedJpeg
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.media.sandbox.MediaImageRegion
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.state.MediaQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

internal data class PhotoEditorSourceInfo(
    val encodedSize: EditorPixelSize,
    val orientedSize: EditorPixelSize,
    val exifOrientation: Int,
    val mediaType: String,
    val mayHaveAlpha: Boolean,
)

internal data class PhotoEditorOutputCeiling(
    val maxEdgePx: Int,
    val jpegQuality: Int,
)

internal data class PhotoEditorOutputPlan(
    val quality: MediaQuality,
    val geometry: PhotoEditGeometry,
    val pipelinePlan: MediaPipeline.OutputPlan,
    val effectiveLabel: String,
)

internal enum class PhotoEditorSourceFailure {
    Empty,
    Unsupported,
    Animated,
    InvalidBounds,
    DimensionLimit,
    PixelLimit,
    AspectRatioLimit,
}

internal sealed interface PhotoEditorInspectResult {
    data class Success(
        val source: PhotoEditorSourceInfo,
    ) : PhotoEditorInspectResult

    data class Failure(
        val reason: PhotoEditorSourceFailure,
    ) : PhotoEditorInspectResult
}

internal sealed interface PhotoEditorRenderResult {
    data class Success(
        val image: MediaPipeline.FinalizedImage,
        val plan: PhotoEditorOutputPlan,
    ) : PhotoEditorRenderResult

    data class InvalidSource(
        val reason: PhotoEditorSourceFailure,
    ) : PhotoEditorRenderResult

    data object InvalidRecipe : PhotoEditorRenderResult

    data object MemoryLimit : PhotoEditorRenderResult

    data object DecodeFailed : PhotoEditorRenderResult

    data object RenderFailed : PhotoEditorRenderResult

    data object EncodeFailed : PhotoEditorRenderResult
}

internal class PhotoEditorRenderer(
    private val renderDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val memoryBudgetBytes: () -> Long = ::defaultEditorMemoryBudgetBytes,
    private val onEncode: () -> Unit = {},
) {
    /**
     * Validates [sourceBytes] as an editable still, inspected in [domain]: the outgoing domain of the pick's draft,
     * whose worker never sees another draft's picks. Single-use when the caller names none.
     */
    suspend fun inspect(
        sourceBytes: ByteArray,
        domain: MediaTrustDomain = MediaTrustDomain.Unique,
    ): PhotoEditorInspectResult =
        withContext(renderContext(domain)) {
            inspectNow(sourceBytes)
        }

    /**
     * A bounded, upright preview of [sourceBytes] for the editor, or null, decoded in [domain]: the outgoing domain of
     * the pick's draft, which only that draft's own picks ever reach.
     */
    suspend fun decodePreview(
        sourceBytes: ByteArray,
        domain: MediaTrustDomain = MediaTrustDomain.Unique,
    ): Bitmap? =
        withContext(renderContext(domain)) {
            when (inspectNow(sourceBytes)) {
                is PhotoEditorInspectResult.Failure -> null
                is PhotoEditorInspectResult.Success -> {
                    val preview =
                        MediaPipeline.decodeSampledBitmap(
                            bytes = sourceBytes,
                            maxEdgePx = PREVIEW_MAX_EDGE_PX,
                            honorExifOrientation = true,
                        )
                    if (preview != null && preview.width.toLong() * preview.height > PREVIEW_MAX_PIXELS) {
                        preview.recycle()
                        null
                    } else {
                        preview
                    }
                }
            }
        }

    /**
     * Renders [recipe] over [sourceBytes] at [quality], inspecting and decoding in [domain]: the outgoing domain of the
     * pick's draft, edited or not. Its worker has seen only this draft's picks, so a hostile pick of the same draft
     * could undo this edit, but nothing from another draft, conversation, account or domain reaches it. A caller that
     * just inspected these same bytes in [domain] passes the result as [inspected], so they are not inspected again.
     */
    suspend fun render(
        sourceBytes: ByteArray,
        recipe: PhotoEditRecipe,
        quality: MediaQuality,
        domain: MediaTrustDomain = MediaTrustDomain.Unique,
        inspected: PhotoEditorInspectResult.Success? = null,
        outputCeiling: PhotoEditorOutputCeiling? = null,
    ): PhotoEditorRenderResult =
        withContext(renderContext(domain)) {
            processRenderMutex.withLock {
                currentCoroutineContext().ensureActive()
                val inspection = inspected ?: inspectNow(sourceBytes)
                if (inspection is PhotoEditorInspectResult.Failure) {
                    return@withLock PhotoEditorRenderResult.InvalidSource(inspection.reason)
                }
                val source = (inspection as PhotoEditorInspectResult.Success).source
                val plan =
                    outputPlan(source, recipe, quality, outputCeiling)
                        ?: return@withLock PhotoEditorRenderResult.InvalidRecipe
                val spec =
                    PhotoEditorDecoder.plan(source, plan.geometry)
                        ?: return@withLock PhotoEditorRenderResult.MemoryLimit
                if (!fitsMemoryBudget(sourceBytes.size, spec.dimensions, spec.capacity, plan)) {
                    return@withLock PhotoEditorRenderResult.MemoryLimit
                }
                currentCoroutineContext().ensureActive()
                val decoded =
                    PhotoEditorDecoder.decode(sourceBytes, spec)
                        ?: return@withLock PhotoEditorRenderResult.DecodeFailed
                val rendered =
                    try {
                        currentCoroutineContext().ensureActive()
                        renderPixels(decoded, plan.geometry, spec.region)
                    } finally {
                        if (!decoded.isRecycled) decoded.recycle()
                    } ?: return@withLock PhotoEditorRenderResult.RenderFailed
                val finalized =
                    try {
                        currentCoroutineContext().ensureActive()
                        MediaPipeline.finalizeRenderedImage(rendered, plan.pipelinePlan, onEncode)
                    } finally {
                        if (!rendered.isRecycled) rendered.recycle()
                    } ?: return@withLock PhotoEditorRenderResult.EncodeFailed
                val output =
                    if (recipe == PhotoEditRecipe.Original) {
                        preferSmallerStrippedJpeg(
                            sourceBytes = sourceBytes,
                            finalized = finalized,
                            sourceWidth = source.encodedSize.width,
                            sourceHeight = source.encodedSize.height,
                            exifOrientation = source.exifOrientation,
                            maxEdgePx = plan.pipelinePlan.maxEdgePx,
                        )
                    } else {
                        finalized
                    }
                PhotoEditorRenderResult.Success(output, plan)
            }
        }

    internal fun outputPlan(
        source: PhotoEditorSourceInfo,
        recipe: PhotoEditRecipe,
        quality: MediaQuality,
        outputCeiling: PhotoEditorOutputCeiling? = null,
    ): PhotoEditorOutputPlan? {
        if (!recipeMeetsMinimumCrop(source.orientedSize, recipe)) return null
        val qualityEdge = min(quality.imageMaxEdgePx, MediaPipeline.EDITED_MAX_EDGE_PX)
        val maxEdge = outputCeiling?.let { min(qualityEdge, it.maxEdgePx) } ?: qualityEdge
        val jpegQuality =
            outputCeiling?.let { min(quality.imageJpegQuality, it.jpegQuality) }
                ?: quality.imageJpegQuality
        val geometry =
            runCatching {
                PhotoEditGeometry.create(
                    encodedSize = source.encodedSize,
                    exifOrientation = source.exifOrientation,
                    recipe = recipe,
                    maxEdgePx = maxEdge,
                    maxPixels = MediaPipeline.EDITED_MAX_PIXELS,
                )
            }.getOrNull() ?: return null
        val format =
            if (quality == MediaQuality.Original && source.mayHaveAlpha) {
                MediaPipeline.RenderedImageFormat.Png
            } else {
                MediaPipeline.RenderedImageFormat.Jpeg
            }
        val profileName = if (quality == MediaQuality.Low || quality == MediaQuality.Standard) "Standard" else "HD"
        return PhotoEditorOutputPlan(
            quality = quality,
            geometry = geometry,
            pipelinePlan = MediaPipeline.OutputPlan(maxEdge, MediaPipeline.EDITED_MAX_PIXELS, format, jpegQuality),
            effectiveLabel = "$profileName · ${geometry.outputSize.width} × ${geometry.outputSize.height}",
        )
    }

    /** The render dispatcher, declaring [domain] as the worker domain on whichever thread decodes. */
    private fun renderContext(domain: MediaTrustDomain) = renderDispatcher + MediaTrustScope.element(domain)

    /** Checks that [sourceBytes] is a static, supported image within the size limits and reads its info. */
    @Suppress("CyclomaticComplexMethod") // Fail-closed source validation is intentionally centralized.
    private fun inspectNow(sourceBytes: ByteArray): PhotoEditorInspectResult {
        fun fail(reason: PhotoEditorSourceFailure) = PhotoEditorInspectResult.Failure(reason)
        if (sourceBytes.isEmpty()) return fail(PhotoEditorSourceFailure.Empty)
        val mediaType =
            MediaPipeline.sniffImageMediaType(sourceBytes) ?: return fail(PhotoEditorSourceFailure.Unsupported)
        if (MediaPipeline.imageAnimationStatus(sourceBytes) != ImageAnimationStatus.STATIC) {
            return fail(PhotoEditorSourceFailure.Animated)
        }
        val info = IsolatedMediaDecoder.inspect(sourceBytes) ?: return fail(PhotoEditorSourceFailure.InvalidBounds)
        return try {
            val width = info.width
            val height = info.height
            when {
                width <= 0 || height <= 0 -> fail(PhotoEditorSourceFailure.InvalidBounds)
                width > MAX_SOURCE_EDGE_PX || height > MAX_SOURCE_EDGE_PX ->
                    fail(PhotoEditorSourceFailure.DimensionLimit)
                width.toLong() * height.toLong() > MAX_SOURCE_PIXELS -> fail(PhotoEditorSourceFailure.PixelLimit)
                max(width, height).toDouble() / min(width, height).toDouble() > MAX_SOURCE_ASPECT_RATIO ->
                    fail(PhotoEditorSourceFailure.AspectRatioLimit)
                else -> {
                    val orientation = info.orientation
                    val oriented = MediaPipeline.orientedSourceDimensions(width, height, orientation)
                    PhotoEditorInspectResult.Success(
                        PhotoEditorSourceInfo(
                            encodedSize = EditorPixelSize(width, height),
                            orientedSize = EditorPixelSize(oriented.first, oriented.second),
                            exifOrientation = orientation,
                            mediaType = mediaType,
                            mayHaveAlpha = mediaType == "image/png" || mediaType == "image/webp",
                        ),
                    )
                }
            }
        } catch (_: RuntimeException) {
            fail(PhotoEditorSourceFailure.InvalidBounds)
        } catch (_: OutOfMemoryError) {
            fail(PhotoEditorSourceFailure.InvalidBounds)
        }
    }

    private suspend fun renderPixels(
        decoded: Bitmap,
        geometry: PhotoEditGeometry,
        region: MediaImageRegion? = null,
    ): Bitmap? {
        var output: Bitmap? = null
        return try {
            output =
                Bitmap
                    .createBitmap(
                        geometry.outputSize.width,
                        geometry.outputSize.height,
                        Bitmap.Config.ARGB_8888,
                    ).apply { setHasAlpha(true) }
            val canvas = Canvas(output)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val matrix = photoMatrix(decoded.width, decoded.height, geometry, region)
            canvas.save()
            canvas.concat(matrix)
            canvas.drawBitmap(
                decoded,
                0f,
                0f,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG),
            )
            canvas.restore()
            decoded.recycle()
            currentCoroutineContext().ensureActive()
            renderMarks(canvas, geometry)
            output
        } catch (cancelled: CancellationException) {
            output?.recycle()
            throw cancelled
        } catch (_: OutOfMemoryError) {
            output?.recycle()
            null
        } catch (_: RuntimeException) {
            output?.recycle()
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    /** The matrix that maps decoded pixels into the output for [geometry] and the optional [region]. */
    private fun photoMatrix(
        decodedWidth: Int,
        decodedHeight: Int,
        geometry: PhotoEditGeometry,
        region: MediaImageRegion?,
    ): Matrix {
        val affine =
            if (region == null) {
                geometry.orientedBitmapToOutputAffine(decodedWidth, decodedHeight)
            } else {
                geometry.regionBitmapToOutputAffine(decodedWidth, decodedHeight, region)
            }
        return Matrix().apply {
            setValues(
                floatArrayOf(
                    affine.scaleX,
                    affine.skewX,
                    affine.translateX,
                    affine.skewY,
                    affine.scaleY,
                    affine.translateY,
                    0f,
                    0f,
                    1f,
                ),
            )
        }
    }

    /** Draws the recipe's strokes onto [outputCanvas]. */
    @Suppress("LongMethod", "NestedBlockDepth") // Tile nesting bounds peak memory for large edited images.
    private suspend fun renderMarks(
        outputCanvas: Canvas,
        geometry: PhotoEditGeometry,
    ) {
        if (geometry.recipe.strokes.isEmpty()) return
        val renderedStrokes = geometry.recipe.strokes.map { renderStroke(it, geometry) }
        val outputWidth = geometry.outputSize.width
        val outputHeight = geometry.outputSize.height
        var top = 0
        while (top < outputHeight) {
            currentCoroutineContext().ensureActive()
            var left = 0
            val bottom = min(top + MARK_TILE_CORE_PX, outputHeight)
            while (left < outputWidth) {
                val right = min(left + MARK_TILE_CORE_PX, outputWidth)
                val expandedLeft = max(0, left - MARK_TILE_OVERLAP_PX)
                val expandedTop = max(0, top - MARK_TILE_OVERLAP_PX)
                val expandedRight = min(outputWidth, right + MARK_TILE_OVERLAP_PX)
                val expandedBottom = min(outputHeight, bottom + MARK_TILE_OVERLAP_PX)
                val expandedBounds =
                    RectF(
                        expandedLeft.toFloat(),
                        expandedTop.toFloat(),
                        expandedRight.toFloat(),
                        expandedBottom.toFloat(),
                    )
                val intersecting = renderedStrokes.filter { RectF.intersects(it.bounds, expandedBounds) }
                if (intersecting.isNotEmpty()) {
                    val tile =
                        Bitmap
                            .createBitmap(
                                expandedRight - expandedLeft,
                                expandedBottom - expandedTop,
                                Bitmap.Config.ARGB_8888,
                            ).apply { setHasAlpha(true) }
                    try {
                        val tileCanvas = Canvas(tile)
                        tileCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                        tileCanvas.translate(-expandedLeft.toFloat(), -expandedTop.toFloat())
                        intersecting.forEach { stroke ->
                            if (stroke.singlePoint != null) {
                                tileCanvas.drawCircle(
                                    stroke.singlePoint.x,
                                    stroke.singlePoint.y,
                                    stroke.paint.strokeWidth / 2f,
                                    stroke.paint,
                                )
                            } else {
                                tileCanvas.drawLines(stroke.linePoints, stroke.paint)
                            }
                        }
                        val sourceRect =
                            Rect(
                                left - expandedLeft,
                                top - expandedTop,
                                right - expandedLeft,
                                bottom - expandedTop,
                            )
                        outputCanvas.drawBitmap(tile, sourceRect, Rect(left, top, right, bottom), null)
                    } finally {
                        tile.recycle()
                    }
                }
                left = right
            }
            top = bottom
        }
    }

    private fun renderStroke(
        stroke: PhotoEditStroke,
        geometry: PhotoEditGeometry,
    ): RenderedStroke {
        val mappedPoints = stroke.points.map(geometry::orientedToOutput)
        val singlePoint = mappedPoints.singleOrNull()
        val linePoints = FloatArray(max(0, mappedPoints.size - 1) * 4)
        for (index in 0 until mappedPoints.lastIndex) {
            val first = mappedPoints[index]
            val second = mappedPoints[index + 1]
            val offset = index * 4
            linePoints[offset] = first.x
            linePoints[offset + 1] = first.y
            linePoints[offset + 2] = second.x
            linePoints[offset + 3] = second.y
        }
        val cropWidth = geometry.orientedSize.width * geometry.recipe.crop.width
        val cropHeight = geometry.orientedSize.height * geometry.recipe.crop.height
        val naturalWidth = if (geometry.recipe.quarterTurnsClockwise % 2 == 0) cropWidth else cropHeight
        val outputScale = geometry.outputSize.width / naturalWidth.coerceAtLeast(1f)
        val width =
            (stroke.widthFraction * min(geometry.orientedSize.width, geometry.orientedSize.height) * outputScale)
                .coerceAtLeast(1f)
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = width
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = stroke.colorArgb
                if (stroke.mode == PhotoStrokeMode.Erase) {
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
            }
        val bounds =
            RectF(
                mappedPoints.minOf { it.x },
                mappedPoints.minOf { it.y },
                mappedPoints.maxOf { it.x },
                mappedPoints.maxOf { it.y },
            )
        bounds.inset(-width / 2f - 1f, -width / 2f - 1f)
        return RenderedStroke(linePoints, paint, bounds, singlePoint)
    }

    private fun fitsMemoryBudget(
        sourceByteCount: Int,
        decodedDimensions: Pair<Int, Int>,
        decodeCapacity: Int,
        plan: PhotoEditorOutputPlan,
    ): Boolean {
        val decodedPixels = decodedDimensions.first.toLong() * decodedDimensions.second.toLong()
        val outputPixels = plan.geometry.outputSize.pixels
        val sourceBytes = sourceByteCount.toLong()
        val tileBytes =
            (MARK_TILE_CORE_PX + MARK_TILE_OVERLAP_PX * 2).toLong() *
                (MARK_TILE_CORE_PX + MARK_TILE_OVERLAP_PX * 2) *
                BYTES_PER_PIXEL
        val renderPeak = sourceBytes + (decodedPixels + outputPixels) * BYTES_PER_PIXEL + tileBytes
        val estimatedEncoded =
            min(
                plan.pipelinePlan.maxEncodedBytes.toLong(),
                outputPixels * BYTES_PER_PIXEL + ENCODE_OVERHEAD_BYTES,
            )
        val outputCopies =
            if (plan.pipelinePlan.format == MediaPipeline.RenderedImageFormat.Jpeg) 2L else 1L
        val encodePeak =
            sourceBytes + outputPixels * BYTES_PER_PIXEL * outputCopies + estimatedEncoded * 2
        val decodePeak = sourceBytes + decodeCapacity + decodedPixels * BYTES_PER_PIXEL
        return maxOf(renderPeak, encodePeak, decodePeak) <= memoryBudgetBytes()
    }

    private data class RenderedStroke(
        val linePoints: FloatArray,
        val paint: Paint,
        val bounds: RectF,
        val singlePoint: EditorPoint?,
    )

    companion object {
        const val PREVIEW_MAX_EDGE_PX = 1536
        const val PREVIEW_MAX_PIXELS = 4_000_000L
        const val MAX_SOURCE_EDGE_PX = 32_768
        const val MAX_SOURCE_PIXELS = MediaDecodePolicy.MAX_SOURCE_PIXELS
        const val MAX_SOURCE_ASPECT_RATIO = 100.0
        private const val BYTES_PER_PIXEL = 4L
        private const val MARK_TILE_CORE_PX = 512
        private const val MARK_TILE_OVERLAP_PX = 2
        private const val ENCODE_OVERHEAD_BYTES = 1024L * 1024L
        private val processRenderMutex = Mutex()
    }
}

/** The shortest crop side the renderer publishes, in oriented pixels, on a small picture. */
private const val MIN_CROP_PX = 32f

/** The share of the shorter edge a crop must keep on a large picture. */
private const val MIN_CROP_SHARE = 0.01f

/** The shortest side, in oriented pixels, a crop of a source of [orientedSize] may have and still render. */
internal fun minimumCropPixels(orientedSize: EditorPixelSize): Float {
    val shortEdgePx = min(orientedSize.width, orientedSize.height)
    return max(MIN_CROP_PX, shortEdgePx * MIN_CROP_SHARE)
}

/** Whether [recipe]'s crop keeps at least [minimumCropPixels] on each side of a source of [orientedSize]. */
private fun recipeMeetsMinimumCrop(
    orientedSize: EditorPixelSize,
    recipe: PhotoEditRecipe,
): Boolean {
    val minimumPixels = minimumCropPixels(orientedSize)
    return recipe.crop.width * orientedSize.width >= minimumPixels &&
        recipe.crop.height * orientedSize.height >= minimumPixels
}

/** The editor memory budget: a third of the heap, capped at 128 MiB. */
private fun defaultEditorMemoryBudgetBytes(): Long = min(128L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 3L)
