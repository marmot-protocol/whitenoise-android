package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ScaleXSpan
import android.view.View
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * The picture each quick reaction is drawn with on a card whose choices include a custom emoji, in the order the
 * chips are offered. Android draws a text choice as text, and a custom emoji has no text form, so once one resolves
 * every choice is a picture: the custom emoji's own artwork, or a text emoji drawn on the same tile. Android shows
 * only the chips that fit one row, so custom emoji come first and none of them is the one left out, then the text
 * emoji, each kind in its configured order. A custom emoji whose artwork is missing has no picture. Empty when no
 * custom emoji resolves, so the card keeps Android's text choices on Reply.
 */
internal suspend fun notificationReactionChipArtwork(
    context: Context,
    choices: List<String>,
    timeoutMs: Long = NOTIFICATION_EMOJI_PREPARE_TIMEOUT_MS,
): Map<String, Bitmap> {
    if (choices.none(EmojiShortcodes::isShortcode)) return emptyMap()
    return try {
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                val budget = EmojiReadBudget()
                val offset = reactionChipHorizontalOffset()
                val custom =
                    choices
                        .filter(EmojiShortcodes::isShortcode)
                        .mapNotNull { code ->
                            notificationEmojiBitmap(context, code, budget)?.let { source ->
                                try {
                                    code to customReactionChip(source, offset)
                                } finally {
                                    source.recycle()
                                }
                            }
                        }.toMap()
                val text = choices.filterNot(EmojiShortcodes::isShortcode)
                if (custom.isEmpty()) custom else custom + text.associateWith { emojiGlyphChip(it, offset) }
            }
        }.orEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught")
        _: Exception,
    ) {
        emptyMap()
    } catch (_: OutOfMemoryError) {
        emptyMap()
    }
}

/**
 * A chip's title. Android speaks it and draws it beside the picture, so the label is kept at zero width: the chip
 * shows only its picture, and a screen reader still names the reaction.
 */
internal fun reactionChipLabel(
    choice: String,
    resources: Resources,
): CharSequence =
    SpannableString(EmojiShortcodes.plainLabel(choice, resources)).apply {
        setSpan(ScaleXSpan(0f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

/**
 * Nudges the picture toward the middle of its chip, since Android draws the chip's icon off-centre, nearer the side
 * the label would follow. Before Android 14 that side is always the left, from 14 it is the start of the system's
 * layout direction.
 */
private fun reactionChipHorizontalOffset(): Float {
    val mirrored =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            Resources.getSystem().configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    return if (mirrored) -CHIP_ARTWORK_OFFSET_PX else CHIP_ARTWORK_OFFSET_PX
}

/** Fits the custom artwork inside the shifted tile without cropping or changing its aspect ratio. */
private fun customReactionChip(
    source: Bitmap,
    offset: Float,
): Bitmap {
    val tile = Bitmap.createBitmap(CHIP_TILE_PX, CHIP_TILE_PX, Bitmap.Config.ARGB_8888)
    val availableWidth = CHIP_TILE_PX - 2f * abs(offset)
    val scale = minOf(availableWidth / source.width, CHIP_TILE_PX.toFloat() / source.height)
    val halfWidth = source.width * scale / 2
    val halfHeight = source.height * scale / 2
    val centerX = CHIP_TILE_CENTER_PX + offset
    val destination =
        RectF(
            centerX - halfWidth,
            CHIP_TILE_CENTER_PX - halfHeight,
            centerX + halfWidth,
            CHIP_TILE_CENTER_PX + halfHeight,
        )
    Canvas(tile).drawBitmap(source, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
    return tile
}

/**
 * Draws a text emoji on the shifted chip tile, shrunk to fit a wide sequence. A glyph the emoji font does not colour
 * is drawn in a mid grey that stays readable on both the light and the dark chip.
 */
private fun emojiGlyphChip(
    emoji: String,
    offset: Float,
): Bitmap {
    val tile = Bitmap.createBitmap(CHIP_TILE_PX, CHIP_TILE_PX, Bitmap.Config.ARGB_8888)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GRAY
            textAlign = Paint.Align.CENTER
            textSize = CHIP_TILE_PX * GLYPH_TILE_FRACTION
        }
    val width = paint.measureText(emoji)
    val availableWidth = CHIP_TILE_PX - 2f * abs(offset)
    if (width > availableWidth) paint.textSize *= availableWidth / width
    val baseline = CHIP_TILE_CENTER_PX - (paint.ascent() + paint.descent()) / 2
    Canvas(tile).drawText(emoji, CHIP_TILE_CENTER_PX + offset, baseline, paint)
    return tile
}

private const val CHIP_TILE_PX = 64
private const val CHIP_TILE_CENTER_PX = CHIP_TILE_PX / 2f
private const val CHIP_ARTWORK_OFFSET_PX = 6f
private const val GLYPH_TILE_FRACTION = 0.78f
