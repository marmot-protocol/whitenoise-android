@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaImageRegion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

private const val VIEWER_DETAIL_SETTLE_MS = 80L
private const val VIEWER_FALLBACK_BYTES = 16 * 1024 * 1024

/** A transient source owned by the current visible page only; never a protocol or persistent media cache. */
internal data class ViewerOriginalImage(
    val bytes: ByteArray,
    val inspection: ImageInspection,
    val domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
) {
    val vector: Boolean get() = inspection.mime == "image/svg+xml"
    val width: Int get() = inspection.width
    val height: Int get() = inspection.height
}

/**
 * Uninspected static raster source retained only while the current viewer page is active, so opening
 * a raster photo pays one isolated decode IPC and defers [inspectViewerSource] until zoom > 1x.
 */
internal class ViewerDeferredRasterSource(
    val bytes: ByteArray,
    val domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
)

private val PNG_MAGIC =
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
private const val WEBP_HEADER_BYTES = 12
private const val WEBP_TAG_OFFSET = 8
private const val ISO_BMFF_HEADER_BYTES = 12
private const val ISO_BMFF_FTYP_OFFSET = 4
private const val BYTE_MASK = 0xFF
private const val SHIFT_8 = 8

/**
 * Returns true only when [bytes] starts with verified binary raster magic bytes (PNG, JPEG, GIF,
 * WebP, or an ISO BMFF `ftyp` header for HEIF/AVIF). Anything else — including whitespace-padded or
 * mislabeled SVGs — returns false so [inspectViewerSource] runs eagerly.
 */
internal fun isVerifiedRasterMagicBytes(bytes: ByteArray): Boolean =
    isStandardRasterMagic(bytes) ||
        isContainerRasterMagic(bytes)

/** True when [bytes] starts with PNG, JPEG, or GIF magic bytes. */
private fun isStandardRasterMagic(bytes: ByteArray): Boolean =
    hasPrefix(bytes, PNG_MAGIC) ||
        hasPrefix(bytes, JPEG_MAGIC) ||
        isGifMagic(bytes)

/** True when [bytes] starts with WebP or ISO BMFF (`ftyp` HEIF/AVIF) magic bytes. */
private fun isContainerRasterMagic(bytes: ByteArray): Boolean = isWebpMagic(bytes) || isIsoBmffFtypMagic(bytes)

/** True when [bytes] starts with the exact [prefix] sequence. */
private fun hasPrefix(
    bytes: ByteArray,
    prefix: ByteArray,
): Boolean {
    var matched = bytes.size >= prefix.size
    var i = 0
    while (matched && i < prefix.size) {
        matched = bytes[i] == prefix[i]
        i++
    }
    return matched
}

/** True when [bytes] begins with `GIF87a` or `GIF89a`. */
private fun isGifMagic(bytes: ByteArray): Boolean =
    matchesAscii(bytes, 0, "GIF87a") ||
        matchesAscii(bytes, 0, "GIF89a")

/** True when [bytes] begins with `RIFF....WEBP`. */
private fun isWebpMagic(bytes: ByteArray): Boolean =
    bytes.size >= WEBP_HEADER_BYTES &&
        matchesAscii(bytes, 0, "RIFF") &&
        matchesAscii(bytes, WEBP_TAG_OFFSET, "WEBP")

/** True when [bytes] begins with a valid ISO BMFF `ftyp` box header (HEIF/AVIF). */
private fun isIsoBmffFtypMagic(bytes: ByteArray): Boolean {
    if (bytes.size < ISO_BMFF_HEADER_BYTES || bytes[0].toInt() != 0 || bytes[1].toInt() != 0) return false
    val boxSize = ((bytes[2].toInt() and BYTE_MASK) shl SHIFT_8) or (bytes[3].toInt() and BYTE_MASK)
    return boxSize >= ISO_BMFF_HEADER_BYTES && matchesAscii(bytes, ISO_BMFF_FTYP_OFFSET, "ftyp")
}

/** Allocation-free ASCII prefix match in [bytes] starting at [offset]. */
private fun matchesAscii(
    bytes: ByteArray,
    offset: Int,
    ascii: String,
): Boolean {
    var matched = bytes.size >= offset + ascii.length
    var i = 0
    while (matched && i < ascii.length) {
        matched = bytes[offset + i].toInt() == ascii[i].code
        i++
    }
    return matched
}

internal data class ViewerImageDetail(
    val bitmap: Bitmap,
    val sourceRegion: ViewerDetailRegion,
) {
    constructor(bitmap: Bitmap, region: MediaImageRegion) : this(
        bitmap,
        ViewerDetailRegion.Raster(region, maxOf(bitmap.width, bitmap.height)),
    )
}

// Shared across page transitions: cancellation of one blocking codec must finish before another detail starts.
private val viewerImageWork = Mutex()

/** Acquire before reading original bytes, so queued/cancelled pages cannot each retain another source. */
internal suspend fun <T> withViewerImageWork(operation: suspend () -> T): T = viewerImageWork.withLock { operation() }

internal data class ViewerSourceInspection(
    val image: ImageInspection?,
    val staticSource: Boolean,
)

/** The real source inspection boundary is interruptible, serialized by its page's source-work owner. */
internal suspend fun inspectViewerSource(
    bytes: ByteArray,
    precomputedAdmission: dev.ipf.whitenoise.android.media.AnimationSourceAdmission? = null,
    inspect: (ByteArray) -> ImageInspection? = {
        IsolatedMediaDecoder.inspect(it) ?: IsolatedMediaDecoder.svgInspect(it)
    },
): ViewerSourceInspection? =
    decodeOwnedMedia(
        decode = {
            val admission =
                precomputedAdmission
                    ?: dev.ipf.whitenoise.android.media
                        .admitAnimationSource(bytes)
            ViewerSourceInspection(
                inspect(bytes),
                admission is dev.ipf.whitenoise.android.media.AnimationSourceAdmission.NotAnimation,
            )
        },
        discard = {},
    )

/** Exact mapping of the latest decoded source rectangle, not a thumbnail stretched over the whole image. */
@Composable
@OptIn(FlowPreview::class)
// Compose naming and preview slot; the source lifetime owns decode hooks, collector and pixel disposal.
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
internal fun ViewerImageDetailLayer(
    source: ViewerOriginalImage?,
    geometry: ViewerViewportGeometry,
    active: Boolean,
    preview: @Composable () -> Unit = {},
    fallback: suspend (ViewerOriginalImage) -> ViewerImageDetail? = ::decodeViewerFallback,
    decode: suspend (ViewerOriginalImage, ViewerDetailRegion) -> ViewerImageDetail? = ::decodeViewerDetail,
) {
    val state = remember(source) { mutableStateOf<ViewerImageDetail?>(null) }
    var detail by state
    var fallbackRetained by remember(source) { mutableStateOf(false) }
    val latestGeometry by rememberUpdatedState(geometry)
    val latestDecode by rememberUpdatedState(decode)
    val latestFallback by rememberUpdatedState(fallback)
    // Covers a result assigned immediately before removal, before its own DisposableEffect can enter composition.
    DisposableEffect(source, state) { onDispose { state.value?.bitmap?.recycle() } }
    DisposableEffect(detail) {
        val owned = detail
        onDispose { owned?.bitmap?.recycle() }
    }
    LaunchedEffect(source, active) {
        if (source == null || !active) {
            detail = null
            fallbackRetained = false
            return@LaunchedEffect
        }
        var regionSupported = true
        val sourceScope = this
        snapshotFlow { latestGeometry.detailRequest(source.vector) }
            .debounce(VIEWER_DETAIL_SETTLE_MS)
            .distinctUntilChanged()
            .collectLatest { region ->
                if (region == null) {
                    // A completed whole-source fallback is still the best source on the next zoom.
                    if (!fallbackRetained) detail = null
                } else if (regionSupported) {
                    // collectLatest cancels and joins obsolete regions; a confirmed refusal belongs to the source.
                    val next = withViewerImageWork { latestDecode(source, region) }
                    try {
                        currentCoroutineContext().ensureActive()
                        if (next != null) {
                            detail = next
                        } else {
                            regionSupported = false
                            // This one operation belongs to the outer source/lifecycle scope. Panning or fitting
                            // cannot cancel it and spend another fallback attempt on the next viewport.
                            sourceScope.launch {
                                val produced = withViewerImageWork { latestFallback(source) }
                                try {
                                    currentCoroutineContext().ensureActive()
                                    if (produced != null) {
                                        fallbackRetained = true
                                        detail = produced
                                    }
                                } catch (cancelled: CancellationException) {
                                    produced?.bitmap?.recycle()
                                    throw cancelled
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        next?.bitmap?.recycle()
                        throw cancelled
                    }
                }
            }
    }

    val current = detail?.takeIf { active && source != null && geometry.scale > 1f && it.improves(source) }
    viewerImageDetailPresentation(current, geometry, preview)
}

/** An undersampled codec result stays owned but cannot cover a sharper base or disable later region requests. */
private fun ViewerImageDetail.improves(source: ViewerOriginalImage): Boolean {
    if (source.vector) return true
    val region = (sourceRegion as? ViewerDetailRegion.Raster)?.region
    return region != null &&
        rasterDetailImprovesPreview(source.width, source.height, region, bitmap.width, bitmap.height)
}

/** Draws already-admitted pixels in their exact crop rectangle, replacing rather than blending with the base. */
@Composable
internal fun viewerImageDetailPresentation(
    current: ViewerImageDetail?,
    geometry: ViewerViewportGeometry,
    preview: @Composable () -> Unit,
) {
    val destination =
        current
            ?.let { geometry.sourceRectOnScreen(it.sourceRegion.rectangle) }
            ?.takeUnless { it.isEmpty }
            ?.let {
                val left = it.left.roundToInt()
                val top = it.top.roundToInt()
                IntRect(
                    left,
                    top,
                    left + it.width.roundToInt().coerceAtLeast(1),
                    top + it.height.roundToInt().coerceAtLeast(1),
                )
            }
    // Remove preview pixels before drawing detail, including transparent detail pixels. Both
    // operations use the same integer destination in viewport coordinates, outside the image transform.
    Box(
        Modifier.fillMaxSize().drawWithContent {
            if (destination == null) {
                drawContent()
            } else {
                clipRect(
                    destination.left.toFloat(),
                    destination.top.toFloat(),
                    destination.right.toFloat(),
                    destination.bottom.toFloat(),
                    clipOp = ClipOp.Difference,
                ) { this@drawWithContent.drawContent() }
            }
        },
    ) { preview() }
    if (current != null && destination != null) {
        Canvas(Modifier.fillMaxSize().testTag("conversation.media.viewer.detail")) {
            drawImage(
                image = current.bitmap.asImageBitmap(),
                dstOffset = IntOffset(destination.left, destination.top),
                dstSize = destination.size,
            )
        }
    }
}

/** Static admitted sources refine the viewport; vectors use screen-pixel demand and a rectangular area cap. */
internal suspend fun decodeViewerDetail(
    source: ViewerOriginalImage,
    region: ViewerDetailRegion,
): ViewerImageDetail? =
    decodeOwnedMedia(
        decode = {
            dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope.within(source.domain) {
                val decoded =
                    when (region) {
                        is ViewerDetailRegion.Vector ->
                            IsolatedMediaDecoder.svgRegion(
                                source.bytes,
                                region.region,
                                region.edge,
                            )
                        is ViewerDetailRegion.Raster ->
                            IsolatedMediaDecoder.region(
                                source.bytes,
                                region.region,
                                region.edge,
                            )
                    }
                decoded?.let(DisplayBitmaps::toHardwareForDisplay)?.let { ViewerImageDetail(it, region) }
            }
        },
        discard = { it.bitmap.recycle() },
    )

/** A failed region never bypasses animation admission: only the page's static source can reach this path. */
private suspend fun decodeViewerFallback(source: ViewerOriginalImage): ViewerImageDetail? {
    val edge = if (source.vector) null else viewerFallbackEdge(source.width, source.height)
    if (edge == null) return null
    return decodeOwnedMedia(
        decode = {
            dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope.within(source.domain) {
                IsolatedMediaDecoder.decode(source.bytes, edge)?.let { bitmap ->
                    if (DisplayBitmaps.byteCount(bitmap) > VIEWER_FALLBACK_BYTES) {
                        bitmap.recycle()
                        null
                    } else {
                        ViewerImageDetail(
                            DisplayBitmaps.toHardwareForDisplay(bitmap),
                            MediaImageRegion(0, 0, source.width, source.height),
                        )
                    }
                }
            }
        },
        discard = { it.bitmap.recycle() },
    )
}
