package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ScaleXSpan
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The picture each quick reaction is drawn with on a card whose choices include a custom emoji, in the configured
 * order. Android draws a text choice as text, and a custom emoji has no text form, so once one resolves every choice
 * is a picture: the custom emoji's own artwork, or a text emoji drawn on the same tile. A custom emoji whose artwork is
 * missing is left out. Empty when no custom emoji resolves, so the card keeps Android's text choices on Reply.
 */
internal suspend fun notificationReactionChipArtwork(
    context: Context,
    choices: List<String>,
): Map<String, Bitmap> {
    if (choices.none(EmojiShortcodes::isShortcode)) return emptyMap()
    return try {
        withTimeoutOrNull(NOTIFICATION_EMOJI_PREPARE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val budget = EmojiReadBudget()
                val custom =
                    choices
                        .filter(EmojiShortcodes::isShortcode)
                        .mapNotNull { code ->
                            notificationEmojiBitmap(context, code, budget)?.let { source ->
                                try {
                                    code to centeredReactionChip(source)
                                } finally {
                                    source.recycle()
                                }
                            }
                        }.toMap()
                if (custom.isEmpty()) custom else choices.mapNotNull { reactionChip(it, custom) }.toMap()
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

/** Pairs [choice] with its picture: its resolved [custom] artwork, or its own glyph when it is a text emoji. */
private fun reactionChip(
    choice: String,
    custom: Map<String, Bitmap>,
): Pair<String, Bitmap>? {
    val image = custom[choice] ?: if (EmojiShortcodes.isShortcode(choice)) null else emojiGlyphChip(choice)
    return image?.let { choice to it }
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

/** Scales [source] to fit a chip tile, centred, keeping its proportions. */
private fun centeredReactionChip(source: Bitmap): Bitmap {
    val tile = Bitmap.createBitmap(CHIP_TILE_PX, CHIP_TILE_PX, Bitmap.Config.ARGB_8888)
    val scale = CHIP_TILE_PX.toFloat() / maxOf(source.width, source.height)
    val halfWidth = source.width * scale / 2
    val halfHeight = source.height * scale / 2
    val destination =
        RectF(
            CHIP_TILE_CENTER_PX - halfWidth,
            CHIP_TILE_CENTER_PX - halfHeight,
            CHIP_TILE_CENTER_PX + halfWidth,
            CHIP_TILE_CENTER_PX + halfHeight,
        )
    Canvas(tile).drawBitmap(source, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
    return tile
}

/**
 * Draws a text emoji centred on a chip tile, shrunk to fit a wide sequence. A glyph the emoji font does not colour
 * is drawn in a mid grey that stays readable on both the light and the dark chip.
 */
private fun emojiGlyphChip(emoji: String): Bitmap {
    val tile = Bitmap.createBitmap(CHIP_TILE_PX, CHIP_TILE_PX, Bitmap.Config.ARGB_8888)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GRAY
            textAlign = Paint.Align.CENTER
            textSize = CHIP_TILE_PX * GLYPH_TILE_FRACTION
        }
    val width = paint.measureText(emoji)
    if (width > CHIP_TILE_PX) paint.textSize *= CHIP_TILE_PX / width
    val baseline = CHIP_TILE_CENTER_PX - (paint.ascent() + paint.descent()) / 2
    Canvas(tile).drawText(emoji, CHIP_TILE_CENTER_PX, baseline, paint)
    return tile
}

private const val CHIP_TILE_PX = 64
private const val CHIP_TILE_CENTER_PX = CHIP_TILE_PX / 2f
private const val GLYPH_TILE_FRACTION = 0.78f
