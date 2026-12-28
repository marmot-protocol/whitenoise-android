package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize

/**
 * Reuses the same decoded artwork and bundled crop in an image or a decorative draw layer, returning null while
 * [EmojiArt.Deferred] artwork is still loading or cannot be decoded. [filterQuality] lets a large rendering scale
 * pixel art without smoothing; inline text keeps the default.
 */
@Composable
internal fun rememberEmojiArtPainterOrNull(
    art: EmojiArt,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
): Painter? =
    when (art) {
        is EmojiArt.Bundled -> {
            val region = EmojiShortcodes.builtinArtworkRegion(art.drawable)
            if (region != null || filterQuality != DrawScope.DefaultFilterQuality) {
                val bitmap = ImageBitmap.imageResource(art.drawable)
                val source = region ?: IntRect(IntOffset.Zero, IntSize(bitmap.width, bitmap.height))
                remember(bitmap, source, filterQuality) {
                    BitmapPainter(bitmap, source.topLeft, source.size, filterQuality)
                }
            } else {
                painterResource(art.drawable)
            }
        }
        is EmojiArt.Decoded -> remember(art, filterQuality) { BitmapPainter(art.image, filterQuality = filterQuality) }
        is EmojiArt.Deferred ->
            key(art.key) {
                val cached = art.peek()
                val bitmap by produceState(initialValue = cached) {
                    if (value == null) value = art.load()
                }
                remember(bitmap, filterQuality) {
                    bitmap?.let { BitmapPainter(it, filterQuality = filterQuality) }
                }
            }
    }

/**
 * Reuses the same decoded artwork and bundled crop in an image or a decorative draw layer. [filterQuality] lets a
 * large rendering scale pixel art without smoothing; inline text keeps the default.
 */
@Composable
internal fun rememberEmojiArtPainter(
    art: EmojiArt,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
): Painter = rememberEmojiArtPainterOrNull(art, filterQuality) ?: EmptyEmojiPainter

/** Transparent placeholder painter preserving layout bounds while lazy custom-emoji pixels decode off-main. */
private object EmptyEmojiPainter : Painter() {
    override val intrinsicSize: Size = Size.Unspecified

    override fun DrawScope.onDraw() = Unit
}
